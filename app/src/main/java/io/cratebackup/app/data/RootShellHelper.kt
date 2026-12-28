package io.cratebackup.app.data

import android.os.Build
import android.os.Process as AndroidProcess
import android.os.SystemClock
import android.util.Log
import io.cratebackup.app.BuildConfig
import io.cratebackup.app.domain.AppItem
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Root Shell 命令执行结果。
 *
 * @property exitCode 进程退出码；超时或启动失败时为负数。
 * @property stdout 标准输出（UTF-8 解码）。
 * @property stderr 标准错误输出（UTF-8 解码）。
 * @property timedOut 是否因超时被强制终止。
 */
data class ShellCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false
) {
    /**
     * 命令是否正常退出（未超时且退出码为 0）。
     */
    val isSuccess: Boolean
        get() = !timedOut && exitCode == 0
}

/**
 * 外部存储子目录的暂存结果标记。
 *
 * @property hasData 是否成功暂存 `Android/data/<pkg>`。
 * @property hasObb 是否成功暂存 `Android/obb/<pkg>`。
 * @property hasMedia 是否成功暂存 `Android/media/<pkg>`。
 */
data class ExternalStageResult(
    val hasData: Boolean = false,
    val hasObb: Boolean = false,
    val hasMedia: Boolean = false
) {
    /**
     * 是否至少成功暂存了任意一个外部目录。
     */
    val hasAny: Boolean
        get() = hasData || hasObb || hasMedia
}

/**
 * 单次批处理 `su` 暂存脚本执行后的聚合结果。
 *
 * @property hasCe 是否成功暂存 CE 私有数据（`data_ce`）。
 * @property hasDe 是否成功暂存 DE 私有数据（`data_de`）。
 * @property external 外部存储目录（`data`、`obb`、`media`）暂存结果。
 * @property grantedPermissions 提取出的目标用户已授予运行时权限列表。
 * @property plaintextSsaid 可读明文 XML 下的 SSAID，二进制格式或不存在时为空。
 * @property probeFailed 是否因 Root 授权、进程或目录读取失败而无法可靠确定源数据范围。
 */
data class BatchedRootStageResult(
    val hasCe: Boolean = false,
    val hasDe: Boolean = false,
    val external: ExternalStageResult = ExternalStageResult(),
    val grantedPermissions: List<String> = emptyList(),
    val plaintextSsaid: String? = null,
    val probeFailed: Boolean = false
)

/**
 * Root 权限检测与多用户/系统应用特权操作助手。
 *
 * 负责通过 `su` 执行带超时保护的特权操作：
 * - 检测当前设备是否具备 `uid=0` 权限，并枚举所有 Android 用户空间（主空间、MIUI/HyperOS 999 分身、工作空间 10 等）；
 * - 备份前通过 `am force-stop --user <userId> <pkg>` 减少并发写入，直读时核对目标用户的进程状态；
 * - 分别暂存 CE（`/data/user/<uid>/<pkg>`）、DE（`/data/user_de/<uid>/<pkg>`）与外部 `/data/media/<uid>/Android/{data,obb,media}/<pkg>`；
 * - 采集已授予运行时权限与（仅限明文 XML 的）SSAID，绝不触碰或破坏 Android 12+ ABX 二进制 XML；
 * - 还原时按目标 `<uid>` 安装 Base+Split APK、恢复 CE/DE/外部数据、按 `stat -c '%u:%g'` 修复属主与 SELinux 上下文并重新授予权限。
 */
open class RootShellHelper {

    /**
     * 检测当前设备是否具备可用的 Root（`su`）权限。
     *
     * @param timeoutMs 超时毫秒数，默认 4000ms。
     * @return 当 `su -c id` 返回成功且输出包含 `uid=0` 时返回 `true`。
     */
    open suspend fun isRootAvailable(timeoutMs: Long = 4_000L): Boolean {
        val result = execSu("id", timeoutMs)
        return result.isSuccess && result.stdout.contains("uid=0")
    }

    /**
     * 在与归档 CLI 相同的 su 挂载环境中验证共享目录。仅向已安装 APK 的独立入口发送 UTF-8 路径，
     * 防止路径出现在命令行、授权记录或应用日志中。IO 协程取消时沿用进程回收逻辑并向上传播。
     *
     * @param path 解析后的共享卷绝对路径，不接受私有目录、裸别名或穿越片段。
     * @return 独占创建、写入、重开核对、改名和清理全部成功时返回 true，超时或环境不支持时返回 false。
     */
    open suspend fun probeBackupDirectory(path: String): Boolean {
        currentCoroutineContext().ensureActive()
        if (!RootStoragePathResolver.isRootManagedPath(path)) return false
        // 用同一单调时钟约束独立子进程，避免已超时的授权操作随后才放行目录写入。
        val timeoutMs = 12_000L
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val request = "$deadline\n$path\u0000\n"
        val input = request.toByteArray(Charsets.UTF_8)
        if (input.size > 4096 || input.toString(Charsets.UTF_8) != request) return false
        val user = AndroidProcess.myUid() / 100_000
        val packageName = quoteShellArg(BuildConfig.APPLICATION_ID)
        val entry = quoteShellArg(RootBackupDirectoryProbe::class.java.name)
        // 仅使用系统包管理器返回的基础 APK，查询时隔离 stdin，保证探针能完整读取目录参数。
        val command = """
            apk=${'$'}(/system/bin/cmd package path --user $user $packageName </dev/null | /system/bin/head -n 1)
            case "${'$'}apk" in package:/*/base.apk) ;; *) exit 1 ;; esac
            export CLASSPATH="${'$'}{apk#package:}"
            exec /system/bin/app_process /system/bin $entry
        """.trimIndent()
        // 两种 su 参数共用一次超时预算。外层协程主动取消时，withTimeoutOrNull 仍会向上传播取消。
        val result = withTimeoutOrNull(timeoutMs) {
            execSuInternal(command, timeoutMs, null, null, input)
        } ?: return false
        return result.isSuccess && SystemClock.elapsedRealtime() < deadline &&
            result.stdout == RootBackupDirectoryProbe.SUCCESS
    }

    /**
     * 枚举设备上所有活跃的 Android 用户空间（例如主空间 0、MIUI/HyperOS 分身 999、工作资料 10 等）。
     *
     * @return `(userId, 中文空间标签)` 列表，至少包含 `(0, "主空间")`。
     */
    open suspend fun listAndroidUsers(): List<Pair<Int, String>> {
        val result = execSu("pm list users", timeoutMs = 10_000L)
        if (!result.isSuccess || result.stdout.isBlank()) {
            return listOf(0 to "主空间")
        }
        return parsePmListUsers(result.stdout)
    }

    /**
     * 查询指定用户空间下已安装的全部应用包名集合。
     *
     * @param userId 目标 Android 用户 ID。
     * @return 该用户空间下的合法包名集合。
     */
    open suspend fun listPackagesForUser(userId: Int): Set<String> {
        if (userId < 0) return emptySet()
        val result = execSu("pm list packages --user $userId", timeoutMs = 15_000L)
        if (!result.isSuccess || result.stdout.isBlank()) return emptySet()
        return parsePmListPackages(result.stdout)
    }

    /**
     * 通过单次 `su --mount-master -c` 批量运行 `du -sk` 统计所有用户空间下全部应用的数据目录大小。
     *
     * 覆盖 `/data/user/<uid>/<pkg>`（CE）、`/data/user_de/<uid>/<pkg>`（DE）以及 `/data/media/<uid>/Android/{data,obb,media}/<pkg>`，
     * 单次进程即可在约 0.5~1.5 秒内完成上千个应用的数据大小采集，全程使用 64 位 `Long` 字节数避免 30GB+ 大应用溢出。
     *
     * @param userIds 需要统计的 Android 用户 ID 列表（例如 `[0, 999]`）。
     * @return 以 `"$userId:$packageName"` 为键、累加字节数为值的映射表。
     */
    open suspend fun measureAllAppsDataSizesBatched(userIds: List<Int>): Map<String, Long> {
        val validIds = userIds.filter { it >= 0 }.distinct()
        if (validIds.isEmpty()) return emptyMap()
        val script = buildBatchedDuScript(validIds)
        val result = execSu(script, timeoutMs = 45_000L)
        if (result.stdout.isBlank()) return emptyMap()
        return parseBatchedDuOutput(result.stdout)
    }

    /**
     * 通过单次轻量 `su` 调用读取 Android 系统预计算的 `/data/system/diskstats_cache.json` 缓存，
     * 并在需要时顺带授予本应用 `GET_USAGE_STATS` 权限，使 `StorageStatsManager` 可直接复用系统设置内核配额。
     *
     * 相较于遍历全盘目录的 `du -sk`（耗时十余秒至超时），本方法仅读取 ~22KB 系统缓存文件，实机耗时约 20~40ms。
     *
     * @param selfPackageName 当前应用包名（用于校验并授予 `GET_USAGE_STATS`）。
     * @param grantUsageStats 是否顺带执行 `appops set <pkg> GET_USAGE_STATS allow`。
     * @return `/data/system/diskstats_cache.json` 的原始 UTF-8 JSON 文本；不存在或读取失败时返回 `null`。
     */
    open suspend fun readDiskStatsCacheAndEnsureUsageStats(
        selfPackageName: String,
        grantUsageStats: Boolean
    ): String? {
        if (!isValidPackageName(selfPackageName)) return null
        val script = buildDiskStatsAndUsageStatsScript(selfPackageName, grantUsageStats)
        val result = execSu(script, timeoutMs = 8_000L)
        val raw = result.stdout.trim()
        return raw.takeIf { it.startsWith("{") && it.endsWith("}") }
    }

    /**
     * 仅针对指定分身用户空间（`userId != 0`）下的具体应用包执行定点 `du -sk`，返回原始标准输出交由 Rust 解析。
     *
     * 仅扫描传入的少量分身应用（通常 2~20 个），避免对主空间数百个应用执行全盘 `du -sk` 造成严重 I/O 卡顿。
     *
     * @param packagesByUser 按非零 `userId` 分组的合法应用包名列表。
     * @return `du -sk` 原始标准输出文本；无目标或执行失败时返回空串。
     */
    open suspend fun measureScopedPackagesDuStdout(packagesByUser: Map<Int, List<String>>): String {
        val script = buildScopedDuScript(packagesByUser)
        if (script.isEmpty()) return ""
        val result = execSu(script, timeoutMs = 20_000L)
        return result.stdout
    }

