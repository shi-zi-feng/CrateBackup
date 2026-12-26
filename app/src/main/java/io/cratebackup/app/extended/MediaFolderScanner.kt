package io.cratebackup.app.extended

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import io.cratebackup.app.domain.MediaFolderBucket
import io.cratebackup.app.domain.MediaFolderScanResult
import io.cratebackup.app.domain.MediaKind
import io.cratebackup.app.domain.MediaScanEngine
import io.cratebackup.app.nativebridge.RustBackupBridge
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 相册扫描引擎偏好策略。
 */
enum class MediaScanEnginePreference {
    /**
     * 自动择优：在满足直读与原生库条件时对 Rust 通道与 MediaStore 通道进行耗时对比并自动选用更快者；
     * 条件不满足时无缝自动降档至 MediaStore。
     */
    AUTO,

    /**
     * 优先尝试 Rust 原生目录统计通道；若原生库未加载或直读权限不满足，自动降档至 MediaStore。
     */
    PREFER_RUST,

    /**
     * 强制使用 Android MediaStore 媒体库分组查询通道。
     */
    FORCE_MEDIA_STORE
}

/**
 * 相册扫描双引擎对决基准结果，用于量化对比 Rust 通道与 MediaStore 通道在当前设备上的实测耗时与分桶一致性。
 *
 * @property kind 基准测试的目标媒体分类（照片或视频）。
 * @property rustResult Rust 通道扫描结果（不可用或失败时为 `null`）。
 * @property mediaStoreResult MediaStore 通道扫描结果（不可用或失败时为 `null`）。
 * @property recommendedEngine 综合可用性与实测耗时后推荐选用的引擎。
 * @property summary 面向诊断日志与评估报告的中文结论摘要。
 */
data class MediaScanBenchmarkReport(
    val kind: MediaKind,
    val rustResult: MediaFolderScanResult?,
    val mediaStoreResult: MediaFolderScanResult?,
    val recommendedEngine: MediaScanEngine,
    val summary: String
)

/**
 * Rust 原生目录统计通道抽象接口（便于生产环境直连 [RustBackupBridge] 及 JVM 单元测试注入替身）。
 */
internal interface RustDirectoryStatBridge {
    /**
     * 原生共享库 `libcratebackup_core.so` 是否已成功加载并可调用。
     */
    val isAvailable: Boolean

    /**
     * 调用 Rust 多线程目录统计接口批量计算多个目录的 64 位总字节数。
     *
     * 复用 `rust/cratebackup-core/src/app_stats.rs` 中已有的 `fallback_dirs` 4 线程无锁并发遍历能力。
     *
     * @param folderPathsByKey 键为目录唯一标识（规范化相对路径），值为对应绝对路径列表。
     * @return 成功时返回 `folderKey -> 总字节数` 映射；调用失败或原生返回异常时返回 `null`。
     */
    fun measureDirectoriesBytes(folderPathsByKey: Map<String, List<String>>): Map<String, Long>?
}

/**
 * Android MediaStore 媒体库分组查询抽象接口（便于 JVM 单元测试替换系统 [android.content.ContentResolver]）。
 */
internal interface MediaStoreFolderQuery {
    /**
     * 查询系统 MediaStore 中指定媒体分类的所有可读文件夹分桶。
     *
     * @param kind 媒体分类（照片或视频）。
     * @return 按总字节数降序排列的 [MediaFolderBucket] 列表。
     */
    fun queryFolders(kind: MediaKind): List<MediaFolderBucket>
}

/**
 * 相册扫描运行环境能力探测抽象接口（隔离 Android API 版本与权限检测，便于单元测试覆盖各降档路径）。
 */
internal interface MediaScanEnvironment {
    /**
     * 检查当前进程是否具备读取指定媒体分类（照片或视频）的 MediaStore 权限。
     *
     * @param kind 目标媒体分类。
     * @return 允许读取返回 `true`。
     */
    fun hasMediaStoreReadPermission(kind: MediaKind): Boolean

    /**
     * 检查当前是否处于 Android 14+ 仅部分选定照片/视频授权模式（未获得完整分类读取权限）。
     *
     * 在该模式下文件系统直读无法得知系统照片选择器勾选了哪些条目，必须强制走 MediaStore 通道。
     *
     * @param kind 目标媒体分类。
     * @return 处于部分授权模式返回 `true`。
     */
    fun isPartialVisualPermissionOnly(kind: MediaKind): Boolean

