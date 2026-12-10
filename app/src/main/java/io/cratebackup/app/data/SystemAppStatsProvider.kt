package io.cratebackup.app.data

import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.os.storage.StorageManager
import android.util.Log
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.nativebridge.BackupNativeEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 复用 Android 系统设置底层统计数据的 Rust 高性能应用体积统计器。
 *
 * 摒弃全盘 `du -sk` 与 JVM 递归目录遍历，改为按以下优先级复用系统已统计好的数据并交由 Rust 引擎融合：
 * 1. **Android `StorageStatsManager`（内核 `quotactl` 实时配额）**：与系统「设置 → 应用详情 → 存储占用」同源，
 *    通过有界 8 路协程并发查询主空间所有应用，零目录遍历；Root 模式下首次自动授予 `GET_USAGE_STATS`；
 * 2. **系统缓存 `/data/system/diskstats_cache.json`**：由 `DiskStatsLoggingService` 维护，
 *    当 `StorageStatsManager` 不可用或部分包查询失败时由 Rust `serde_json` 毫秒级解析补全；
 * 3. **定点分身空间补充（`userId != 0`）**：仅对分身空间（如 MIUI/HyperOS User 999）实际安装的少量包
 *    并发执行定点 `du -sk`，原始输出直接交由 Rust 64 位无溢出解析；
 * 4. **非 Root 无权限兜底**：无 Root 且未授予使用情况访问权限时，交由 Rust 原生多线程遍历可读外部目录。
 *
 * @property context 应用上下文，用于访问 [StorageStatsManager] 与 [AppOpsManager]。
 * @property rootShellHelper Root 特权命令助手，用于读取系统缓存、自动授权及定点分身统计。
 * @property nativeEngine Rust 原生引擎适配器。
 */