    /**
     * 零暂存 Root 直读模式的前置轻量探测：枚举非空数据目录并采集权限与明文 SSAID。
     * 在 IO 进程读取元信息，应用进程状态由原生打包前的专用步骤确认。
     *
     * @param userId 目标 Android 用户 ID。
     * @param packageName 目标应用包名。
     * @param metaDir 仅存放几十 KB 权限与 SSAID 元信息的轻量目录。
     * @param callerUid 当前 CrateBackup 进程的 UID。
     * @param cancelCheck 可选取消检测回调。
     * @return 探测结果，命令失败时标记 probeFailed，禁止继续提交不完整的备份。
     */
    open suspend fun prepareRootDirectMetadata(
        userId: Int,
        packageName: String,
        metaDir: File,
        callerUid: Int,
        cancelCheck: (() -> Boolean)? = null
    ): BatchedRootStageResult {
        if (userId < 0 || !isValidPackageName(packageName)) return BatchedRootStageResult()
        val script = buildDirectRootProbeScript(
            userId = userId,
            packageName = packageName,
            metaDirPath = metaDir.absolutePath,
            callerUid = callerUid
        )
        var hasCe = false
        var hasDe = false
        var hasExtData = false
        var hasExtObb = false
        var hasExtMedia = false

        val result = execSu(
            command = script,
            timeoutMs = 30_000L,
            cancelCheck = cancelCheck,
            onStdoutLine = { line ->
                when (line.trim()) {
                    "@@HAS:ce" -> hasCe = true
                    "@@HAS:de" -> hasDe = true
                    "@@HAS:ext_data" -> hasExtData = true
                    "@@HAS:ext_obb" -> hasExtObb = true
                    "@@HAS:ext_media" -> hasExtMedia = true
                }
            }
        )
        if (cancelCheck?.invoke() == true) {
            return BatchedRootStageResult()
        }
        // ColorOS 可能在预热下一应用时撤销授权，不能把探测失败当作没有数据。
        if (!result.isSuccess) return BatchedRootStageResult(probeFailed = true)

        val dumpsysFile = File(metaDir, "dumpsys_package.txt")
        val grantedPerms = if (dumpsysFile.exists() && dumpsysFile.canRead()) {
            val raw = runCatching { dumpsysFile.readText(Charsets.UTF_8) }.getOrDefault("")
            dumpsysFile.delete()
            parseGrantedRuntimePermissions(raw, userId)
        } else {
            emptyList()
        }

        val ssaidXmlFile = File(metaDir, "ssaid.xml")
        val plaintextSsaid = if (ssaidXmlFile.exists() && ssaidXmlFile.canRead()) {
            val raw = runCatching { ssaidXmlFile.readText(Charsets.UTF_8) }.getOrDefault("")
            ssaidXmlFile.delete()
            parsePlaintextSsaid(raw, packageName)
        } else {
            null
        }

        if (grantedPerms.isNotEmpty() || !plaintextSsaid.isNullOrBlank()) {
            metaDir.mkdirs()
            if (grantedPerms.isNotEmpty()) {
                File(metaDir, "permissions.txt").writeText(grantedPerms.joinToString("\n"), Charsets.UTF_8)
            }
            if (!plaintextSsaid.isNullOrBlank()) {
                File(metaDir, "ssaid.txt").writeText(plaintextSsaid, Charsets.UTF_8)
            }
        }

        return BatchedRootStageResult(
            hasCe = hasCe,
            hasDe = hasDe,
            external = ExternalStageResult(
                hasData = hasExtData,
                hasObb = hasExtObb,
                hasMedia = hasExtMedia
            ),
            grantedPermissions = grantedPerms,
            plaintextSsaid = plaintextSsaid
        )
    }

    /**
     * 以当前模式允许的身份只读校验归档。IO 协程负责启动进程，取消时由进程执行器关闭管道。
     *
     * @param cli 应用随包提供的可执行文件。
     * @param request 私有 UTF-8 请求文件，调用方在返回后清理。
     * @param asRoot 仅限已核对的 Root 备份目录，普通模式绝不调用 su。
     * @param onProgress 管道读取协程串行回传已处理字节和总量，不输出请求或清单。
     * @return 结构化结果，启动失败、超时或无结果时返回 null。
     */
    open suspend fun runArchiveVerifyCli(
        cli: File,
        request: File,
        asRoot: Boolean,
        onProgress: (Long, Long) -> Unit
    ): String? = withContext(Dispatchers.IO) {
        val args = listOf(cli.absolutePath, "--verify", "--request", request.absolutePath)
        val threads = currentCoroutineContext()[NativeThreadBudget]?.threads?.coerceIn(1, 8)
        var json: String? = null
        /** 仅解析约定的进度和终态行，忽略 su 实现的额外输出。 */
        val receive: (String) -> Unit = { line ->
            when {
                line.startsWith("@@RESULT:") -> json = line.removePrefix("@@RESULT:")
                line.startsWith("@@PROGRESS:") -> {
                    val event = JSONObject(line.removePrefix("@@PROGRESS:"))
                    onProgress(event.optLong("bytesProcessed"), event.optLong("totalBytes"))
                }
            }
        }
        val result = if (asRoot) {
            val prefix = threads?.let { "RAYON_NUM_THREADS=$it " }.orEmpty()
            execSu(prefix + args.joinToString(" ") { quoteShellArg(it) }, 1_800_000L, null, receive)
        } else {
            runProcess(args, 1_800_000L, null, receive, rayonThreads = threads)
        }
        json.takeIf { result.isSuccess }
    }

    /**
     * 以 `uid=0`（`su --mount-master`）直接启动 Rust 原生零暂存打包 CLI，
     * 读取实时进度并归还输出属主。直读应用数据时，在同一个 Root Shell 内先确认指定用户的应用进程已停止。
     *
     * @param cliExecutablePath `libcratebackup_cli.so` 的绝对路径。
     * @param requestJsonFile 包含打包参数的临时 UTF-8 JSON 文件。
     * @param chownTargets 仅包含本次普通归档及索引，CDC 仓库传空列表。
     * @param callerUid 调用方应用进程 UID。
     * @param cancelCheck 可选取消检测回调。
     * @param appToStop 需要停止的目标应用。仅写入 Root 目标或打包扩展数据时为空。
     * @param onProgress 实时进度回调（参数依次为 `chunkIndex, totalChunks, bytesProcessed, totalBytes, speedBytesPerSec`）。
     * @return `@@RESULT:` 中的 JSON。停进程失败返回业务错误，Shell 异常退出或缺少结果时返回空值。
     */
    open suspend fun runRootNativeBackupCli(
        cliExecutablePath: String,
        requestJsonFile: File,
        chownTargets: List<String>,
        callerUid: Int,
        cancelCheck: (() -> Boolean)? = null,
        appToStop: AppItem? = null,
        onProgress: ((Int, Int, Long, Long, Long) -> Unit)? = null
    ): String? {
        if (cancelCheck?.invoke() == true) return null
        // 仅向这一条 CLI 命令传递整数额度，不修改应用、su 服务或其他批次的全局环境。
        val prefix = currentCoroutineContext()[NativeThreadBudget]?.let { budget ->
            val threads = budget.threads.coerceIn(1, 8)
            val rayon = maxOf(1, threads / 3)
            val compression = if (threads <= 2) 0 else threads - rayon
            "RAYON_NUM_THREADS=$rayon CRATEBACKUP_ZSTD_THREADS=$compression "
        }.orEmpty()
        val stopScript = appToStop?.let { buildStopBeforeRootBackupScript(it.userId, it.packageName) }.orEmpty()
        val script = stopScript + prefix + buildRootNativeBackupCliScript(
            cliExecutablePath = cliExecutablePath,
            requestJsonPath = requestJsonFile.absolutePath,
            chownTargets = chownTargets,
            callerUid = callerUid
        )

        var resultJson: String? = null
        // 超大应用（如 25GB+ 微信）允许最长 30 分钟流式直读压缩，随时可通过 cancelCheck 秒级取消。
        val result = execSu(
            command = script,
            timeoutMs = 1_800_000L,
            cancelCheck = cancelCheck,
            onStdoutLine = { line ->
                when {
                    line.startsWith("@@PROGRESS:") -> {
                        val payload = line.removePrefix("@@PROGRESS:")
                        runCatching {
                            val obj = JSONObject(payload)
                            onProgress?.invoke(
                                obj.optInt("chunkIndex", 0),
                                obj.optInt("totalChunks", 64),
                                obj.optLong("bytesProcessed", 0L),
                                obj.optLong("totalBytes", 0L),
                                obj.optLong("speedBytesPerSec", 0L)
                            )
                        }
                    }

                    line.startsWith("@@RESULT:") -> {
                        resultJson = line.removePrefix("@@RESULT:").trim()
                    }
                }
            }
        )
        // 必须校验退出码，避免 CLI 已打印 @@RESULT: 但后续 chown/chmod 失败时误信结果并遗留 root 属主文件。
        if (!result.isSuccess) {
            runCatching {
                Log.w(
                    "CrateBackup.RootDirect",
                    "native CLI exited abnormally: exit=${result.exitCode} timedOut=${result.timedOut}"
                )
            }
            return null
        }
        return resultJson
    }

    /**
     * 通过单次 `su -c` 批处理脚本一次性完成应用停服、CE/DE/外部数据暂存、运行时权限导出与 ABX 安全 SSAID 采集。
     *
     * 相较于逐项启动 5~6 次独立 `su` 进程，单脚本合并执行可显著降低每个应用的特权启动开销（约节省 300~600ms/应用）。
     * 执行期间通过并行排空 `stdout`/`stderr` 彻底杜绝 64KB 管道死锁，并实时解析 `@@STAGE:*` 标记回调子阶段进度，
     * 同时监听 [cancelCheck] 以在用户点击取消时迅速终止 `su` 子进程。
     *
     * @param userId 目标 Android 用户 ID。
     * @param packageName 目标应用包名。
     * @param stagingRootDir 本次应用的私有暂存根目录。
     * @param callerUid 当前 CrateBackup 进程的 UID。
     * @param cancelCheck 可选取消检测回调，返回 `true` 时立即强杀子进程中止暂存。
     * @param onStageUpdate 可选子阶段中文状态提示回调（如 `"正在暂存私有数据 (CE)..."`）。
     * @return 聚合后的 [BatchedRootStageResult]。
     */
    open suspend fun stageAllBackupDataBatched(
        userId: Int,
        packageName: String,
        stagingRootDir: File,
        callerUid: Int,
        cancelCheck: (() -> Boolean)? = null,
        onStageUpdate: ((String) -> Unit)? = null
    ): BatchedRootStageResult {
        if (userId < 0 || !isValidPackageName(packageName)) return BatchedRootStageResult()
        val script = buildBatchedBackupStageScript(
            userId = userId,
            packageName = packageName,
            stagingRootDirPath = stagingRootDir.absolutePath,
            callerUid = callerUid
        )
        val stageStartMs = System.currentTimeMillis()
        val result = execSu(
            command = script,
            timeoutMs = 180_000L,
            cancelCheck = cancelCheck,
            onStdoutLine = { line ->
                val stageMessage = mapStageMarkerToLabel(line)
                if (stageMessage != null) {
                    onStageUpdate?.invoke(stageMessage)
                }
            }
        )
        if (cancelCheck?.invoke() == true) {
            return BatchedRootStageResult()
        }

        val ceDir = File(stagingRootDir, "data_ce")
        val deDir = File(stagingRootDir, "data_de")
        val extDataDir = File(stagingRootDir, "external_data")
        val extObbDir = File(stagingRootDir, "external_obb")
        val extMediaDir = File(stagingRootDir, "external_media")
        val metaDir = File(stagingRootDir, "meta")

        val dumpsysFile = File(metaDir, "dumpsys_package.txt")
        val grantedPerms = if (dumpsysFile.exists() && dumpsysFile.canRead()) {
            val raw = runCatching { dumpsysFile.readText(Charsets.UTF_8) }.getOrDefault("")
            dumpsysFile.delete()
            parseGrantedRuntimePermissions(raw, userId)
        } else {
            emptyList()
        }

        val ssaidXmlFile = File(metaDir, "ssaid.xml")
        val plaintextSsaid = if (ssaidXmlFile.exists() && ssaidXmlFile.canRead()) {
            val raw = runCatching { ssaidXmlFile.readText(Charsets.UTF_8) }.getOrDefault("")
            ssaidXmlFile.delete()
            parsePlaintextSsaid(raw, packageName)
        } else {
            null
        }

        if (grantedPerms.isNotEmpty() || !plaintextSsaid.isNullOrBlank()) {
            metaDir.mkdirs()
            if (grantedPerms.isNotEmpty()) {
                File(metaDir, "permissions.txt").writeText(
                    grantedPerms.joinToString("\n"),
                    Charsets.UTF_8
                )
            }
            if (!plaintextSsaid.isNullOrBlank()) {
                File(metaDir, "ssaid.txt").writeText(plaintextSsaid, Charsets.UTF_8)
            }
        }

        val ceFiles = ceDir.listFiles()
        val deFiles = deDir.listFiles()
        val extDataFiles = extDataDir.listFiles()
        val extObbFiles = extObbDir.listFiles()
        val extMediaFiles = extMediaDir.listFiles()

        val hasCe = ceDir.exists() && !ceFiles.isNullOrEmpty()
        val hasDe = deDir.exists() && !deFiles.isNullOrEmpty()
        val extResult = ExternalStageResult(
            hasData = extDataDir.exists() && !extDataFiles.isNullOrEmpty(),
            hasObb = extObbDir.exists() && !extObbFiles.isNullOrEmpty(),
            hasMedia = extMediaDir.exists() && !extMediaFiles.isNullOrEmpty()
        )

        // 记录非敏感结构化诊断信息（含阶段耗时与超时状态），便于实机确认 CE/DE 与外部目录暂存效率。
        val elapsedMs = (System.currentTimeMillis() - stageStartMs).coerceAtLeast(0L)
        runCatching {
            Log.i(
                "CrateBackup.RootStage",
                "staged u$userId:$packageName elapsed=${elapsedMs}ms exit=${result.exitCode} timedOut=${result.timedOut} " +
                    "hasCe=$hasCe(entries=${ceFiles?.size ?: 0}) " +
                    "hasDe=$hasDe(entries=${deFiles?.size ?: 0}) " +
                    "ext=(data=${extResult.hasData},obb=${extResult.hasObb},media=${extResult.hasMedia}) " +
                    "perms=${grantedPerms.size}"
            )
        }

        return BatchedRootStageResult(
            hasCe = hasCe,
            hasDe = hasDe,
            external = extResult,
            grantedPermissions = grantedPerms,
            plaintextSsaid = plaintextSsaid
        )
    }