    /**
     * 检查当前进程是否具备外部共享存储的直接文件系统读取能力（供 Rust 原生通道使用）。
     *
     * @return 具备直读能力返回 `true`。
     */
    fun canDirectReadExternalStorage(): Boolean

    /**
     * 返回外部共享存储根目录（通常为 `/storage/emulated/0`），不可用时返回 `null`。
     *
     * @return 可读的外部存储根目录对象或 `null`。
     */
    fun externalStorageRoot(): File?
}

/**
 * 相册照片与视频双引擎文件夹扫描器（Rust 原生高速目录统计通道 vs Android MediaStore 分组查询通道）。
 *
 * ### 架构与性能取舍说明
 * 1. **Android `MediaStore` 分组查询通道**：
 *    - 通过单次 `ContentResolver.query` 读取 `MediaProvider` 维护的 SQLite 媒体索引，
 *      天然区分照片与视频（即便二者混存于同一 `DCIM/Camera` 目录），且兼容 Android 10–15+ 分区存储与
 *      Android 14+ 部分照片授权（`READ_MEDIA_VISUAL_USER_SELECTED`），通常 5,000~20,000 条媒体仅需 15~60ms。
 * 2. **Rust 原生目录统计通道（复用 `nativeAggregateAppDataStats` 的 4 线程遍历能力）**：
 *    - 当设备已加载 `libcratebackup_core.so` 且具备外部存储直读权限（如 `MANAGE_EXTERNAL_STORAGE`
 *      或 Android 10 以下可读外部存储）时，在 `DCIM`、`Pictures`、`Movies`、`Download`、微信/QQ 媒体目录等常见路径下
 *      按扩展名分类统计各文件夹，并对纯净单类目录复用 Rust 4 线程并发统计校验大目录体积；
 *    - 当条件不满足（无直读权限、原生库未加载、或处于 Android 14+ 部分授权模式）时，自动无缝降档至 MediaStore，
 *      并在 [MediaFolderScanResult.fallbackReason] 中明确记录降档原因。
 * 3. **自动择优（[MediaScanEnginePreference.AUTO]）**：
 *    - 当双通道同时满足前置条件时，首次扫描执行轻量耗时对比并缓存本会话的优胜引擎，后续扫描直接走更快通道，
 *      同时对外暴露所用引擎与耗时指标。
 *
 * 线程安全：所有 I/O 均在 [Dispatchers.IO] 执行，会话级优胜引擎缓存使用 [ConcurrentHashMap] 保护。
 */