class SystemAppStatsProvider(
    private val context: Context,
    private val rootShellHelper: RootShellHelper,
    private val nativeEngine: BackupNativeEngine
) {

    /**
     * 批量采集指定应用列表的数据体积（字节），所有解析、优先级融合与目录遍历均由 Rust 原生层完成。
     *
     * @param apps 待统计的已扫描应用列表（可包含主空间与分身空间应用）。
     * @param rootAvailable 当前设备是否具备可用的 Root 权限。
     * @return 以 `appKey`（`"$userId:$packageName"`）为键、64 位数据字节数为值的映射表。
     */
    suspend fun measureAppDataSizes(
        apps: List<AppItem>,
        rootAvailable: Boolean
    ): Map<String, Long> = withContext(Dispatchers.IO) {
        if (apps.isEmpty()) return@withContext emptyMap()
        val startedMs = SystemClock.elapsedRealtime()

        val mainUserApps = apps.filter { it.userId == 0 }
        val cloneAppsByUser = apps
            .filter { it.userId != 0 }
            .groupBy { it.userId }
            .mapValues { (_, list) -> list.map { it.packageName }.distinct() }

        var usageStatsGranted = hasUsageStatsAccess()
        var diskStatsCacheJson: String? = null

        // Root 模式下若尚未具备 GET_USAGE_STATS，单次 su 同时完成自动授权与系统 diskstats 缓存读取（~25ms）
        if (rootAvailable && !usageStatsGranted) {
            diskStatsCacheJson = rootShellHelper.readDiskStatsCacheAndEnsureUsageStats(
                selfPackageName = context.packageName,
                grantUsageStats = true
            )
            usageStatsGranted = hasUsageStatsAccess()
        }

        // 并发执行：主空间 StorageStatsManager 实时查询 + 分身空间定点 du（若有分身应用）
        val (storageStatsEntries, cloneDuStdout) = coroutineScope {
            val mainDeferred = async {
                if (usageStatsGranted && mainUserApps.isNotEmpty()) {
                    queryStorageStatsManagerParallel(mainUserApps)
                } else {
                    emptyList()
                }
            }
            val cloneDeferred = async {
                if (rootAvailable && cloneAppsByUser.isNotEmpty()) {
                    rootShellHelper.measureScopedPackagesDuStdout(cloneAppsByUser)
                } else {
                    ""
                }
            }
            mainDeferred.await() to cloneDeferred.await()
        }

        // 若 Root 模式下主空间仍有包未命中 StorageStatsManager 且尚未读取过系统缓存，则补读 ~22KB 系统缓存
        if (rootAvailable && diskStatsCacheJson == null && storageStatsEntries.size < mainUserApps.size) {
            diskStatsCacheJson = rootShellHelper.readDiskStatsCacheAndEnsureUsageStats(
                selfPackageName = context.packageName,
                grantUsageStats = false
            )
        }

        // 非 Root 且未授予使用情况访问权限时，交由 Rust 原生多线程遍历可读外部目录
        val fallbackDirs = if (!rootAvailable && !usageStatsGranted) {
            mainUserApps.map { app ->
                app.appKey to listOf("/sdcard/Android/data/${app.packageName}/files")
            }
        } else {
            emptyList()
        }

        val requestJson = buildRustAggregateRequestJson(
            storageStats = storageStatsEntries,
            diskStatsCacheJson = diskStatsCacheJson,
            duFallbackStdout = cloneDuStdout.takeIf { it.isNotBlank() },
            fallbackDirs = fallbackDirs
        )

        val rustResult = nativeEngine.aggregateAppDataStats(requestJson)
        val totalElapsedMs = SystemClock.elapsedRealtime() - startedMs

        if (rustResult.ok) {
            runCatching {
                Log.i(
                    TAG,
                    "measured total=${rustResult.totalApps}/${apps.size} in ${totalElapsedMs}ms " +
                        "(rust=${rustResult.elapsedMs}ms, storageStats=${rustResult.storageStatsHits}, " +
                        "diskstatsCache=${rustResult.diskstatsCacheHits}, cloneDu=${rustResult.duFallbackHits}, " +
                        "rustWalk=${rustResult.rustWalkHits}, root=$rootAvailable, usageGranted=$usageStatsGranted)"
                )
            }
            return@withContext rustResult.items.mapValues { (_, item) -> item.dataBytes }
        }

        runCatching {
            Log.w(
                TAG,
                "Rust 统计引擎返回失败(${rustResult.error}), elapsed=${totalElapsedMs}ms, 降级返回 StorageStats 原始映射"
            )
        }
        storageStatsEntries.associate { entry ->
            "${entry.userId}:${entry.packageName}" to entry.dataBytes
        }
    }

    /**
     * 检查当前应用是否已获得 Android `OPSTR_GET_USAGE_STATS`（使用情况访问）权限。
     *
     * @return 已授权返回 `true`，否则返回 `false`。
     */
    fun hasUsageStatsAccess(): Boolean {
        return runCatching {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
                ?: return false
            val mode = appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
            mode == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
    }

    /**
     * 通过 Android [StorageStatsManager] 以 8 路有界协程并发查询主空间应用的实时内核存储配额。
     *
     * 单个应用查询失败时独立捕获并跳过，不中断整批统计。
     *
     * @param mainUserApps 主空间（`userId == 0`）应用列表。
     * @return 查询成功的实时存储统计条目列表。
     */
    private suspend fun queryStorageStatsManagerParallel(
        mainUserApps: List<AppItem>
    ): List<RawStorageStatRecord> = coroutineScope {
        val ssm = context.getSystemService(Context.STORAGE_STATS_SERVICE) as? StorageStatsManager
            ?: return@coroutineScope emptyList()
        val userHandle = Process.myUserHandle()
        val uuid = StorageManager.UUID_DEFAULT
        val semaphore = Semaphore(MAX_CONCURRENT_STORAGE_QUERIES)

        mainUserApps.map { app ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    runCatching {
                        val stats = ssm.queryStatsForPackage(uuid, app.packageName, userHandle)
                        RawStorageStatRecord(
                            userId = app.userId,
                            packageName = app.packageName,
                            appBytes = stats.appBytes.coerceAtLeast(0L),
                            dataBytes = stats.dataBytes.coerceAtLeast(0L),
                            cacheBytes = stats.cacheBytes.coerceAtLeast(0L)
                        )
                    }.getOrNull()
                }
            }
        }.awaitAll().filterNotNull()
    }

    /**
     * 单条来自 `StorageStatsManager` 的原始统计记录，供序列化后传入 Rust 引擎融合。
     *
     * @property userId Android 用户空间 ID。
     * @property packageName 应用包名。
     * @property appBytes 系统统计的应用本体大小（字节）。
     * @property dataBytes 系统统计的应用总数据大小（含缓存，字节）。
     * @property cacheBytes 系统统计的应用缓存大小（字节）。
     */
    internal data class RawStorageStatRecord(
        val userId: Int,
        val packageName: String,
        val appBytes: Long,
        val dataBytes: Long,
        val cacheBytes: Long
    )

    companion object {
        private const val TAG = "CrateBackup.AppStats"
        private const val MAX_CONCURRENT_STORAGE_QUERIES = 8

        /**
         * 构造发送给 Rust `nativeAggregateAppDataStats` 的 UTF-8 JSON 请求载荷。
         *
         * @param storageStats 来自 `StorageStatsManager` 的实时记录列表。
         * @param diskStatsCacheJson `/data/system/diskstats_cache.json` 原始文本（可为 `null`）。
         * @param duFallbackStdout 定点分身 `du -sk` 输出文本（可为 `null`）。
         * @param fallbackDirs 非 Root 兜底目录列表（`appKey` -> 目录路径列表）。
         * @return 标准 JSON 字符串。
         */
        internal fun buildRustAggregateRequestJson(
            storageStats: List<RawStorageStatRecord>,
            diskStatsCacheJson: String?,
            duFallbackStdout: String?,
            fallbackDirs: List<Pair<String, List<String>>>
        ): String {
            val root = JSONObject()
            val statsArr = JSONArray()
            for (record in storageStats) {
                statsArr.put(
                    JSONObject()
                        .put("user_id", record.userId)
                        .put("package_name", record.packageName)
                        .put("app_bytes", record.appBytes)
                        .put("data_bytes", record.dataBytes)
                        .put("cache_bytes", record.cacheBytes)
                )
            }
            root.put("storage_stats", statsArr)
            if (!diskStatsCacheJson.isNullOrBlank()) {
                root.put("diskstats_cache_json", diskStatsCacheJson)
            }
            if (!duFallbackStdout.isNullOrBlank()) {
                root.put("du_fallback_stdout", duFallbackStdout)
            }
            if (fallbackDirs.isNotEmpty()) {
                val dirsArr = JSONArray()
                for ((appKey, paths) in fallbackDirs) {
                    val pathArr = JSONArray()
                    for (p in paths) {
                        pathArr.put(p)
                    }
                    dirsArr.put(
                        JSONObject()
                            .put("app_key", appKey)
                            .put("paths", pathArr)
                    )
                }
                root.put("fallback_dirs", dirsArr)
            }
            return root.toString()
        }
    }
}