    /**
     * 备份前强制停止指定用户空间下的目标应用，确保 SQLite WAL/SHM 与 `shared_prefs` 完整刷盘。
     *
     * @param userId 目标用户 ID。
     * @param packageName 应用包名。
     * @return 命令执行结果。
     */
    open suspend fun forceStopPackage(userId: Int, packageName: String): ShellCommandResult {
        if (userId < 0 || !isValidPackageName(packageName)) {
            return ShellCommandResult(-1, "", "非法用户或包名参数")
        }
        val qPkg = quoteShellArg(packageName)
        return execSu("am force-stop --user $userId $qPkg", timeoutMs = 15_000L)
    }

    /**
     * 暂存目标应用在指定用户空间下的 Credential Encrypted (CE) 私有数据目录 `/data/user/<uid>/<pkg>`。
     *
     * 自动排除 `cache`、`code_cache`、`lib`、`no_backup` 等无需归档或可重建目录，并交还当前进程可读权限。
     *
     * @param userId 目标用户 ID。
     * @param packageName 目标应用包名。
     * @param stagingDestDir 暂存输出目录。
     * @param callerUid 当前 CrateBackup 进程的 UID。
     * @return 成功暂存且目录非空时返回 `true`。
     */
    open suspend fun stagePrivateDataCe(
        userId: Int,
        packageName: String,
        stagingDestDir: File,
        callerUid: Int
    ): Boolean {
        if (userId < 0 || !isValidPackageName(packageName)) return false
        val srcPath = "/data/user/$userId/$packageName"
        val script = buildStagePrivateDataCeScript(srcPath, stagingDestDir.absolutePath, callerUid)
        val result = execSu(script, timeoutMs = 120_000L)
        return result.isSuccess && stagingDestDir.exists() && (stagingDestDir.listFiles()?.isNotEmpty() == true)
    }

    /**
     * 暂存目标应用在指定用户空间下的 Device Encrypted (DE) 私有数据目录 `/data/user_de/<uid>/<pkg>`。
     *
     * 自动排除 `cache` 与 `code_cache` 子目录。
     *
     * @param userId 目标用户 ID。
     * @param packageName 目标应用包名。
     * @param stagingDestDir DE 暂存输出目录。
     * @param callerUid 当前 CrateBackup 进程的 UID。
     * @return 成功暂存且目录非空时返回 `true`。
     */
    open suspend fun stagePrivateDataDe(
        userId: Int,
        packageName: String,
        stagingDestDir: File,
        callerUid: Int
    ): Boolean {
        if (userId < 0 || !isValidPackageName(packageName)) return false
        val srcPath = "/data/user_de/$userId/$packageName"
        val script = buildStagePrivateDataDeScript(srcPath, stagingDestDir.absolutePath, callerUid)
        val result = execSu(script, timeoutMs = 120_000L)
        return result.isSuccess && stagingDestDir.exists() && (stagingDestDir.listFiles()?.isNotEmpty() == true)
    }

    /**
     * 暂存目标应用在 `/data/media/<uid>/Android/{data,obb,media}/<pkg>` 下的全部可读外部目录。
     *
     * @param userId 目标用户 ID。
     * @param packageName 目标应用包名。
     * @param stagingRootDir 外部数据暂存根目录（将在内部创建 `external_data`、`external_obb`、`external_media`）。
     * @param callerUid 当前 CrateBackup 进程的 UID。
     * @return 指示三类外部目录各自暂存状态的 [ExternalStageResult]。
     */
    open suspend fun stageExternalMediaDirs(
        userId: Int,
        packageName: String,
        stagingRootDir: File,
        callerUid: Int
    ): ExternalStageResult {
        if (userId < 0 || !isValidPackageName(packageName)) return ExternalStageResult()
        val dataDest = File(stagingRootDir, "external_data")
        val obbDest = File(stagingRootDir, "external_obb")
        val mediaDest = File(stagingRootDir, "external_media")

        val hasData = stageSingleExternalDir(
            srcPath = "/data/media/$userId/Android/data/$packageName",
            destDir = dataDest,
            callerUid = callerUid,
            excludeCache = true
        )
        val hasObb = stageSingleExternalDir(
            srcPath = "/data/media/$userId/Android/obb/$packageName",
            destDir = obbDest,
            callerUid = callerUid,
            excludeCache = false
        )
        val hasMedia = stageSingleExternalDir(
            srcPath = "/data/media/$userId/Android/media/$packageName",
            destDir = mediaDest,
            callerUid = callerUid,
            excludeCache = false
        )
        return ExternalStageResult(hasData = hasData, hasObb = hasObb, hasMedia = hasMedia)
    }

    /**
     * 通过 `dumpsys package <pkg>` 提取目标应用在指定用户空间中已授予的运行时权限列表。
     *
     * @param userId 目标用户 ID。
     * @param packageName 应用包名。
     * @return 已授予的权限名列表（例如 `android.permission.CAMERA`）。
     */
    open suspend fun queryGrantedRuntimePermissions(
        userId: Int,
        packageName: String
    ): List<String> {
        if (userId < 0 || !isValidPackageName(packageName)) return emptyList()
        val qPkg = quoteShellArg(packageName)
        val result = execSu("dumpsys package $qPkg", timeoutMs = 15_000L)
        if (!result.isSuccess || result.stdout.isBlank()) return emptyList()
        return parseGrantedRuntimePermissions(result.stdout, userId)
    }

    /**
     * 安全尝试读取目标应用的明文 SSAID（仅当 `settings_ssaid.xml` 为明文 XML 时解析）。
     *
     * 在 Android 12+ 设备上 `settings_ssaid.xml` 通常为 ABX 二进制格式（以 `ABX\0` 开头），
     * 本方法严格检测文件头，若非明文 XML 则直接返回 `null`，绝不尝试解析或改写二进制 XML。
     *
     * @param userId 目标用户 ID。
     * @param packageName 目标应用包名。
     * @return 可读明文 SSAID 字符串；不可读或为 ABX 二进制格式时返回 `null`。
     */
    open suspend fun readPlaintextSsaidOrNull(
        userId: Int,
        packageName: String
    ): String? {
        if (userId < 0 || !isValidPackageName(packageName)) return null
        val qPath = quoteShellArg("/data/system/users/$userId/settings_ssaid.xml")
        val script = "if [ -f $qPath ]; then head -c 4 $qPath | grep -q '<?xm' && cat $qPath; fi"
        val result = execSu(script, timeoutMs = 8_000L)
        if (!result.isSuccess || result.stdout.isBlank()) return null
        return parsePlaintextSsaid(result.stdout, packageName)
    }

    /**
     * 通过 Root 权限向指定用户空间静默安装单个或一组 Split APK。
     *
     * @param userId 目标安装用户 ID。
     * @param apkFiles 待安装的 APK 文件列表。
     * @return 命令执行结果。
     */
    open suspend fun installApksAsRoot(
        userId: Int,
        apkFiles: List<File>
    ): ShellCommandResult {
        if (userId < 0 || apkFiles.isEmpty()) {
            return ShellCommandResult(exitCode = -1, stdout = "", stderr = "未找到可安装的 APK 文件或用户 ID 无效")
        }
        val script = buildInstallApksScript(userId, apkFiles)
        return execSu(script, timeoutMs = 180_000L)
    }

    /**
     * 兼容私有数据单独恢复入口，IO 协程中保留系统目录属性并在失败或取消时回滚。
     * @param userId Android 用户号。
     * @param packageName 已安装的应用包名。
     * @param unpackedCeDir 旧版 data 或新版 data_ce 目录，为空表示跳过。
     * @param unpackedDeDir 设备加密数据目录，为空表示跳过。
     * @param cancelCheck 可选取消检测，提交前生效。
     * @return 事务提交结果，失败提示不含路径。
     */
    open suspend fun restorePrivateDataCeAndDe(
        userId: Int,
        packageName: String,
        unpackedCeDir: File?,
        unpackedDeDir: File?,
        cancelCheck: (() -> Boolean)? = null
    ): ShellCommandResult = AppDataRestoreTransaction(this, userId, packageName).execute(
        buildMap {
            unpackedCeDir?.let { put("ce", it) }
            unpackedDeDir?.let { put("de", it) }
        },
        cancelCheck
    )

    /**
     * 兼容外部数据单独恢复入口，使用同卷事务避免覆盖后无法撤销。
     * @param userId Android 用户号。
     * @param packageName 已安装的应用包名。
     * @param unpackedRootDir 私有解包目录，按约定的子目录选择分区。
     * @param cancelCheck 可选取消检测，提交前生效。
     * @return IO 协程中的事务结果，异常或取消时自动尝试回滚。
     */
    open suspend fun restoreExternalMediaDirs(
        userId: Int,
        packageName: String,
        unpackedRootDir: File,
        cancelCheck: (() -> Boolean)? = null
    ): ShellCommandResult = AppDataRestoreTransaction(this, userId, packageName).execute(
        listOf("data", "obb", "media").associateWith { File(unpackedRootDir, "external_$it") }
            .filterValues { it.exists() },
        cancelCheck
    )