class MediaFolderScanner internal constructor(
    private val environment: MediaScanEnvironment,
    private val mediaStoreQuery: MediaStoreFolderQuery,
    private val rustBridge: RustDirectoryStatBridge,
    private val clockNanos: () -> Long = { System.nanoTime() }
) {

    /**
     * 基于 Android [Context] 构造生产环境双引擎相册文件夹扫描器。
     *
     * @param context 应用上下文，用于访问 [android.content.ContentResolver] 与权限状态。
     */
    constructor(context: Context) : this(
        environment = AndroidMediaScanEnvironment(context.applicationContext),
        mediaStoreQuery = AndroidMediaStoreFolderQuery(context.applicationContext),
        rustBridge = DefaultRustDirectoryStatBridge()
    )

    /**
     * 按媒体分类缓存本会话内经实测胜出的引擎，避免每次打开页面重复跑双通道对比。
     */
    private val sessionPreferredEngine = ConcurrentHashMap<MediaKind, MediaScanEngine>()

    /**
     * 扫描指定媒体分类（照片或视频）的所有文件夹分桶与体积统计。
     *
     * 根据 [preference] 与当前设备权限/原生库条件自动选择最优通道，必要时自动降档至 MediaStore。
     *
     * @param kind 目标媒体分类（[MediaKind.PHOTOS] 或 [MediaKind.VIDEOS]）。
     * @param preference 引擎选择偏好，默认为 [MediaScanEnginePreference.AUTO]。
     * @param candidateRootOverride 可选的扫描根目录覆盖（仅用于定向目录扫描或测试）。
     * @return 包含文件夹分桶列表、采用引擎、耗时与降档原因的 [MediaFolderScanResult]。
     */
    suspend fun scanFolders(
        kind: MediaKind,
        preference: MediaScanEnginePreference = MediaScanEnginePreference.AUTO,
        candidateRootOverride: File? = null
    ): MediaFolderScanResult = withContext(Dispatchers.IO) {
        val totalStartNs = clockNanos()

        // 1. 强制 MediaStore 模式直接查询
        if (preference == MediaScanEnginePreference.FORCE_MEDIA_STORE) {
            return@withContext runMediaStoreChannel(
                kind = kind,
                engineTag = MediaScanEngine.MEDIA_STORE,
                fallbackReason = null
            )
        }

        // 2. Android 14+ 部分授权模式下必须走 MediaStore，避免越权或漏算用户选定的单张照片
        if (environment.isPartialVisualPermissionOnly(kind)) {
            return@withContext runMediaStoreChannel(
                kind = kind,
                engineTag = MediaScanEngine.AUTO_FALLBACK_MEDIA_STORE,
                fallbackReason = "Android 14+ 部分相册授权模式，自动使用 MediaStore 精确匹配授权范围"
            )
        }

        // 3. 校验 Rust 原生通道前置条件（原生库已加载 + 外部存储直读可用）
        val rustUnavailableReason = checkRustChannelUnavailableReason(candidateRootOverride)
        if (rustUnavailableReason != null) {
            return@withContext runMediaStoreChannel(
                kind = kind,
                engineTag = MediaScanEngine.AUTO_FALLBACK_MEDIA_STORE,
                fallbackReason = rustUnavailableReason
            )
        }

        // 4. 若偏好优先 Rust，则直接执行 Rust 通道，失败或结果异常时安全降档至 MediaStore
        val coroutineCtx = currentCoroutineContext()
        if (preference == MediaScanEnginePreference.PREFER_RUST) {
            val rustOutcome = runCatchingNonCancellation {
                runRustChannel(kind, candidateRootOverride) { coroutineCtx.ensureActive() }
            }
            if (rustOutcome != null) {
                return@withContext rustOutcome
            }
            return@withContext runMediaStoreChannel(
                kind = kind,
                engineTag = MediaScanEngine.AUTO_FALLBACK_MEDIA_STORE,
                fallbackReason = "Rust 原生目录统计执行失败，已自动降档至 MediaStore"
            )
        }

        // 5. AUTO 自动择优：若本会话已有实测胜出引擎则直接复用，否则执行双通道对比并锁定更快引擎
        val cachedWinner = sessionPreferredEngine[kind]
        if (cachedWinner == MediaScanEngine.MEDIA_STORE) {
            return@withContext runMediaStoreChannel(
                kind = kind,
                engineTag = MediaScanEngine.MEDIA_STORE,
                fallbackReason = null
            )
        }
        if (cachedWinner == MediaScanEngine.RUST_NATIVE) {
            val rustOutcome = runCatchingNonCancellation {
                runRustChannel(kind, candidateRootOverride) { coroutineCtx.ensureActive() }
            }
            if (rustOutcome != null) {
                return@withContext rustOutcome
            }
            sessionPreferredEngine[kind] = MediaScanEngine.MEDIA_STORE
            return@withContext runMediaStoreChannel(
                kind = kind,
                engineTag = MediaScanEngine.AUTO_FALLBACK_MEDIA_STORE,
                fallbackReason = "Rust 通道运行异常，已自动切换至 MediaStore"
            )
        }

        // 首次 AUTO 扫描：对比双通道耗时并自动选优（同时兼容无 MediaStore 权限但具备直读能力的场景）
        val hasMediaStorePerm = environment.hasMediaStoreReadPermission(kind)
        val rustResult = runCatchingNonCancellation {
            runRustChannel(kind, candidateRootOverride) { coroutineCtx.ensureActive() }
        }
        val mediaStoreResult = if (hasMediaStorePerm) {
            runCatchingNonCancellation {
                runMediaStoreChannel(
                    kind = kind,
                    engineTag = MediaScanEngine.MEDIA_STORE,
                    fallbackReason = null
                )
            }
        } else {
            null
        }

        val chosen = selectOptimalResult(
            kind = kind,
            rustResult = rustResult,
            mediaStoreResult = mediaStoreResult,
            totalElapsedMs = elapsedMsSince(totalStartNs)
        )
        sessionPreferredEngine[kind] = if (chosen.engineUsed == MediaScanEngine.RUST_NATIVE) {
            MediaScanEngine.RUST_NATIVE
        } else {
            MediaScanEngine.MEDIA_STORE
        }
        logScanSummary(chosen)
        chosen
    }

    /**
     * 对 Rust 原生目录统计通道与 Android MediaStore 通道执行一次完整头对头基准评估。
     *
     * @param kind 目标媒体分类。
     * @param candidateRootOverride 可选的目录根覆盖（供测试使用）。
     * @return 结构化基准对比报告 [MediaScanBenchmarkReport]。
     */
    suspend fun benchmarkEngines(
        kind: MediaKind,
        candidateRootOverride: File? = null
    ): MediaScanBenchmarkReport = withContext(Dispatchers.IO) {
        val coroutineCtx = currentCoroutineContext()
        val rustReason = checkRustChannelUnavailableReason(candidateRootOverride)
        val rustResult = if (rustReason == null && !environment.isPartialVisualPermissionOnly(kind)) {
            runCatchingNonCancellation {
                runRustChannel(kind, candidateRootOverride) { coroutineCtx.ensureActive() }
            }
        } else {
            null
        }
        val mediaStoreResult = if (environment.hasMediaStoreReadPermission(kind)) {
            runCatchingNonCancellation {
                runMediaStoreChannel(
                    kind = kind,
                    engineTag = MediaScanEngine.MEDIA_STORE,
                    fallbackReason = null
                )
            }
        } else {
            null
        }

        val recommended = when {
            rustResult == null && mediaStoreResult != null -> MediaScanEngine.AUTO_FALLBACK_MEDIA_STORE
            rustResult != null && mediaStoreResult == null -> MediaScanEngine.RUST_NATIVE
            rustResult != null && mediaStoreResult != null -> {
                if (rustResult.elapsedMs < mediaStoreResult.elapsedMs) {
                    MediaScanEngine.RUST_NATIVE
                } else {
                    MediaScanEngine.MEDIA_STORE
                }
            }

            else -> MediaScanEngine.MEDIA_STORE
        }

        val summary = buildString {
            append("${kind.label}双引擎评估：")
            if (rustResult != null) {
                append("Rust=${rustResult.elapsedMs}ms(${rustResult.folders.size}目录/${rustResult.totalFileCount}项)")
            } else {
                append("Rust=不可用(${rustReason ?: "权限受限"})")
            }
            append(" vs ")
            if (mediaStoreResult != null) {
                append("MediaStore=${mediaStoreResult.elapsedMs}ms(${mediaStoreResult.folders.size}目录/${mediaStoreResult.totalFileCount}项)")
            } else {
                append("MediaStore=不可用")
            }
            append(" -> 推荐 ${recommended.label}")
        }

        MediaScanBenchmarkReport(
            kind = kind,
            rustResult = rustResult,
            mediaStoreResult = mediaStoreResult,
            recommendedEngine = recommended,
            summary = summary
        )
    }

    /**
     * 清空会话级引擎优选缓存，使下一次 [MediaScanEnginePreference.AUTO] 扫描重新评估双通道。
     */
    fun resetSessionPreference() {
        sessionPreferredEngine.clear()
    }

    /**
     * 检查 Rust 原生目录统计通道的前置条件；满足时返回 `null`，否则返回降档原因。
     *
     * @param candidateRootOverride 可选的根目录覆盖。
     * @return 不可用原因字符串，满足全部条件时返回 `null`。
     */
    private fun checkRustChannelUnavailableReason(candidateRootOverride: File?): String? {
        if (!rustBridge.isAvailable) {
            return "Rust 原生引擎未加载，已自动降档至 MediaStore"
        }
        if (candidateRootOverride == null && !environment.canDirectReadExternalStorage()) {
            return "未具备外部存储直读权限，已自动降档至 MediaStore"
        }
        val root = candidateRootOverride ?: environment.externalStorageRoot()
        if (root == null || !root.exists() || !root.isDirectory || !root.canRead()) {
            return "外部存储根目录不可直接读取，已自动降档至 MediaStore"
        }
        return null
    }

    /**
     * 执行 Android MediaStore 分组查询通道并汇总耗时与分桶指标。
     *
     * @param kind 目标媒体分类。
     * @param engineTag 标记为标准 MediaStore 或自动降档 MediaStore。
     * @param fallbackReason 降档原因（非降档时为 `null`）。
     * @return 媒体文件夹扫描结果。
     */
    private fun runMediaStoreChannel(
        kind: MediaKind,
        engineTag: MediaScanEngine,
        fallbackReason: String?
    ): MediaFolderScanResult {
        val startNs = clockNanos()
        if (!environment.hasMediaStoreReadPermission(kind)) {
            return MediaFolderScanResult(
                kind = kind,
                folders = emptyList(),
                totalFileCount = 0,
                totalSizeBytes = 0L,
                engineUsed = engineTag,
                elapsedMs = elapsedMsSince(startNs),
                fallbackReason = fallbackReason ?: "尚未授予${kind.label}读取权限",
                mediaStoreElapsedMs = elapsedMsSince(startNs)
            )
        }
        val buckets = mediaStoreQuery.queryFolders(kind)
            .sortedWith(compareByDescending<MediaFolderBucket> { it.totalSizeBytes }.thenBy { it.displayName })
        val elapsed = elapsedMsSince(startNs)
        return MediaFolderScanResult(
            kind = kind,
            folders = buckets,
            totalFileCount = buckets.sumOf { it.fileCount },
            totalSizeBytes = buckets.sumOf { it.totalSizeBytes },
            engineUsed = engineTag,
            elapsedMs = elapsed,
            fallbackReason = fallbackReason,
            mediaStoreElapsedMs = elapsed
        )
    }

    /**
     * 执行 Rust 原生高速目录统计通道。
     *
     * 扫描外部存储常见媒体根目录（`DCIM`、`Pictures`、`Movies`、`Download`、微信/QQ 等）下的文件夹，
     * 按扩展名区分照片与视频避免混合目录（如 `DCIM/Camera`）误统计；同时对仅包含单一目标类型的纯净目录
     * 批量调用 Rust 4 线程目录统计接口 [RustDirectoryStatBridge.measureDirectoriesBytes] 加速体积汇总与校验。
     *
     * @param kind 目标媒体分类。
     * @param candidateRootOverride 可选的扫描根目录覆盖。
     * @param checkActive 遍历目录期间调用的协程取消检查回调。
     * @return 媒体文件夹扫描结果。
     */
    private fun runRustChannel(
        kind: MediaKind,
        candidateRootOverride: File?,
        checkActive: () -> Unit = {}
    ): MediaFolderScanResult {
        val startNs = clockNanos()
        val root = candidateRootOverride ?: environment.externalStorageRoot()
            ?: error("外部存储根目录不可用")

        val scanRoots = resolveCandidateMediaRoots(root, useFullRoot = candidateRootOverride != null)
        val folderAccumulators = LinkedHashMap<String, MutableFolderStats>()
        val pureSingleKindDirs = LinkedHashMap<String, List<String>>()

        val visitedDirs = HashSet<String>()
        val stack = ArrayDeque<File>()
        scanRoots.forEach { dir ->
            val dirPath = dir.toPath()
            // 允许根目录本身为系统挂载软链（如 /sdcard），其下子目录一律跳过符号链接防止循环或越界。
            val isAllowedRoot = dir == root || !Files.isSymbolicLink(dirPath)
            if (isAllowedRoot && dir.exists() && dir.isDirectory && dir.canRead()) {
                stack.addLast(dir)
            }
        }

        while (stack.isNotEmpty()) {
            checkActive()
            val currentDir = stack.removeLast()
            if (currentDir != root && Files.isSymbolicLink(currentDir.toPath())) continue
            val canonicalKey = runCatching { currentDir.canonicalPath }.getOrDefault(currentDir.absolutePath)
            if (!visitedDirs.add(canonicalKey)) continue
            if (isSkippedDirectory(currentDir)) continue

            val children = currentDir.listFiles() ?: continue
            // 若目录中存在 .nomedia 标记，遵循 Android 相册约定跳过该目录及其子目录
            if (children.any {
                    Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                        it.name.equals(".nomedia", ignoreCase = true)
                }
            ) {
                continue
            }

            var matchedCount = 0
            var matchedBytes = 0L
            var hasOtherFiles = false
            var hasSubDirs = false

            for (child in children) {
                val childPath = child.toPath()
                // 跳过符号链接目录与文件，避免重复统计或越界遍历外部存储之外的路径。
                if (Files.isSymbolicLink(childPath)) continue
                if (Files.isDirectory(childPath, LinkOption.NOFOLLOW_LINKS)) {
                    if (!isSkippedDirectory(child)) {
                        hasSubDirs = true
                        stack.addLast(child)
                    }
                } else if (Files.isRegularFile(childPath, LinkOption.NOFOLLOW_LINKS)) {
                    if (ExtendedFileOperations.matchesMediaKind(child.name, kind)) {
                        matchedCount++
                        matchedBytes += child.length().coerceAtLeast(0L)
                    } else {
                        hasOtherFiles = true
                    }
                }
            }

            if (matchedCount > 0) {
                val relPath = relativizeToRoot(root, currentDir)
                val normalized = ExtendedFileOperations.normalizeRelativeFolderPath(relPath)
                val acc = folderAccumulators.getOrPut(normalized) {
                    MutableFolderStats(
                        relativePath = normalized,
                        displayName = ExtendedFileOperations.extractFolderDisplayName(normalized),
                        absoluteDirPath = currentDir.absolutePath
                    )
                }
                acc.fileCount += matchedCount
                acc.totalSizeBytes += matchedBytes

                // 纯净单类叶子目录交由 Rust 4 线程目录统计通道批量校验 64 位字节总数
                if (!hasOtherFiles && !hasSubDirs) {
                    pureSingleKindDirs[normalized] = listOf(currentDir.absolutePath)
                }
            }
        }

        // 若存在纯净目录，复用 Rust 原生多线程统计通道校验大目录 64 位字节数
        if (pureSingleKindDirs.isNotEmpty()) {
            val rustMeasured = rustBridge.measureDirectoriesBytes(pureSingleKindDirs)
            if (rustMeasured != null) {
                for ((key, rustBytes) in rustMeasured) {
                    if (rustBytes > 0L) {
                        folderAccumulators[key]?.totalSizeBytes = rustBytes
                    }
                }
            }
        }

        val buckets = folderAccumulators.values
            .map { acc ->
                MediaFolderBucket(
                    bucketId = acc.relativePath.ifEmpty { "root" },
                    displayName = acc.displayName,
                    relativePath = acc.relativePath,
                    kind = kind,
                    fileCount = acc.fileCount,
                    totalSizeBytes = acc.totalSizeBytes,
                    absoluteDirPath = acc.absoluteDirPath
                )
            }
            .sortedWith(compareByDescending<MediaFolderBucket> { it.totalSizeBytes }.thenBy { it.displayName })

        val elapsed = elapsedMsSince(startNs)
        return MediaFolderScanResult(
            kind = kind,
            folders = buckets,
            totalFileCount = buckets.sumOf { it.fileCount },
            totalSizeBytes = buckets.sumOf { it.totalSizeBytes },
            engineUsed = MediaScanEngine.RUST_NATIVE,
            elapsedMs = elapsed,
            fallbackReason = null,
            rustElapsedMs = elapsed
        )
    }

    /**
     * 在 AUTO 模式下综合实测耗时与结果完整性，从 Rust 与 MediaStore 结果中挑选最优项。
     *
     * 决策原则：
     * - 仅单通道成功时直接采用成功通道；
     * - 双通道均成功时，若 Rust 耗时严格更短且未发生漏扫（目录覆盖不劣于 MediaStore），选用 Rust；
     *   否则选用 MediaStore（SQLite 索引通常在 Android 常规相册规模下更快且与系统图库 100% 一致）。
     *
     * @param kind 目标媒体分类。
     * @param rustResult Rust 通道结果（可空）。
     * @param mediaStoreResult MediaStore 通道结果（可空）。
     * @param totalElapsedMs 本次对比总耗时（毫秒）。
     * @return 最终胜出的 [MediaFolderScanResult]，同时附带双通道耗时以便诊断。
     */
    private fun selectOptimalResult(
        kind: MediaKind,
        rustResult: MediaFolderScanResult?,
        mediaStoreResult: MediaFolderScanResult?,
        totalElapsedMs: Long
    ): MediaFolderScanResult {
        if (rustResult != null && mediaStoreResult == null) {
            return rustResult
        }
        if (rustResult == null && mediaStoreResult != null) {
            return mediaStoreResult.copy(
                engineUsed = MediaScanEngine.AUTO_FALLBACK_MEDIA_STORE,
                fallbackReason = mediaStoreResult.fallbackReason ?: "Rust 通道执行失败，已自动降档至 MediaStore"
            )
        }
        if (rustResult == null && mediaStoreResult == null) {
            return MediaFolderScanResult(
                kind = kind,
                folders = emptyList(),
                totalFileCount = 0,
                totalSizeBytes = 0L,
                engineUsed = MediaScanEngine.MEDIA_STORE,
                elapsedMs = totalElapsedMs,
                fallbackReason = "双引擎均未能读取${kind.label}，请检查权限"
            )
        }

        val rust = rustResult!!
        val ms = mediaStoreResult!!
        val rustIsFasterAndComplete = rust.elapsedMs < ms.elapsedMs &&
            rust.totalFileCount >= ms.totalFileCount
        return if (rustIsFasterAndComplete) {
            rust.copy(
                rustElapsedMs = rust.elapsedMs,
                mediaStoreElapsedMs = ms.elapsedMs
            )
        } else {
            ms.copy(
                engineUsed = MediaScanEngine.MEDIA_STORE,
                rustElapsedMs = rust.elapsedMs,
                mediaStoreElapsedMs = ms.elapsedMs
            )
        }
    }

    /**
     * 解析外部存储中需要扫描的常见媒体根目录列表，避免全盘遍历无关缓存目录拖慢速度。
     *
     * @param root 外部存储根目录。
     * @param useFullRoot 若为 `true`（如测试临时目录），直接以 [root] 本身作为唯一扫描根。
     * @return 待扫描目录列表。
     */
    private fun resolveCandidateMediaRoots(root: File, useFullRoot: Boolean): List<File> {
        if (useFullRoot) return listOf(root)
        val candidates = COMMON_MEDIA_SUBDIRS
            .map { File(root, it) }
            .filter { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
        return if (candidates.isNotEmpty()) candidates else listOf(root)
    }

    /**
     * 执行可降级扫描块并在发生业务异常时返回 `null`，同时始终重新抛出 [CancellationException]。
     *
     * @param block 待执行的单通道扫描逻辑。
     * @return 成功时返回扫描结果；非取消异常返回 `null`。
     * @throws CancellationException 当协程取消时原样向上传播。
     */
    private inline fun <T> runCatchingNonCancellation(block: () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    /**
     * 计算目标目录相对于存储根目录的相对路径。
     *
     * @param root 存储根目录。
     * @param dir 目标子目录。
     * @return 使用 `/` 分隔的相对路径；若与根目录相同则返回空串 `""`。
     */
    private fun relativizeToRoot(root: File, dir: File): String {
        return runCatching {
            val rel = root.toPath().relativize(dir.toPath()).toString().replace(File.separatorChar, '/')
            if (rel == ".") "" else rel
        }.getOrDefault("")
    }

    /**
     * 判断目录是否为隐藏目录或系统缩略图缓存目录（应跳过避免污染相册列表）。
     *
     * @param dir 待检查目录。
     * @return 需要跳过返回 `true`。
     */
    private fun isSkippedDirectory(dir: File): Boolean {
        val name = dir.name
        if (name.startsWith(".")) return true
        return name.equals("thumbnails", ignoreCase = true) ||
            name.equals("cache", ignoreCase = true)
    }

    /**
     * 将起始纳秒时间戳转换为非负毫秒耗时。
     *
     * @param startNs 起始 `System.nanoTime()` 值。
     * @return 耗时毫秒数（下限为 `0L`）。
     */
    private fun elapsedMsSince(startNs: Long): Long =
        ((clockNanos() - startNs) / 1_000_000L).coerceAtLeast(0L)

    /**
     * 向系统日志输出结构化扫描指标（仅记录引擎、目录数、条目数与耗时，严禁输出敏感路径或文件名）。
     *
     * @param result 扫描结果。
     */
    private fun logScanSummary(result: MediaFolderScanResult) {
        runCatching {
            Log.i(
                TAG,
                "scan kind=${result.kind.name} engine=${result.engineUsed.code} " +
                    "folders=${result.folders.size} files=${result.totalFileCount} " +
                    "bytes=${result.totalSizeBytes} elapsed=${result.elapsedMs}ms " +
                    "rustMs=${result.rustElapsedMs} mediaStoreMs=${result.mediaStoreElapsedMs}"
            )
        }
    }

    /**
     * 文件夹统计累加内部可变结构。
     */
    private class MutableFolderStats(
        val relativePath: String,
        val displayName: String,
        val absoluteDirPath: String,
        var fileCount: Int = 0,
        var totalSizeBytes: Long = 0L
    )

    companion object {
        private const val TAG = "CrateBackup.MediaScan"

        /**
         * Android 常见相册与社交软件媒体目录（覆盖相机、截图、下载、微信、QQ、微博等）。
         */
        private val COMMON_MEDIA_SUBDIRS = listOf(
            "DCIM",
            "Pictures",
            "Movies",
            "Download",
            "Tencent/MicroMsg/WeiXin",
            "Tencent/QQ_Images",
            "Android/media/com.tencent.mm"
        )
    }
}

/**
 * 生产环境默认 Rust 目录统计桥接实现，复用 [RustBackupBridge.nativeAggregateAppDataStats] 的
 * `fallback_dirs` 4 线程并发统计能力。
 */
private class DefaultRustDirectoryStatBridge : RustDirectoryStatBridge {
    override val isAvailable: Boolean
        get() = RustBackupBridge.isNativeLoaded

    override fun measureDirectoriesBytes(folderPathsByKey: Map<String, List<String>>): Map<String, Long>? {
        if (!isAvailable || folderPathsByKey.isEmpty()) return null
        val dirsArr = JSONArray()
        for ((key, paths) in folderPathsByKey) {
            val pathArr = JSONArray()
            paths.forEach { pathArr.put(it) }
            dirsArr.put(
                JSONObject()
                    .put("app_key", key)
                    .put("paths", pathArr)
            )
        }
        val reqJson = JSONObject().put("fallback_dirs", dirsArr).toString()
        val rawResponse = runCatching {
            RustBackupBridge.nativeAggregateAppDataStats(reqJson)
        }.getOrNull() ?: return null

        return runCatching {
            val root = JSONObject(rawResponse)
            if (!root.optBoolean("ok", false)) return null
            val items = root.optJSONArray("items") ?: return emptyMap()
            val result = HashMap<String, Long>(items.length())
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i) ?: continue
                val key = obj.optString("app_key", "")
                if (key.isNotEmpty()) {
                    result[key] = obj.optLong("data_bytes", 0L).coerceAtLeast(0L)
                }
            }
            result
        }.getOrNull()
    }
}