    /**
     * 在 Root 模式下静默为当前应用授予系统相册媒体读取权限（含 `pm grant` 与 `appops set`），
     * 避免 Android 13–15+ 弹出运行时权限弹窗或系统照片选择器（「媒体选择工具」）。
     *
     * - API 33+（Android 13 及以上）：授予 `READ_MEDIA_IMAGES` 与 `READ_MEDIA_VIDEO`，并同步放行对应 `appops`；
     * - API 32 及以下（Android 12 及以下）：授予 `READ_EXTERNAL_STORAGE` 并同步放行 `appops`。
     *
     * @param packageName 需要授予媒体读取权限的应用包名（通常为本应用自身包名）。
     * @param userId 目标 Android 用户 ID，默认主空间 `0`。
     * @param sdkInt 当前系统 API 级别（默认读取 [Build.VERSION.SDK_INT]，便于单元测试覆盖不同版本分支）。
     * @return 当 `su` 命令正常执行结束时返回 `true`，包名/用户非法或特权执行失败时返回 `false`。
     */
    open suspend fun ensureMediaPermissionsViaRoot(
        packageName: String,
        userId: Int = 0,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Boolean {
        if (userId < 0 || !isValidPackageName(packageName)) return false
        val script = buildEnsureMediaPermissionsScript(
            packageName = packageName,
            userId = userId,
            sdkInt = sdkInt
        )
        if (script.isEmpty()) return false
        val result = execSu(script, timeoutMs = 15_000L)
        return result.isSuccess
    }

    /**
     * 在还原完成后为目标用户空间重新授予归档清单中记录的运行时权限。
     *
     * 单条权限授予失败不会中断整体流程（部分系统版本可能已移除旧权限）。设备日志访问权限由系统单独确认，旧归档中的 `READ_LOGS` 也会在此过滤。
     *
     * @param userId 目标用户 ID。
     * @param packageName 目标应用包名。
     * @param permissions 需要重新授予的权限列表。
     * @return 命令执行结果。
     */
    open suspend fun regrantRuntimePermissions(
        userId: Int,
        packageName: String,
        permissions: List<String>
    ): ShellCommandResult {
        if (userId < 0 || !isValidPackageName(packageName) || permissions.isEmpty()) {
            return ShellCommandResult(exitCode = 0, stdout = "", stderr = "")
        }
        val validPerms = filterRestorableRuntimePermissions(permissions)
        if (validPerms.isEmpty()) {
            return ShellCommandResult(exitCode = 0, stdout = "", stderr = "")
        }
        val qPkg = quoteShellArg(packageName)
        val script = validPerms.joinToString(" ; ") { perm ->
            "pm grant --user $userId $qPkg ${quoteShellArg(perm)} 2>/dev/null || true"
        }
        return execSu(script, timeoutMs = 30_000L)
    }

    /**
     * 暂存单个外部存储子目录的内部辅助方法。
     *
     * @param srcPath 源外部目录路径。
     * @param destDir 暂存目标目录。
     * @param callerUid 调用方应用 UID。
     * @param excludeCache 是否排除 `cache` 目录。
     * @return 暂存成功且非空时返回 `true`。
     */
    private suspend fun stageSingleExternalDir(
        srcPath: String,
        destDir: File,
        callerUid: Int,
        excludeCache: Boolean
    ): Boolean {
        val script = buildStageExternalDirScript(srcPath, destDir.absolutePath, callerUid, excludeCache)
        val result = execSu(script, timeoutMs = 120_000L)
        return result.isSuccess && destDir.exists() && (destDir.listFiles()?.isNotEmpty() == true)
    }

    /**
     * 在 `Dispatchers.IO` 线程池中执行单条特权命令，优先使用 `su --mount-master -c <command>` 进入全局挂载命名空间，
     * 避免 Android 11–15 应用隔离挂载命名空间屏蔽其他应用的 `/data/user/<uid>/<pkg>` 与 `/data/user_de/<uid>/<pkg>`。
     * 若旧版 `su` 不支持 `--mount-master` 参数，则自动降级回 `su -c <command>`；全程带并发流排空与超时强制回收。
     *
     * @param command 需要在 root shell 中执行的命令脚本。
     * @param timeoutMs 最大等待时间（毫秒）。
     * @return 执行结果，包括退出码、UTF-8 输出与超时状态。
     */
    open suspend fun execSu(command: String, timeoutMs: Long = 30_000L): ShellCommandResult =
        execSu(command = command, timeoutMs = timeoutMs, cancelCheck = null, onStdoutLine = null)

    /**
     * 通过 Root 将外置存储卷上的单个文件复制到应用私有暂存目录。
     *
     * 该方法只用于外置卷直写归档在校验或还原前的短时读取，源文件始终保留在原位置。
     * IO 协程执行复制脚本后归还属主，限制文件权限并尝试修复 SELinux 标签，失败或取消时清理副本。
     *
     * @param sourcePath Root 可读的源文件绝对路径。
     * @param destination 私有暂存目录中的目标文件。
     * @param cancelCheck 可选取消状态检查回调。
     * @return 复制成功且目标文件存在时返回 `true`。
     */
    open suspend fun copyRootFileToApp(
        sourcePath: String,
        destination: File,
        cancelCheck: (() -> Boolean)? = null
    ): Boolean {
        if (!RootStoragePathResolver.isRootManagedPath(sourcePath)) return false
        val parent = destination.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) return false
        val uid = runCatching { AndroidProcess.myUid() }.getOrDefault(-1)
        if (uid < 0) return false
        val qSource = quoteShellArg(sourcePath)
        val qDestination = quoteShellArg(destination.absolutePath)
        val script = "test -f $qSource && test ! -L $qSource || exit 2; cp -f -- $qSource $qDestination || exit 3; " +
            "chown $uid:$uid -- $qDestination && chmod 600 -- $qDestination || exit 4; " +
            "(restorecon -F $qDestination 2>/dev/null || true)"
        val result = execSu(script, timeoutMs = 180_000L, cancelCheck = cancelCheck, onStdoutLine = null)
        val ok = result.isSuccess && destination.isFile && destination.canRead()
        if (!ok) {
            runCatching { destination.delete() }
        }
        return ok
    }

    /**
     * 通过 Root 让原生工具只读取快照引用的分块。归属、权限和标签仅作用于本次私有解包树。
     *
     * @param cli 当前 APK 随附的可执行文件。
     * @param request 由调用方写入并回收的 UTF-8 私有请求，必须与目标目录同级。
     * @param target 调用方新建的空目录，拒绝符号链接和路径别名。
     * @param callerUid 应用进程 UID，须与创建目录的进程相同。
     * @param cancelFlag 共享取消标记，轮询期间通知原生进程停止。
     * @param callback 在 IO 管道协程转发分块进度，忽略非协议输出。
     * @return 成功时返回清单，缺少结果、权限修复失败或取消时返回空；协程取消继续传播。
     */
    internal suspend fun restoreCdcAsRoot(
        cli: File,
        request: File,
        target: File,
        callerUid: Int,
        cancelFlag: File,
        callback: io.cratebackup.app.nativebridge.BackupProgressCallback
    ): String? = withContext(Dispatchers.IO) {
        if (callerUid <= 0 || callerUid != AndroidProcess.myUid() || cancelFlag.exists() ||
            target.name != "payload" || target.parentFile != request.parentFile ||
            target.canonicalFile != target.absoluteFile || request.canonicalFile != request.absoluteFile ||
            !request.isFile || target.list()?.isEmpty() != true
        ) return@withContext null
        val qTarget = quoteShellArg(target.absolutePath)
        val qRequest = quoteShellArg(request.absolutePath)
        val qCli = quoteShellArg(cli.absolutePath)
        val qCancel = quoteShellArg(cancelFlag.absolutePath)
        // 不对源仓库或请求所在的父目录递归授权。异常和取消时只移除本次解包目录。
        val script = """
            umask 077
            [ -d $qTarget ] && [ ! -L $qTarget ] && [ "${'$'}(stat -c %u $qTarget)" = $callerUid ] || exit 2
            [ -z "${'$'}(ls -A $qTarget)" ] && [ ! -e $qCancel ] || exit 2
            $qCli --restore-cdc $qRequest || exit 3
            [ ! -e $qCancel ] && [ ! -L $qTarget ] || exit 4
            unsafe=${'$'}(find $qTarget ! -type d ! -type f -print) || exit 5
            [ -z "${'$'}unsafe" ] || exit 5
            chown -R $callerUid:$callerUid $qTarget && chmod -R u+rwX,go-rwx $qTarget || exit 6
            restorecon -RF $qTarget || exit 7
        """.trimIndent()
        var manifest: String? = null
        var success = false
        try {
            val result = execSu(
                command = script,
                timeoutMs = 2_700_000L,
                cancelCheck = { cancelFlag.exists() },
                onStdoutLine = { line ->
                    when {
                        line.startsWith("@@PROGRESS:") -> runCatching {
                            val event = JSONObject(line.removePrefix("@@PROGRESS:"))
                            callback.onProgress(
                                event.optInt("chunkIndex"), event.optInt("totalChunks", 64),
                                event.optLong("bytesProcessed"), event.optLong("totalBytes"),
                                event.optLong("speedBytesPerSec")
                            )
                        }
                        line.startsWith("@@RESULT:") -> {
                            manifest = runCatching {
                                val payload = JSONObject(line.removePrefix("@@RESULT:"))
                                if (payload.getBoolean("ok")) payload.getString("manifestJson") else null
                            }.getOrNull()
                        }
                    }
                }
            )
            success = result.isSuccess && !cancelFlag.exists() && !manifest.isNullOrBlank() &&
                target.isDirectory && target.canRead() && target.canWrite()
            manifest.takeIf { success }
        } finally {
            if (!success) withContext(kotlinx.coroutines.NonCancellable) {
                if (!target.deleteRecursively() && target.exists()) {
                    execSu("rm -rf -- $qTarget", timeoutMs = 120_000L)
                }
            }
        }
    }

    /**
     * 通过 Root 删除外置存储卷中的归档文件。
     *
     * @param path 待删除的外置存储绝对路径。
     * @return Root 命令成功完成时返回 `true`。
     */
    open suspend fun deleteRootPath(path: String): Boolean {
        if (!RootStoragePathResolver.isRootManagedPath(path)) return false
        val qPath = quoteShellArg(path)
        return execSu("rm -f -- $qPath", timeoutMs = 30_000L).isSuccess
    }

    /**
     * 支持取消中断与逐行标准输出回调的特权命令执行入口。
     *
     * @param command 需要在 root shell 中执行的命令脚本。
     * @param timeoutMs 最大等待时间（毫秒）。
     * @param cancelCheck 可选取消检测回调，返回 `true` 时在 150ms 内强制销毁子进程。
     * @param onStdoutLine 可选标准输出逐行回调（在 `Dispatchers.IO` 线程触发）。
     * @return 执行结果，包括退出码、UTF-8 输出与超时状态。
     */
    open suspend fun execSu(
        command: String,
        timeoutMs: Long = 30_000L,
        cancelCheck: (() -> Boolean)? = null,
        onStdoutLine: ((String) -> Unit)? = null
    ): ShellCommandResult = execSuInternal(command, timeoutMs, cancelCheck, onStdoutLine, null)

    /**
     * 在 IO 协程中启动 su，旧版 su 不支持全局挂载时重传相同输入。取消会中止进程并向上传播。
     *
     * @param command 交给 su 执行的特权命令。
     * @param timeoutMs 单次启动的等待上限，单位为毫秒。
     * @param cancelCheck 可选的调用方取消检查。
     * @param onStdoutLine 可选的 UTF-8 标准输出逐行回调。
     * @param stdin 可选的小块输入，写完关闭管道，null 沿用原有行为。
     * @return 最终执行结果，启动失败或超时均以失败状态返回。
     */
    private suspend fun execSuInternal(
        command: String,
        timeoutMs: Long,
        cancelCheck: (() -> Boolean)?,
        onStdoutLine: ((String) -> Unit)?,
        stdin: ByteArray?
    ): ShellCommandResult = withContext(Dispatchers.IO) {
        val primary = runProcess(
            args = listOf("su", "--mount-master", "-c", command),
            timeoutMs = timeoutMs,
            cancelCheck = cancelCheck,
            onStdoutLine = onStdoutLine,
            stdin = stdin
        )
        if (primary.isSuccess || primary.timedOut || cancelCheck?.invoke() == true || !isUnsupportedMountMasterError(primary.stderr)) {
            return@withContext primary
        }
        runProcess(
            args = listOf("su", "-c", command),
            timeoutMs = timeoutMs,
            cancelCheck = cancelCheck,
            onStdoutLine = onStdoutLine,
            stdin = stdin
        )
    }

    /**
     * 启动外部进程并并发排空 UTF-8 标准输出与标准错误流，彻底避免 64KB 管道缓冲区写满引发的永久死锁。
     *
     * 取消或超时后除强杀进程外，必须主动关闭 stdin/stdout/stderr 管道，防止被孙进程继承的管道阻塞
     * `readLine()`/`readText()` 导致 `coroutineScope` 永久挂起；[CancellationException] 一律向上重抛。
     *
     * @param args 进程命令行参数列表。
     * @param timeoutMs 最大等待时间（毫秒）。
     * @param cancelCheck 可选取消检测回调。
     * @param rayonThreads 普通身份校验子进程的哈希线程额度，其余命令不设置。
     * @param onStdoutLine 可选标准输出逐行回调。
     * @param stdin 可选的单次 UTF-8 输入，限制在一个管道页内，避免等待子进程消费而阻塞超时轮询。
     * @return 进程执行结果。
     */
    private suspend fun runProcess(
        args: List<String>,
        timeoutMs: Long,
        cancelCheck: (() -> Boolean)? = null,
        onStdoutLine: ((String) -> Unit)? = null,
        stdin: ByteArray? = null,
        rayonThreads: Int? = null
    ): ShellCommandResult = coroutineScope {
        var process: Process? = null
        var stdoutDeferred: kotlinx.coroutines.Deferred<String>? = null
        var stderrDeferred: kotlinx.coroutines.Deferred<String>? = null
        var completedNormally = false
        try {
            val builder = ProcessBuilder(args)
            if (rayonThreads != null) builder.environment()["RAYON_NUM_THREADS"] = rayonThreads.toString()
            process = builder.start()
            val activeProcess = process

            // 必须先启动并行协程排空 stdout 与 stderr，绝不能在 waitFor 之后再读流，否则输出超 64KB 会永久死锁。
            stdoutDeferred = async(Dispatchers.IO) {
                try {
                    val sb = StringBuilder()
                    activeProcess.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        var line: String? = reader.readLine()
                        while (line != null) {
                            onStdoutLine?.invoke(line)
                            if (sb.isNotEmpty()) sb.append('\n')
                            sb.append(line)
                            line = reader.readLine()
                        }
                    }
                    sb.toString()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    ""
                }
            }
            stderrDeferred = async(Dispatchers.IO) {
                try {
                    activeProcess.errorStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    ""
                }
            }

            if (stdin != null) {
                // 旧版 su 可能在读取前就因参数不支持退出，保留 stderr 供上层识别并重试。
                try {
                    activeProcess.outputStream.use { it.write(stdin) }
                } catch (_: java.io.IOException) {
                    // 输入截断时探针缺少结束符，不能回传成功标志。
                }
            }
            val safeTimeoutMs = timeoutMs.coerceIn(100L, TimeUnit.DAYS.toMillis(1))
            val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(safeTimeoutMs)
            var finished = false
            var cancelledByCaller = false
            while (!finished) {
                if (!coroutineContext.isActive) {
                    throw CancellationException("Root 命令协程已取消")
                }
                if (cancelCheck?.invoke() == true) {
                    cancelledByCaller = true
                    break
                }
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                if (remainingMs <= 0L) {
                    break
                }
                val sliceMs = minOf(remainingMs, 150L)
                finished = activeProcess.waitFor(sliceMs, TimeUnit.MILLISECONDS)
            }

            if (cancelledByCaller) {
                forceStopAndCloseStreams(activeProcess)
                stdoutDeferred.cancel()
                stderrDeferred.cancel()
                return@coroutineScope ShellCommandResult(
                    exitCode = -3,
                    stdout = "",
                    stderr = "Root 命令已取消",
                    timedOut = false
                )
            }

            if (!finished) {
                forceStopAndCloseStreams(activeProcess)
                stdoutDeferred.cancel()
                stderrDeferred.cancel()
                return@coroutineScope ShellCommandResult(
                    exitCode = -2,
                    stdout = "",
                    stderr = "Root 命令执行超时 (${timeoutMs}ms)",
                    timedOut = true
                )
            }

            val stdout = stdoutDeferred.await().trim()
            val stderr = stderrDeferred.await().trim()
            completedNormally = true
            ShellCommandResult(
                exitCode = activeProcess.exitValue(),
                stdout = stdout,
                stderr = stderr,
                timedOut = false
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ShellCommandResult(
                exitCode = -1,
                stdout = "",
                stderr = error.message ?: error.javaClass.simpleName,
                timedOut = false
            )
        } finally {
            if (!completedNormally) {
                // 关闭可能被孙进程继承的管道，确保排空协程立刻解除阻塞并退出 coroutineScope。
                forceStopAndCloseStreams(process)
                stdoutDeferred?.cancel()
                stderrDeferred?.cancel()
            }
        }
    }