/**
 * 生产环境 Android MediaStore 分组查询实现。
 *
 * 通过单次游标扫描按规范化 `RELATIVE_PATH`（API 29+）或 `BUCKET_DISPLAY_NAME` 聚合文件夹文件数与总字节数。
 *
 * @property context 应用上下文。
 */
private class AndroidMediaStoreFolderQuery(
    private val context: Context
) : MediaStoreFolderQuery {

    override fun queryFolders(kind: MediaKind): List<MediaFolderBucket> {
        val collection = when (kind) {
            MediaKind.PHOTOS -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            MediaKind.VIDEOS -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME
        )
        val grouped = LinkedHashMap<String, MutableBucketAccumulator>()
        context.contentResolver.query(
            collection,
            projection,
            null,
            null,
            null
        )?.use { cursor ->
            val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
            val relPathIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            val bucketNameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)

            while (cursor.moveToNext()) {
                val rawRelPath = if (relPathIdx >= 0 && !cursor.isNull(relPathIdx)) {
                    cursor.getString(relPathIdx)
                } else {
                    ""
                }
                val bucketName = if (bucketNameIdx >= 0 && !cursor.isNull(bucketNameIdx)) {
                    cursor.getString(bucketNameIdx)
                } else {
                    null
                }
                val normalized = ExtendedFileOperations.normalizeRelativeFolderPath(rawRelPath)
                val key = normalized.ifEmpty { bucketName?.trim().orEmpty() }
                val displayName = ExtendedFileOperations.extractFolderDisplayName(normalized, bucketName)
                val sizeBytes = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    cursor.getLong(sizeIdx).coerceAtLeast(0L)
                } else {
                    0L
                }
                val acc = grouped.getOrPut(key) {
                    MutableBucketAccumulator(
                        relativePath = normalized,
                        displayName = displayName
                    )
                }
                acc.fileCount++
                acc.totalSizeBytes += sizeBytes
            }
        }
        return grouped.entries.map { (key, acc) ->
            MediaFolderBucket(
                bucketId = key.ifEmpty { "root" },
                displayName = acc.displayName,
                relativePath = acc.relativePath,
                kind = kind,
                fileCount = acc.fileCount,
                totalSizeBytes = acc.totalSizeBytes
            )
        }
    }

    /**
     * MediaStore 单桶聚合内部累加器。
     */
    private class MutableBucketAccumulator(
        val relativePath: String,
        val displayName: String,
        var fileCount: Int = 0,
        var totalSizeBytes: Long = 0L
    )
}

/**
 * 生产环境 Android 权限与存储能力探测实现。
 *
 * @property context 应用上下文。
 */
private class AndroidMediaScanEnvironment(
    private val context: Context
) : MediaScanEnvironment {

    override fun hasMediaStoreReadPermission(kind: MediaKind): Boolean {
        return ExtendedArchiveContent.canReadMediaKind(context, kind)
    }

    override fun isPartialVisualPermissionOnly(kind: MediaKind): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        val fullPerm = when (kind) {
            MediaKind.PHOTOS -> Manifest.permission.READ_MEDIA_IMAGES
            MediaKind.VIDEOS -> Manifest.permission.READ_MEDIA_VIDEO
        }
        val hasFull = hasPermission(fullPerm)
        val hasPartial = hasPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        return !hasFull && hasPartial
    }

    override fun canDirectReadExternalStorage(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
        } else {
            hasPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    override fun externalStorageRoot(): File? {
        return runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
    }

    /**
     * 检查单个运行时权限是否已授予。
     *
     * @param permission Android 权限常量名。
     * @return 已授予返回 `true`。
     */
    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }
}