    /**
     * 强制终止子进程并立即关闭其标准输入、输出与错误管道。
     *
     * @param process 待清理的外部进程；为空时忽略。
     */
    private fun forceStopAndCloseStreams(process: Process?) {
        if (process == null) return
        runCatching { process.destroyForcibly() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
    }

    /**
     * 判断错误输出是否表明当前设备的 `su` 实现不支持 `--mount-master` 选项。
     *
     * @param stderr 标准错误输出。
     * @return 当检测到无效/未知选项提示时返回 `true`。
     */
    private fun isUnsupportedMountMasterError(stderr: String): Boolean {
        val lower = stderr.lowercase()
        return lower.contains("invalid option") ||
            lower.contains("unknown option") ||
            lower.contains("unrecognized option") ||
            lower.contains("unexpected argument") ||
            (lower.contains("mount-master") && lower.contains("usage"))
    }

    companion object {
        private const val ROOT_RESTORE_MIN_TIMEOUT_MS = 120_000L
        private const val ROOT_RESTORE_MAX_TIMEOUT_MS = 45 * 60 * 1_000L
        private const val ROOT_RESTORE_BYTES_PER_SECOND = 4L * 1024L * 1024L

        /**
         * 按待恢复目录大小估算 Root 复制、递归改属主和 SELinux 上下文修复所需的最长时间。
         *
         * @param directories 待写入设备数据目录的本地解包目录列表。
         * @return 估算超时时间，至少两分钟，最多 45 分钟。
         */
        private fun estimateRestoreTimeoutMs(vararg directories: File?): Long =
            estimateRestoreTimeoutMs(directories.filterNotNull())

        /**
         * 非负长整型饱和加法，防止超大目录或异常 `du` 输出导致 `Long` 溢出回绕为负数。
         *
         * @param a 非负左操作数。
         * @param b 非负右操作数。
         * @return 饱和后的和（上限为 [Long.MAX_VALUE]）。
         */
        internal fun saturatingAdd(a: Long, b: Long): Long {
            val safeA = a.coerceAtLeast(0L)
            val safeB = b.coerceAtLeast(0L)
            return if (safeA > Long.MAX_VALUE - safeB) Long.MAX_VALUE else safeA + safeB
        }

        /**
         * 非负长整型饱和乘法，防止异常 `du` 行 `kib * 1024L` 溢出回绕。
         *
         * @param a 非负左操作数。
         * @param b 非负右操作数。
         * @return 饱和后的积（上限为 [Long.MAX_VALUE]）。
         */
        internal fun saturatingMultiply(a: Long, b: Long): Long {
            val safeA = a.coerceAtLeast(0L)
            val safeB = b.coerceAtLeast(0L)
            if (safeA == 0L || safeB == 0L) return 0L
            return if (safeA > Long.MAX_VALUE / safeB) Long.MAX_VALUE else safeA * safeB
        }

        /**
         * 按待恢复目录大小估算 Root 复制、递归改属主和 SELinux 上下文修复所需的最长时间。
         *
         * @param directories 待写入设备数据目录的本地解包目录列表。
         * @return 估算超时时间，至少两分钟，最多 45 分钟。
         */
        internal fun estimateRestoreTimeoutMs(directories: List<File>): Long {
            val totalBytes = directories.fold(0L) { acc, dir ->
                saturatingAdd(acc, directorySizeBytes(dir))
            }
            val transferMs = if (totalBytes == 0L) {
                0L
            } else {
                val wholeSecondsMs = (totalBytes / ROOT_RESTORE_BYTES_PER_SECOND) * 1_000L
                val remainderMs = (totalBytes % ROOT_RESTORE_BYTES_PER_SECOND) * 1_000L /
                    ROOT_RESTORE_BYTES_PER_SECOND
                saturatingAdd(wholeSecondsMs, remainderMs).coerceAtLeast(1_000L)
            }
            val availableTransferMs = ROOT_RESTORE_MAX_TIMEOUT_MS - ROOT_RESTORE_MIN_TIMEOUT_MS
            return ROOT_RESTORE_MIN_TIMEOUT_MS + transferMs.coerceAtMost(availableTransferMs)
        }

        /**
         * 递归统计目录中普通文件大小，用于避免大归档恢复采用固定短超时。
         *
         * @param directory 待统计的文件或目录。
         * @return 可读普通文件的字节数，符号链接和不可读项按零计入。
         */
        private fun directorySizeBytes(directory: File): Long {
            if (!directory.exists() || Files.isSymbolicLink(directory.toPath())) return 0L
            if (directory.isFile) return directory.length().coerceAtLeast(0L)
            return directory.walkTopDown()
                .onEnter { !Files.isSymbolicLink(it.toPath()) }
                .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
                .fold(0L) { acc, file -> saturatingAdd(acc, file.length().coerceAtLeast(0L)) }
        }

        private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
        private val PERMISSION_REGEX = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")
        /** 全设备日志访问权限由系统单独确认，不应随应用归档跨设备重新授予。 */
        private const val DEVICE_LOGS_PERMISSION = "android.permission.READ_LOGS"
        private val USER_INFO_REGEX = Regex("""UserInfo\{(\d+):([^:]*):([0-9a-fA-F]+)\}""")
        private val SETTING_TAG_REGEX = Regex("""<setting\b[^>]*>""")
        private val ATTR_PACKAGE_REGEX = Regex("""\bpackage="([^"]+)"""")
        private val ATTR_VALUE_REGEX = Regex("""\bvalue="([^"]+)"""")
        private val DU_USER_DATA_REGEX = Regex("""^/data/user(?:_de)?/(\d+)/([^/\s]+)$""")
        private val DU_EXTERNAL_MEDIA_REGEX = Regex("""^/data/media/(\d+)/Android/(?:data|obb|media)/([^/\s]+)$""")

        /**
         * 过滤可跨恢复流程重新授予的普通运行时权限，阻止旧归档携带的设备日志访问权限进入 `pm grant`。
         *
         * @param permissions 归档或系统包信息中记录的权限名称列表。
         * @return 去重后的合法权限列表，排除设备日志访问等不应由普通运行时权限恢复流程授予的权限。
         */
        fun filterRestorableRuntimePermissions(permissions: List<String>): List<String> {
            return permissions.asSequence()
                .filter { PERMISSION_REGEX.matches(it) }
                .filterNot { it == DEVICE_LOGS_PERMISSION }
                .distinct()
                .toList()
        }

        /**
         * 构造单次 `du -sk` 批量统计多个用户空间下全部应用数据目录（CE + DE + 外部 data/obb/media）的 Shell 脚本。
         *
         * @param userIds 目标用户 ID 列表。
         * @return 安全的批量 `du -sk` 命令脚本。
         */
        fun buildBatchedDuScript(userIds: List<Int>): String {
            return userIds.filter { it >= 0 }.distinct().joinToString(" ; ") { uid ->
                "du -sk /data/user/$uid/* /data/user_de/$uid/* " +
                    "/data/media/$uid/Android/data/* " +
                    "/data/media/$uid/Android/obb/* " +
                    "/data/media/$uid/Android/media/* 2>/dev/null || true"
            }
        }

        /**
         * 构造单次 `su` 命令脚本：可选授予本应用 `GET_USAGE_STATS` 并读取 `/data/system/diskstats_cache.json`。
         *
         * @param selfPackageName 经过合法性校验的当前应用包名。
         * @param grantUsageStats 是否同时授予 `GET_USAGE_STATS`。
         * @return 安全的 POSIX Shell 命令脚本。
         */
        fun buildDiskStatsAndUsageStatsScript(
            selfPackageName: String,
            grantUsageStats: Boolean
        ): String {
            val parts = ArrayList<String>(2)
            if (grantUsageStats && isValidPackageName(selfPackageName)) {
                val qPkg = quoteShellArg(selfPackageName)
                parts.add("appops set $qPkg GET_USAGE_STATS allow >/dev/null 2>&1 || true")
            }
            parts.add("cat /data/system/diskstats_cache.json 2>/dev/null || true")
            return parts.joinToString(" ; ")
        }

        /**
         * 构造仅针对指定 `(userId, packageNames)` 集合的定点 `du -sk` 脚本（用于分身空间补充统计）。
         *
         * @param packagesByUser 按 `userId` 分组的包名列表。
         * @return 安全的定点 `du -sk` 脚本；无合法目标时返回空串。
         */
        fun buildScopedDuScript(packagesByUser: Map<Int, List<String>>): String {
            val targets = ArrayList<String>()
            for ((uid, pkgs) in packagesByUser) {
                if (uid < 0) continue
                for (pkg in pkgs.distinct()) {
                    if (!isValidPackageName(pkg)) continue
                    targets.add(quoteShellArg("/data/user/$uid/$pkg"))
                    targets.add(quoteShellArg("/data/user_de/$uid/$pkg"))
                    targets.add(quoteShellArg("/data/media/$uid/Android/data/$pkg"))
                    targets.add(quoteShellArg("/data/media/$uid/Android/obb/$pkg"))
                    targets.add(quoteShellArg("/data/media/$uid/Android/media/$pkg"))
                }
            }
            if (targets.isEmpty()) return ""
            return "du -sk ${targets.joinToString(" ")} 2>/dev/null || true"
        }

        /**
         * 解析 `du -sk` 的批量输出为 `"$userId:$packageName" -> 总字节数` 映射表。
         *
         * 严格使用 64 位 [Long] 进行 `KiB * 1024L` 换算与累加，确保 30GB/100GB 以上超大应用不会发生整型溢出。
         *
         * @param stdout `du -sk` 命令的标准输出文本。
         * @return 按 `appKey` 聚合后的字节大小映射。
         */
        fun parseBatchedDuOutput(stdout: String): Map<String, Long> {
            val totals = HashMap<String, Long>()
            stdout.lineSequence().forEach { rawLine ->
                val line = rawLine.trim()
                if (line.isEmpty()) return@forEach
                val splitIdx = line.indexOfFirst { it == '\t' || it == ' ' }
                if (splitIdx <= 0) return@forEach
                val kib = line.substring(0, splitIdx).trim().toLongOrNull() ?: return@forEach
                if (kib < 0L) return@forEach
                val path = line.substring(splitIdx).trim().trimEnd('/')

                val match = DU_USER_DATA_REGEX.matchEntire(path)
                    ?: DU_EXTERNAL_MEDIA_REGEX.matchEntire(path)
                    ?: return@forEach
                val uid = match.groupValues[1].toIntOrNull() ?: return@forEach
                val pkg = match.groupValues[2]
                if (!isValidPackageName(pkg)) return@forEach

                val key = "$uid:$pkg"
                val bytes = saturatingMultiply(kib, 1024L)
                totals[key] = saturatingAdd(totals[key] ?: 0L, bytes)
            }
            return totals
        }

        /**
         * 校验包名是否符合 Android 合法包名格式，防止命令注入风险。
         *
         * @param packageName 待校验的包名字符串。
         * @return 合法返回 `true`，否则返回 `false`。
         */
        fun isValidPackageName(packageName: String): Boolean {
            return PACKAGE_NAME_REGEX.matches(packageName)
        }

        /**
         * 使用 POSIX 单引号安全转义 Shell 参数，杜绝空格、元字符或路径注入问题。
         *
         * @param raw 原始路径或参数文本。
         * @return 安全包裹后的单引号参数。
         */
        fun quoteShellArg(raw: String): String {
            return "'" + raw.replace("'", "'\"'\"'") + "'"
        }

        /**
         * 解析 `pm list users` 输出为 `(userId, 中文空间标签)` 列表。
         *
         * 识别常见厂商分身方案：User 0 为 `"主空间"`，MIUI/HyperOS 999 / XSpace / Dual / Clone 为 `"分身 #<id>"`，
         * Work Profile（名称含 Work / 工作 或 flags 含 `0x20` 管理配置位）为 `"工作空间 #<id>"`。
         *
         * @param stdout `pm list users` 的标准输出文本。
         * @return 去重并按 `userId` 升序排列的用户空间列表，至少包含 `(0, "主空间")`。
         */
        fun parsePmListUsers(stdout: String): List<Pair<Int, String>> {
            val users = LinkedHashMap<Int, String>()
            users[0] = "主空间"
            USER_INFO_REGEX.findAll(stdout).forEach { match ->
                val uid = match.groupValues[1].toIntOrNull() ?: return@forEach
                val rawName = match.groupValues[2].trim()
                val flagsHex = match.groupValues[3]
                val flags = flagsHex.toLongOrNull(16) ?: 0L
                val label = formatUserLabel(uid, rawName, flags)
                users[uid] = label
            }
            return users.entries
                .sortedBy { it.key }
                .map { it.key to it.value }
        }

        /**
         * 将 Android 用户 ID、原始名称及标志位格式化为简洁的中文空间标签。
         *
         * @param userId Android 用户 ID。
         * @param rawName `UserInfo` 中的名称字段。
         * @param flags `UserInfo` 中的十六进制标志位。
         * @return 面向用户的中文空间名称。
         */
        fun formatUserLabel(userId: Int, rawName: String, flags: Long): String {
            if (userId == 0) return "主空间"
            val lower = rawName.lowercase()
            val isManagedProfile = (flags and 0x20L) != 0L ||
                lower.contains("work") ||
                rawName.contains("工作")
            val isExplicitClone = userId == 999 ||
                lower.contains("xspace") ||
                lower.contains("dual") ||
                lower.contains("clone") ||
                lower.contains("parallel") ||
                rawName.contains("分身") ||
                rawName.contains("双开")
            return when {
                isExplicitClone -> "分身 #$userId"
                isManagedProfile -> "工作空间 #$userId"
                else -> "分身 #$userId"
            }
        }

        /**
         * 解析 `pm list packages --user <uid>` 的输出为合法包名集合。
         *
         * @param stdout 命令标准输出。
         * @return 合法应用包名集合。
         */
        fun parsePmListPackages(stdout: String): Set<String> {
            val result = LinkedHashSet<String>()
            stdout.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("package:")) {
                    val pkg = trimmed.removePrefix("package:").trim()
                    if (isValidPackageName(pkg)) {
                        result.add(pkg)
                    }
                }
            }
            return result
        }

        /**
         * 从 `dumpsys package <pkg>` 输出中提取指定用户空间已授予且可安全恢复的运行时权限列表。
         * 全设备日志权限由系统单独确认，因此不会写入新归档的权限快照。
         *
         * @param dumpsysOutput `dumpsys package` 输出全文。
         * @param userId 目标用户 ID。
         * @return 去重后的可恢复运行时权限列表，排除设备日志访问特权。
         */
        fun parseGrantedRuntimePermissions(dumpsysOutput: String, userId: Int): List<String> {
            val granted = LinkedHashSet<String>()
            var inTargetUserBlock = false
            var inRuntimePermsBlock = false
            val userHeader = "User $userId:"

            for (rawLine in dumpsysOutput.lineSequence()) {
                val trimmed = rawLine.trim()
                if (trimmed.startsWith("User ") && trimmed.contains(":")) {
                    inTargetUserBlock = trimmed.startsWith(userHeader)
                    inRuntimePermsBlock = false
                    continue
                }
                if (!inTargetUserBlock) continue

                if (trimmed == "runtime permissions:") {
                    inRuntimePermsBlock = true
                    continue
                }
                if (inRuntimePermsBlock) {
                    if (trimmed.isEmpty() || (!trimmed.contains("granted=") && trimmed.endsWith(":"))) {
                        inRuntimePermsBlock = false
                        continue
                    }
                    val colonIdx = trimmed.indexOf(':')
                    if (colonIdx > 0 && trimmed.contains("granted=true")) {
                        val perm = trimmed.substring(0, colonIdx).trim()
                        if (PERMISSION_REGEX.matches(perm) && perm != DEVICE_LOGS_PERMISSION) {
                            granted.add(perm)
                        }
                    }
                }
            }
            return granted.toList()
        }

        /**
         * 从明文 XML 格式的 `settings_ssaid.xml` 中提取目标包名的 SSAID。
         *
         * 若内容不以 `<?xml` 开头（例如 Android 12+ 的 ABX 二进制格式），直接返回 `null`。
         *
         * @param xmlContent 文件文本内容。
         * @param packageName 目标应用包名。
         * @return 匹配到的 SSAID 值或 `null`。
         */
        fun parsePlaintextSsaid(xmlContent: String, packageName: String): String? {
            val trimmed = xmlContent.trimStart()
            if (!trimmed.startsWith("<?xml")) return null
            for (tagMatch in SETTING_TAG_REGEX.findAll(trimmed)) {
                val tag = tagMatch.value
                val pkg = ATTR_PACKAGE_REGEX.find(tag)?.groupValues?.getOrNull(1) ?: continue
                if (pkg == packageName) {
                    return ATTR_VALUE_REGEX.find(tag)?.groupValues?.getOrNull(1)
                        ?.takeIf { it.isNotBlank() }
                }
            }
            return null
        }

        /**
         * 构造 Root 直读前置探测脚本，保留应用当前停止状态。已有目录无法枚举时终止并通知上层放弃本次归档。
         *
         * @param userId 目标用户 ID。
         * @param packageName 目标应用包名。
         * @param metaDirPath 存放 `dumpsys_package.txt` 与 `ssaid.xml` 的轻量目录。
         * @param callerUid 调用方应用 UID。
         * @return 安全的单条 Shell 探测脚本。
         */
        fun buildDirectRootProbeScript(
            userId: Int,
            packageName: String,
            metaDirPath: String,
            callerUid: Int
        ): String {
            val qPkg = quoteShellArg(packageName)
            val qMetaDir = quoteShellArg(metaDirPath)
            val qCeSrc = quoteShellArg("/data/user/$userId/$packageName")
            val qDeSrc = quoteShellArg("/data/user_de/$userId/$packageName")
            val qExtDataSrc = quoteShellArg("/data/media/$userId/Android/data/$packageName")
            val qExtObbSrc = quoteShellArg("/data/media/$userId/Android/obb/$packageName")
            val qExtMediaSrc = quoteShellArg("/data/media/$userId/Android/media/$packageName")
            val qDumpsysOut = quoteShellArg("$metaDirPath/dumpsys_package.txt")
            val qSsaidSrc = quoteShellArg("/data/system/users/$userId/settings_ssaid.xml")
            val qSsaidOut = quoteShellArg("$metaDirPath/ssaid.xml")

            return buildString {
                append("mkdir -p $qMetaDir || exit 6; ")
                // 目录不存在可能只是应用尚未初始化；已存在但不可读时，保护增量基线，避免误报删除。
                for ((source, marker) in listOf(
                    qCeSrc to "ce", qDeSrc to "de", qExtDataSrc to "ext_data",
                    qExtObbSrc to "ext_obb", qExtMediaSrc to "ext_media"
                )) {
                    append("if [ -d $source ]; then contents=\$(ls -A $source 2>/dev/null) || exit 7; ")
                    append("if [ -n \"\$contents\" ]; then echo '@@HAS:$marker'; fi; fi; ")
                }
                append("dumpsys package $qPkg > $qDumpsysOut 2>/dev/null || true ; ")
                append("if [ -f $qSsaidSrc ]; then head -c 4 $qSsaidSrc | grep -q '<?xm' && cp $qSsaidSrc $qSsaidOut; fi ; ")
                append("chown -R $callerUid:$callerUid $qMetaDir 2>/dev/null || true ; chmod -R u+rwX $qMetaDir 2>/dev/null || true")
            }
        }

        /**
         * 将批处理暂存脚本输出的 `@@STAGE:*` 标记行映射为可读的中文子阶段进度提示。
         *
         * @param line 脚本标准输出单行文本。
         * @return 命中阶段标记时返回中文提示，否则返回 `null`。
         */
        fun mapStageMarkerToLabel(line: String): String? = when (line.trim()) {
            "@@STAGE:force_stop" -> "正在停止应用并准备采集"
            "@@STAGE:data_ce" -> "正在暂存应用私有数据 (CE)"
            "@@STAGE:data_de" -> "正在暂存设备加密数据 (DE)"
            "@@STAGE:external" -> "正在暂存外部存储数据"
            "@@STAGE:meta" -> "正在采集权限与登录态元信息"
            "@@STAGE:perm" -> "正在修复暂存文件权限"
            else -> null
        }

        /**
         * 构造单次 `su -c` 批处理暂存脚本：在一个特权进程内顺序完成应用强停、CE/DE 私有目录拷贝、
         * 外部 `{data,obb,media}` 目录拷贝、`dumpsys package` 导出、ABX 安全的明文 SSAID 导出以及一次性权限移交。
         *
         * 耗时优化要点：
         * - 仅在目标目录存在且非空时才启动 `tar` 管道，避免为空 `obb`/`media` 无谓 fork 进程。
         * - 同时传入 `--exclude='./cache'` 与 `--exclude='cache'`（兼容 GNU tar 与 Android toybox tar）。
         * - 当 `tar` 管道因特殊文件（如 socket）失败需要兜底时，按一级子项跳过 `cache`/`code_cache`/`lib` 再 `cp -r`，
         *   彻底杜绝回退分支将数 GB 缓存全量拷入后再 `rm -rf` 的严重 I/O 浪费。
         * - 每个子阶段打印轻量 `@@STAGE:*` 标记，供 Kotlin 层实时推进界面提示。
         *
         * @param userId 目标用户 ID。
         * @param packageName 目标应用包名。
         * @param stagingRootDirPath 暂存根目录绝对路径。
         * @param callerUid 调用方进程 UID。
         * @return 合并后的单条安全 Shell 脚本。
         */
        fun buildBatchedBackupStageScript(
            userId: Int,
            packageName: String,
            stagingRootDirPath: String,
            callerUid: Int
        ): String {
            val qPkg = quoteShellArg(packageName)
            val qRoot = quoteShellArg(stagingRootDirPath)
            val qCeSrc = quoteShellArg("/data/user/$userId/$packageName")
            val qCeDst = quoteShellArg("$stagingRootDirPath/data_ce")
            val qDeSrc = quoteShellArg("/data/user_de/$userId/$packageName")
            val qDeDst = quoteShellArg("$stagingRootDirPath/data_de")
            val qExtDataSrc = quoteShellArg("/data/media/$userId/Android/data/$packageName")
            val qExtDataDst = quoteShellArg("$stagingRootDirPath/external_data")
            val qExtObbSrc = quoteShellArg("/data/media/$userId/Android/obb/$packageName")
            val qExtObbDst = quoteShellArg("$stagingRootDirPath/external_obb")
            val qExtMediaSrc = quoteShellArg("/data/media/$userId/Android/media/$packageName")
            val qExtMediaDst = quoteShellArg("$stagingRootDirPath/external_media")
            val qMetaDir = quoteShellArg("$stagingRootDirPath/meta")
            val qDumpsysOut = quoteShellArg("$stagingRootDirPath/meta/dumpsys_package.txt")
            val qSsaidSrc = quoteShellArg("/data/system/users/$userId/settings_ssaid.xml")
            val qSsaidOut = quoteShellArg("$stagingRootDirPath/meta/ssaid.xml")

            return buildString {
                append("mkdir -p $qRoot $qMetaDir ; ")
                append("echo '@@STAGE:force_stop' ; ")
                append("am force-stop --user $userId $qPkg 2>/dev/null || true ; ")
                // 使用 tar 管道拷贝避免 cp -a 携带源应用 SELinux MCS 标签且规避 Unix Socket/FIFO 报错；保留 no_backup。
                // 若 tar 失败回退 cp -r 时，按一级子项过滤 cache/code_cache/lib，避免盲拷数 GB 缓存后再删除。
                append("echo '@@STAGE:data_ce' ; ")
                append(
                    "if [ -d $qCeSrc ] && [ -n \"\$(ls -A $qCeSrc 2>/dev/null)\" ]; then mkdir -p $qCeDst && " +
                        "(tar -C $qCeSrc --exclude='./cache' --exclude='cache' --exclude='./code_cache' --exclude='code_cache' --exclude='./lib' --exclude='lib' -cf - . 2>/dev/null " +
                        "| tar -C $qCeDst -xf - 2>/dev/null || " +
                        "(for f in $qCeSrc/* $qCeSrc/.[!.]* $qCeSrc/..?*; do [ -e \"\$f\" ] || continue; b=\$(basename \"\$f\"); " +
                        "case \"\$b\" in cache|code_cache|lib) continue ;; esac; cp -r \"\$f\" $qCeDst/ 2>/dev/null || true; done)) && " +
                        "rm -rf $qCeDst/cache $qCeDst/code_cache $qCeDst/lib; fi ; "
                )
                append("echo '@@STAGE:data_de' ; ")
                append(
                    "if [ -d $qDeSrc ] && [ -n \"\$(ls -A $qDeSrc 2>/dev/null)\" ]; then mkdir -p $qDeDst && " +
                        "(tar -C $qDeSrc --exclude='./cache' --exclude='cache' --exclude='./code_cache' --exclude='code_cache' -cf - . 2>/dev/null " +
                        "| tar -C $qDeDst -xf - 2>/dev/null || " +
                        "(for f in $qDeSrc/* $qDeSrc/.[!.]* $qDeSrc/..?*; do [ -e \"\$f\" ] || continue; b=\$(basename \"\$f\"); " +
                        "case \"\$b\" in cache|code_cache) continue ;; esac; cp -r \"\$f\" $qDeDst/ 2>/dev/null || true; done)) && " +
                        "rm -rf $qDeDst/cache $qDeDst/code_cache; fi ; "
                )
                append("echo '@@STAGE:external' ; ")
                append(
                    "if [ -d $qExtDataSrc ] && [ -n \"\$(ls -A $qExtDataSrc 2>/dev/null)\" ]; then mkdir -p $qExtDataDst && " +
                        "(tar -C $qExtDataSrc --exclude='./cache' --exclude='cache' --exclude='./Cache' --exclude='Cache' -cf - . 2>/dev/null " +
                        "| tar -C $qExtDataDst -xf - 2>/dev/null || " +
                        "(for f in $qExtDataSrc/* $qExtDataSrc/.[!.]* $qExtDataSrc/..?*; do [ -e \"\$f\" ] || continue; b=\$(basename \"\$f\"); " +
                        "case \"\$b\" in cache|Cache) continue ;; esac; cp -r \"\$f\" $qExtDataDst/ 2>/dev/null || true; done)) && " +
                        "rm -rf $qExtDataDst/cache $qExtDataDst/Cache; fi ; "
                )
                append(
                    "if [ -d $qExtObbSrc ] && [ -n \"\$(ls -A $qExtObbSrc 2>/dev/null)\" ]; then mkdir -p $qExtObbDst && " +
                        "(tar -C $qExtObbSrc -cf - . 2>/dev/null " +
                        "| tar -C $qExtObbDst -xf - 2>/dev/null || cp -r $qExtObbSrc/. $qExtObbDst/ 2>/dev/null || true); fi ; "
                )
                append(
                    "if [ -d $qExtMediaSrc ] && [ -n \"\$(ls -A $qExtMediaSrc 2>/dev/null)\" ]; then mkdir -p $qExtMediaDst && " +
                        "(tar -C $qExtMediaSrc -cf - . 2>/dev/null " +
                        "| tar -C $qExtMediaDst -xf - 2>/dev/null || cp -r $qExtMediaSrc/. $qExtMediaDst/ 2>/dev/null || true); fi ; "
                )
                append("echo '@@STAGE:meta' ; ")
                append("dumpsys package $qPkg > $qDumpsysOut 2>/dev/null || true ; ")
                append("if [ -f $qSsaidSrc ]; then head -c 4 $qSsaidSrc | grep -q '<?xm' && cp $qSsaidSrc $qSsaidOut; fi ; ")
                // 同时修复 DAC 属主与 SELinux MCS 上下文：优先使用父目录完整 MCS 标签 chcon，失败时回落 restorecon。
                append("echo '@@STAGE:perm' ; ")
                append("PARENT_DIR=\$(dirname $qRoot) && chown $callerUid:$callerUid \"\$PARENT_DIR\" 2>/dev/null || true ; ")
                append(
                    "chown -R $callerUid:$callerUid $qRoot && chmod -R u+rwX $qRoot && " +
                        "(CTX=\$(ls -dZ \"\$PARENT_DIR\" 2>/dev/null | awk '{print \$1}') && [ -n \"\$CTX\" ] && " +
                        "chcon -R \"\$CTX\" $qRoot 2>/dev/null || restorecon -RF $qRoot 2>/dev/null || true)"
                )
            }
        }

        /**
         * 构造暂存 CE 私有目录 `/data/user/<uid>/<pkg>` 的 Shell 脚本（排除 `cache`、`code_cache`、`lib`，保留 `no_backup`）。
         *
         * @param srcPath 源 CE 路径。
         * @param destPath 暂存目标目录路径。
         * @param callerUid 调用方应用 UID。
         * @return 完整的安全 Shell 脚本。
         */
        fun buildStagePrivateDataCeScript(srcPath: String, destPath: String, callerUid: Int): String {
            val qSrc = quoteShellArg(srcPath)
            val qDest = quoteShellArg(destPath)
            return buildString {
                append("if [ -d $qSrc ]; then ")
                append("mkdir -p $qDest && ")
                append("(tar -C $qSrc --exclude='./cache' --exclude='./code_cache' --exclude='./lib' -cf - . 2>/dev/null | tar -C $qDest -xf - 2>/dev/null || cp -r $qSrc/. $qDest/ 2>/dev/null || true) && ")
                append("rm -rf $qDest/cache $qDest/code_cache $qDest/lib && ")
                append("chown -R $callerUid:$callerUid $qDest && ")
                append("chmod -R u+rwX $qDest && ")
                append("(CTX=\$(ls -dZ \$(dirname $qDest) 2>/dev/null | awk '{print \$1}') && [ -n \"\$CTX\" ] && chcon -R \"\$CTX\" $qDest 2>/dev/null || restorecon -RF $qDest 2>/dev/null || true); ")
                append("else exit 1; fi")
            }
        }

        /**
         * 构造暂存 DE 私有目录 `/data/user_de/<uid>/<pkg>` 的 Shell 脚本（排除 `cache`、`code_cache`）。
         *
         * @param srcPath 源 DE 路径。
         * @param destPath 暂存目标目录路径。
         * @param callerUid 调用方应用 UID。
         * @return 完整的安全 Shell 脚本。
         */
        fun buildStagePrivateDataDeScript(srcPath: String, destPath: String, callerUid: Int): String {
            val qSrc = quoteShellArg(srcPath)
            val qDest = quoteShellArg(destPath)
            return buildString {
                append("if [ -d $qSrc ]; then ")
                append("mkdir -p $qDest && ")
                append("(tar -C $qSrc --exclude='./cache' --exclude='./code_cache' -cf - . 2>/dev/null | tar -C $qDest -xf - 2>/dev/null || cp -r $qSrc/. $qDest/ 2>/dev/null || true) && ")
                append("rm -rf $qDest/cache $qDest/code_cache && ")
                append("chown -R $callerUid:$callerUid $qDest && ")
                append("chmod -R u+rwX $qDest && ")
                append("(CTX=\$(ls -dZ \$(dirname $qDest) 2>/dev/null | awk '{print \$1}') && [ -n \"\$CTX\" ] && chcon -R \"\$CTX\" $qDest 2>/dev/null || restorecon -RF $qDest 2>/dev/null || true); ")
                append("else exit 1; fi")
            }
        }

        /**
         * 构造暂存外部目录 `/data/media/<uid>/Android/{data,obb,media}/<pkg>` 的 Shell 脚本。
         *
         * @param srcPath 源外部目录路径。
         * @param destPath 暂存目标目录路径。
         * @param callerUid 调用方应用 UID。
         * @param excludeCache 是否排除 `cache` 目录。
         * @return 完整的安全 Shell 脚本。
         */
        fun buildStageExternalDirScript(
            srcPath: String,
            destPath: String,
            callerUid: Int,
            excludeCache: Boolean
        ): String {
            val qSrc = quoteShellArg(srcPath)
            val qDest = quoteShellArg(destPath)
            val excludeFlag = if (excludeCache) "--exclude='./cache' " else ""
            return buildString {
                append("if [ -d $qSrc ]; then ")
                append("mkdir -p $qDest && ")
                append("(tar -C $qSrc ${excludeFlag}-cf - . 2>/dev/null | tar -C $qDest -xf - 2>/dev/null || cp -r $qSrc/. $qDest/ 2>/dev/null || true) && ")
                if (excludeCache) {
                    append("rm -rf $qDest/cache && ")
                }
                append("chown -R $callerUid:$callerUid $qDest && ")
                append("chmod -R u+rwX $qDest && ")
                append("(CTX=\$(ls -dZ \$(dirname $qDest) 2>/dev/null | awk '{print \$1}') && [ -n \"\$CTX\" ] && chcon -R \"\$CTX\" $qDest 2>/dev/null || restorecon -RF $qDest 2>/dev/null || true); ")
                append("else exit 1; fi")
            }
        }

        /**
         * 构造 Root 静默授予媒体读取权限（`pm grant` + `appops set`）的安全 Shell 脚本。
         *
         * 兼顾 Android 13+ 细粒度相册权限（`READ_MEDIA_IMAGES` / `READ_MEDIA_VIDEO`）与 Android 12 及以下
         * `READ_EXTERNAL_STORAGE`；`appops` 优先带 `--user <uid>` 并在旧版 ROM 不支持时自动回退无 `--user` 语法。
         *
         * @param packageName 经过校验的合法应用包名。
         * @param userId 目标 Android 用户 ID（非负）。
         * @param sdkInt 系统 API 级别。
         * @return 安全拼接的 POSIX Shell 脚本；参数非法时返回空串。
         */
        fun buildEnsureMediaPermissionsScript(
            packageName: String,
            userId: Int,
            sdkInt: Int
        ): String {
            if (userId < 0 || !isValidPackageName(packageName)) return ""
            val qPkg = quoteShellArg(packageName)
            val commands = ArrayList<String>(6)
            if (sdkInt >= 33) {
                val perms = listOf(
                    "android.permission.READ_MEDIA_IMAGES",
                    "android.permission.READ_MEDIA_VIDEO"
                )
                for (perm in perms) {
                    val qPerm = quoteShellArg(perm)
                    commands.add("pm grant --user $userId $qPkg $qPerm 2>/dev/null || pm grant $qPkg $qPerm 2>/dev/null || true")
                }
                val ops = listOf("READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "READ_EXTERNAL_STORAGE")
                for (op in ops) {
                    commands.add("appops set --user $userId $qPkg $op allow 2>/dev/null || appops set $qPkg $op allow 2>/dev/null || true")
                }
            } else {
                val qReadExt = quoteShellArg("android.permission.READ_EXTERNAL_STORAGE")
                commands.add("pm grant --user $userId $qPkg $qReadExt 2>/dev/null || pm grant $qPkg $qReadExt 2>/dev/null || true")
                commands.add("appops set --user $userId $qPkg READ_EXTERNAL_STORAGE allow 2>/dev/null || appops set $qPkg READ_EXTERNAL_STORAGE allow 2>/dev/null || true")
            }
            return commands.joinToString(" ; ")
        }

        /**
         * 构造向指定用户空间静默安装单个或多个 Split APK 的 Shell 脚本。
         *
         * @param userId 目标用户 ID。
         * @param apkFiles APK 文件列表。
         * @return 安装命令脚本。
         */
        fun buildInstallApksScript(userId: Int, apkFiles: List<File>): String {
            if (apkFiles.size == 1) {
                val apk = quoteShellArg(apkFiles.first().absolutePath)
                return "pm install --user $userId -r -g $apk"
            }
            val totalSize = apkFiles.sumOf { it.length().coerceAtLeast(1L) }
            return buildString {
                append("SESSION=\$(pm install-create --user $userId -r -g -S $totalSize | grep -oE '[0-9]+' | head -n 1) && ")
                append("if [ -z \"\$SESSION\" ]; then exit 1; fi && ")
                apkFiles.forEachIndexed { idx, file ->
                    val qFile = quoteShellArg(file.absolutePath)
                    val size = file.length().coerceAtLeast(1L)
                    val entryName = quoteShellArg("split_$idx.apk")
                    append("pm install-write -S $size \"\$SESSION\" $entryName $qFile && ")
                }
                append("pm install-commit \"\$SESSION\"")
            }
        }

        /**
         * 生成原生打包前执行的停进程脚本。限制在目标 Android 用户，识别主进程、冒号子进程及同 UID 的点号子进程。
         * 在原生归档所在的 Root Shell 内观察进程状态。系统已标记停止时先复用该状态，观察到进程时才强停。
         *
         * @param userId 目标 Android 用户号，使用进程 UID 的用户区间核对。
         * @param packageName 目标应用的合法包名。
         * @return 同步构建的脚本文本。强停或进程复核失败时输出业务错误并终止脚本，非法参数抛出异常。
         */
        internal fun buildStopBeforeRootBackupScript(userId: Int, packageName: String): String {
            require(userId >= 0 && isValidPackageName(packageName)) { "备份目标应用无效" }
            val qPackage = quoteShellArg(packageName)
            val qCe = quoteShellArg("/data/user/$userId/$packageName")
            val qDe = quoteShellArg("/data/user_de/$userId/$packageName")
            val qFailure = quoteShellArg(
                """@@RESULT:{"ok":false,"error":"备份前未能确认应用已停止，请检查 Root 授权后重试"}"""
            )
            val qRestarted = quoteShellArg(
                """@@RESULT:{"ok":false,"error":"应用强停后仍在运行或被系统重新拉起"}"""
            )
            // 小米日志中进程会在强停后几十到数百毫秒重新出现，需跨多次采样观察。
            return $$"""
                app_uid=$(stat -c %u -- $$qCe 2>/dev/null || stat -c %u -- $$qDe 2>/dev/null) || app_uid=
                backup_app_idle() {
                    processes=$(ps -A -w -o UID,ARGS 2>/dev/null) || return 2
                    printf '%s\n' "$processes" | awk -v user=$$userId -v pkg=$$qPackage -v uid="$app_uid" '
                        $1 ~ /^[0-9]+$/ {
                            seen=1
                            if (int($1 / 100000) != user) next
                            if ($2 == pkg || index($2, pkg ":") == 1) active=1
                            if (uid > 0 && $1 == uid && index($2, pkg ".") == 1) active=1
                        }
                        END { if (!seen) exit 2; if (active) exit 1 }
                    '
                }
                backup_app_stays_idle() {
                    backup_app_idle && sleep 0.25 && backup_app_idle && sleep 0.25 && backup_app_idle
                }
                stop_state=1
                if dumpsys package $$qPackage 2>/dev/null | awk -v profile='$$userId:' '
                    $1 == "User" && $2 == profile {
                        for (i=3; i<=NF; i++) if ($i == "stopped=true") stopped=1
                    }
                    END { exit !stopped }
                '; then
                    backup_app_stays_idle
                    stop_state=$?
                fi
                if [ "$stop_state" = 1 ]; then
                    for attempt in 1 2 3; do
                        am force-stop --user $$userId $$qPackage >/dev/null 2>&1 || { stop_state=2; break; }
                        backup_app_stays_idle
                        stop_state=$?
                        [ "$stop_state" = 1 ] || break
                    done
                fi
                case "$stop_state" in
                    0) ;;
                    1) printf '%s\n' $$qRestarted; exit 0 ;;
                    *) printf '%s\n' $$qFailure; exit 0 ;;
                esac
            """.trimIndent() + "\n"
        }

        /**
         * 构造执行 Rust Root 零暂存 CLI 并在结束后归还输出文件属主与权限的安全 Shell 脚本。
         *
         * `chown`/`chmod` 失败不会被 `|| true` 吞掉：若 CLI 本身失败则优先返回 CLI 退出码，否则返回属主修复错误码。
         *
         * @param cliExecutablePath `libcratebackup_cli.so` 的绝对路径。
         * @param requestJsonPath 临时 UTF-8 请求 JSON 文件路径。
         * @param chownTargets 仅移交本次生成的普通文件，禁止递归修改目录。
         * @param callerUid 调用方应用进程 UID。
         * @return 安全转义后的 POSIX Shell 脚本。
         */
        internal fun buildRootNativeBackupCliScript(
            cliExecutablePath: String,
            requestJsonPath: String,
            chownTargets: List<String>,
            callerUid: Int
        ): String {
            val qCli = quoteShellArg(cliExecutablePath)
            val qReq = quoteShellArg(requestJsonPath)
            val validTargets = chownTargets.filter { it.isNotBlank() }
            if (validTargets.isEmpty()) {
                return "$qCli --request $qReq"
            }
            val chownCmd = validTargets.joinToString(" ; ") { target ->
                val qTarget = quoteShellArg(target)
                "if [ -f $qTarget ] && [ ! -L $qTarget ]; then " +
                    "chown $callerUid:$callerUid -- $qTarget 2>/dev/null || CHOWN_RC=\$? ; " +
                    "chmod u+rw -- $qTarget 2>/dev/null || CHOWN_RC=\$? ; " +
                    "elif [ -e $qTarget ] || [ -L $qTarget ]; then CHOWN_RC=1 ; fi"
            }
            return "$qCli --request $qReq ; RC=\$? ; CHOWN_RC=0 ; $chownCmd ; " +
                "if [ \"\$RC\" -ne 0 ]; then exit \"\$RC\"; fi ; exit \"\$CHOWN_RC\""
        }

        /**
         * 将旧版外部目录参数限制在单一应用和用户，转换为同卷切换脚本。
         * @param pairs 解包目录和对应的设备目标，目标必须属于同一应用。
         * @return 纯字符串脚本，非法路径拒绝执行，实际 IO 和失败回滚由 Root Shell 完成。
         */
        internal fun buildRestoreExternalMediaScript(pairs: List<Pair<File, String>>): String {
            if (pairs.isEmpty()) return "exit 0"
            val first = DU_EXTERNAL_MEDIA_REGEX.matchEntire(pairs.first().second.trimEnd('/')) ?: return "exit 40"
            val user = first.groupValues[1].toIntOrNull() ?: return "exit 40"
            val pkg = first.groupValues[2]
            val sources = mutableMapOf<String, File>()
            for ((source, path) in pairs) {
                val target = path.trimEnd('/')
                val kind = target.substringBeforeLast('/').substringAfterLast('/')
                if (kind !in setOf("data", "obb", "media") || target != "/data/media/$user/Android/$kind/$pkg") {
                    return "exit 40"
                }
                sources[kind] = source
            }
            return AppDataRestoreTransaction(RootShellHelper(), user, pkg).standalone(sources)
        }

        /**
         * 保留旧版脚本构造接口，CE 与 DE 全部就绪后才允许替换应用数据。
         * @param userId 目标用户号。
         * @param packageName 已安装应用包名。
         * @param unpackedCeDirPath CE 来源，为空时保留原数据。
         * @param unpackedDeDirPath DE 来源，为空时保留原数据。
         * @return 无 IO 的命令文本，执行失败由特权脚本尝试回滚。
         */
        fun buildRestorePrivateDataScript(
            userId: Int,
            packageName: String,
            unpackedCeDirPath: String?,
            unpackedDeDirPath: String?
        ): String = AppDataRestoreTransaction(RootShellHelper(), userId, packageName).standalone(
            buildMap {
                if (!unpackedCeDirPath.isNullOrBlank()) put("ce", File(unpackedCeDirPath))
                if (!unpackedDeDirPath.isNullOrBlank()) put("de", File(unpackedDeDirPath))
            }
        )
    }
}
