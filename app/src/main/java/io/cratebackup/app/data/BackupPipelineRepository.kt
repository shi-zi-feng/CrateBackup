package io.cratebackup.app.data

import android.net.Uri
import android.os.Build
import android.os.Process
import io.cratebackup.app.domain.ActiveBackupState
import io.cratebackup.app.domain.AppBackupScope
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.ArchiveManifest
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSettings
import io.cratebackup.app.domain.BackupStage
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.MediaKind
import io.cratebackup.app.domain.VerifyState
import io.cratebackup.app.domain.VerifyIssue
import io.cratebackup.app.extended.ExtendedAnimationVisualProvider
import io.cratebackup.app.extended.ExtendedDataBackupService
import io.cratebackup.app.extended.ExtendedExportProgressCallback
import io.cratebackup.app.nativebridge.BackupNativeEngine
import io.cratebackup.app.nativebridge.BackupProgressCallback
import io.cratebackup.app.nativebridge.CdcPruneResult
import io.cratebackup.app.nativebridge.NativeVerifyArchiveResult
import io.cratebackup.app.nativebridge.RustJsonResultParser
import io.cratebackup.app.note.CrossBrandNoteRestore
import io.cratebackup.app.note.NoteMigrationException
import io.cratebackup.app.note.NoteVendor
import io.cratebackup.app.shizuku.ShizukuShellHelper
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 阶段节拍配置（已与前端连续动画队列解耦，默认全零延迟以释放 Rust 100% 满速吞吐）。
 *
 * 保留此类用于配置兼容性；实际视觉节奏与动态速度曲线由前端 `ui/animation` 独立消费队列平滑驱动。
 *
 * @property scanningHoldMs 兼容字段，默认 `0L`。
 * @property minSlicingStepMs 兼容字段，默认 `0L`。
 * @property packingBoxHoldMs 兼容字段，默认 `0L`。
 * @property sealingHoldMs 兼容字段，默认 `0L`。
 * @property dispatchingHoldMs 兼容字段，默认 `0L`。
 */
data class StagePacingConfig(
    val scanningHoldMs: Long = 0L,
    val minSlicingStepMs: Long = 0L,
    val packingBoxHoldMs: Long = 0L,
    val sealingHoldMs: Long = 0L,
    val dispatchingHoldMs: Long = 0L
) {
    /**
     * 返回解耦满速模式下的节拍配置（无人工睡眠阻塞）。
     *
     * @param totalApps 本批次待备份的应用总数。
     * @return 当前配置本身。
     */
    fun forBatchSize(totalApps: Int): StagePacingConfig = this
}

/**
 * 单个应用在调用 Rust 打包引擎前已完成的文件采集与 Root 暂存快照。
 *
 * 支持在上一应用的封箱/出库动画期间异步预热下一应用的暂存，实现流水线重叠执行。
 *
 * @property stagingRoot 本次应用的私有临时暂存根目录（必须在打包结束或取消时递归清理）。
 * @property sourcePaths 传给 Rust 引擎的宿主机源文件/目录路径列表。
 * @property archiveEntries 与 [sourcePaths] 一一对应的归档内部相对路径列表。
 * @property apkEntryNames 包内 `apks/` 目录下的 APK 文件名列表。
 * @property includesPrivateData 是否采集了 CE 私有数据（`data_ce`）。
 * @property includesDeviceEncryptedData 是否采集了 DE 私有数据（`data_de`）。
 * @property includesExternalData 是否采集了外部 `Android/{data,obb,media}` 数据。
 * @property preservesLoginMeta 是否采集并写入了登录态恢复元信息。
 * @property grantedPermissions 已授予运行时权限列表。
 * @property plaintextSsaid 可读明文 SSAID（或 `null`）。
 * @property useRootDirectCli 是否启用 Rust Root 零暂存直读 CLI（跳过 GB 级暂存拷贝直接以 `uid=0` 流式压缩）。
 * @property error 预采集阶段出现致命错误时的提示文案（正常为 `null`）。
 */
data class PreparedAppStaging(
    val stagingRoot: File,
    val sourcePaths: List<String> = emptyList(),
    val archiveEntries: List<String> = emptyList(),
    val apkEntryNames: List<String> = emptyList(),
    val includesPrivateData: Boolean = false,
    val includesDeviceEncryptedData: Boolean = false,
    val includesExternalData: Boolean = false,
    val preservesLoginMeta: Boolean = false,
    val grantedPermissions: List<String> = emptyList(),
    val plaintextSsaid: String? = null,
    val useRootDirectCli: Boolean = false,
    val error: String? = null
) {
    /**
     * 清理本次预热创建的临时暂存目录。
     */
    fun cleanup() {
        runCatching { stagingRoot.deleteRecursively() }
    }
}

/**
 * 单个归档校验后的业务结果。
 *
 * @property verifyState 可持久化的通过、损坏或未确认状态。
 * @property message 面向用户的可读结果说明。
 * @property issue 本次校验的具体失败类别，避免将认证和读取异常显示为内容损坏。
 */
data class VerifyOutcome(
    val verifyState: VerifyState,
    val message: String,
    val issue: VerifyIssue? = when (verifyState) {
        VerifyState.VALID -> null
        VerifyState.CORRUPTED -> VerifyIssue.DAMAGED
        else -> VerifyIssue.UNREADABLE
    }
)

/**
 * 单个归档还原后的业务结果。
 *
 * @property success 本应用可执行的还原步骤是否成功；移交安装器时需结合 [awaitingInstaller] 判断。
 * @property message 面向用户的可读结果说明。
 * @property awaitingInstaller 是否已移交系统安装器并等待用户确认；该状态不代表安装已最终完成。
 * @property warningMessage 主恢复步骤成功但 APK 或附属权限未完全恢复时的补充说明。
 */
data class RestoreOutcome(
    val success: Boolean,
    val message: String,
    val awaitingInstaller: Boolean = false,
    val warningMessage: String? = null
)

/**
 * 核心备份、校验与还原流水线仓库。
 *
 * 统筹 Root 文件采集、多用户分身、系统应用、CE/DE 双区私有数据与登录态元信息，
 * 协调应用预热、Rust 原生引擎调用与 SAF 兼容镜像，
 * 并保证所有临时目录与取消标记文件在 `finally` 中回收。
 *
 * @property workCacheDir 应用私有临时缓存目录（用于暂存与解包）。
 * @property nativeEngine Rust 原生引擎适配器。
 * @property rootShellHelper Root 命令执行助手。
 * @property catalogStore 归档索引持久化存储。
 * @property safMirrorHelper 可选的 SAF 目录镜像同步助手。
 * @property shizukuShellHelper 可选的 Shizuku 外部目录访问和安装助手。
 * @property extendedDataBackupService 可选的扩展数据采集与恢复服务。
 * @property apkInstallerLauncher 非 Root 模式下启动系统安装器并挂起等待最终结果的回调。
 * @property pacing 阶段动画节拍配置。
 * @property nativeLibraryDir 已安装的原生工具目录，未提供时使用普通 JNI 路径。
 */
class BackupPipelineRepository(
    private val workCacheDir: File,
    private val nativeEngine: BackupNativeEngine,
    private val rootShellHelper: RootShellHelper,
    private val catalogStore: ArchiveCatalogStore,
    private val safMirrorHelper: SafMirrorHelper? = null,
    private val extendedDataBackupService: ExtendedDataBackupService? = null,
    private val apkInstallerLauncher: (suspend (File) -> Boolean)? = null,
    private val pacing: StagePacingConfig = StagePacingConfig(),
    private val nativeLibraryDir: File? = null,
    private val shizukuShellHelper: ShizukuShellHelper? = null
) {

    /** 串行保护归档导入与目录索引写入，避免并发传输重复登记。 */
    private val archiveImportMutex = Mutex()

    /**
     * 验证并登记收到的 `.cbak` 归档；若现有口令无法解密，则以未验证状态登记，供用户之后输入口令。
     * 文件校验与目录写入在 IO 协程中执行，并通过互斥锁串行化。
     *
     * @param file 收到的归档文件。
     * @param passphrase 用于验证加密归档的口令；为空时按无口令验证。
     * @return 成功登记的归档记录；文件类型不符或验证失败时返回 `null`。
     */
    suspend fun importArchiveFile(file: File, passphrase: String? = null): ArchiveRecord? =
        registerArchive(file, passphrase, null, null)

    /**
     * 在 IO 协程的导入互斥锁内合并同名和镜像记录，Root 枚举时沿用同一文件的校验结果。
     *
     * @param file 原始归档位置，不保存临时路径。
     * @param passphrase 普通 JNI 校验使用的可选口令。
     * @param rootVerification 已完成的特权校验结果，为空时执行普通校验。
     * @param rootSize 特权枚举得到的文件长度。
     * @return 已登记的记录，无法识别时返回 null，索引异常交给调用方处理。
     */
    private suspend fun registerArchive(
        file: File,
        passphrase: String?,
        rootVerification: NativeVerifyArchiveResult?,
        rootSize: Long?
    ): ArchiveRecord? =
        withContext(Dispatchers.IO) {
            archiveImportMutex.withLock {
                if ((rootSize == null && !file.isFile) || !file.extension.equals("cbak", ignoreCase = true)) {
                    return@withLock null
                }
                val canonicalPath = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
                val existingRecords = catalogStore.loadRecords(pruneMissing = false)
                val existing = existingRecords.firstOrNull { record ->
                    runCatching { File(record.archivePath).canonicalPath }.getOrDefault(record.archivePath) == canonicalPath
                }
                val verification = rootVerification ?: nativeEngine.verifyArchive(
                    archivePath = canonicalPath,
                    expectedBlake3 = null,
                    passphrase = passphrase?.takeIf { it.isNotEmpty() }
                )
                val importedRecord = ArchiveImportSupport.createRecord(file, verification, rootSize)
                    ?: return@withLock null
                val incomingIsSafCache = ArchiveImportSupport.isSafCachePath(canonicalPath)
                // 检查逻辑重复（例如本地主归档与 saf_archive_cache 镜像副本），避免同一份备份在索引中出现双份记录。
                val logicalDup = existingRecords.firstOrNull { record ->
                    record.id != existing?.id &&
                        ArchiveImportSupport.isLogicalDuplicate(record, importedRecord)
                }
                if (incomingIsSafCache && logicalDup != null && !ArchiveImportSupport.isSafCachePath(logicalDup.archivePath)) {
                    return@withLock logicalDup
                }
                val record = importedRecord.copy(
                    id = existing?.id ?: importedRecord.id,
                    note = existing?.note?.ifBlank { logicalDup?.note.orEmpty() } ?: logicalDup?.note.orEmpty(),
                    isLocked = (existing?.isLocked ?: false) || (logicalDup?.isLocked ?: false)
                )
                catalogStore.upsertRecord(record)
                if (!incomingIsSafCache && logicalDup != null && ArchiveImportSupport.isSafCachePath(logicalDup.archivePath)) {
                    // 本地主归档已接管索引时，移除对应的 saf_archive_cache 冗余副本记录。
                    catalogStore.removeRecord(logicalDup.id)
                }
                record
            }
        }

    /**
     * 在 IO 协程枚举所选目录。Root 模式先按普通文件类型读取大小与路径，避免分区存储
     * 只返回部分条目；失败时仍可扫描应用能读取的文件。不会递归进入其他目录。
     *
     * @param directory 备份目录。
     * @param passphrase 导入时使用的可选口令。
     * @param settings 本次刷新使用的设置，未提供时不启动特权进程。
     * @return 保留有效索引并登记新归档后的列表，单项无法校验不影响其他归档。
     */
    suspend fun importUnindexedArchives(
        directory: File,
        passphrase: String? = null,
        settings: BackupSettings? = null
    ): List<ArchiveRecord> = withContext(Dispatchers.IO) {
        val knownPaths = catalogStore.loadRecords(pruneMissing = false)
            .mapTo(HashSet()) { record ->
                runCatching { File(record.archivePath).canonicalPath }.getOrDefault(record.archivePath)
            }
        val cli = if (settings != null && isRootDirectOutput(settings) && directory == File(settings.backupDirPath)) {
            resolveRootCliExecutable()
        } else null
        val candidates = linkedMapOf<File, Long?>()
        directory.listFiles()?.filter { it.isFile && it.extension.equals("cbak", true) }
            ?.forEach { candidates[it] = null }
        if (cli != null) {
            val dir = RootShellHelper.quoteShellArg(directory.absolutePath)
            val listing = rootShellHelper.execSu(
                "find $dir -maxdepth 1 -type f -iname '*.cbak' -exec stat -c '%s %n' {} +"
            )
            if (listing.isSuccess) {
                for (line in listing.stdout.lineSequence()) {
                    val size = line.substringBefore(' ').toLongOrNull() ?: continue
                    val file = File(line.substringAfter(' '))
                    if (file.parentFile == directory && file.extension.equals("cbak", true) &&
                        RootStoragePathResolver.isRootManagedPath(file.path)
                    ) candidates[file] = size
                }
            }
        }
        for ((file, size) in candidates.entries.sortedBy { it.key.name.lowercase(Locale.ROOT) }) {
            val path = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
            if (path in knownPaths || file.absolutePath in knownPaths) continue
            try {
                if (size != null && cli != null) {
                    val verified = verifyWithCli(cli, file, null, passphrase, false, true, true)
                    if (verified != null) registerArchive(file, passphrase, verified, size)
                    else if (file.canRead()) importArchiveFile(file, passphrase)
                } else importArchiveFile(file, passphrase)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: java.io.IOException) {
                // 可移动卷可能在扫描过程中被拔出，保留原索引以便重新挂载后重试。
            }
        }
        catalogStore.loadRecords(pruneMissing = true)
    }

    /**
     * 线程安全地确保目标目录存在。
     *
     * @param dir 待确保存在的目录对象。
     * @return 已创建或已存在的目录对象本身。
     */
    private fun ensureDirExists(dir: File): File {
        if (!dir.exists()) {
            synchronized(fileAllocationLock) {
                if (!dir.exists()) {
                    dir.mkdirs()
                }
            }
        }
        return dir
    }

    /**
     * 判断当前归档是否已经由 Root Rust CLI 直接写入外置存储卷。
     *
     * Root 直写路径不需要再经过 SAF 镜像，否则会产生一次额外的完整复制；非 Root 或普通应用私有目录
     * 仍保留原有镜像行为。路径只依据已持久化的安全前缀判断，避免把任意路径交给特权进程。
     *
     * @param settings 当前备份设置。
     * @return Root 模式且输出路径位于外置存储挂载目录时返回 `true`。
     */
    private fun isRootDirectOutput(settings: BackupSettings): Boolean =
        settings.mode == BackupMode.ROOT &&
            RootStoragePathResolver.isRootManagedPath(settings.backupDirPath) &&
            (settings.backupDirTreeUri.isNullOrBlank() ||
                RootStoragePathResolver.resolve(settings.backupDirTreeUri) == settings.backupDirPath)

    /**
     * 为普通 JNI 读取接口准备 Root 外置卷归档的私有暂存副本。
     *
     * 归档备份阶段直接写入外置卷，恢复或校验阶段仍需要把文件交给当前应用 UID 的 JNI 接口。
     * 只有应用进程无法读取原路径时才通过 Root 临时复制，复制失败则返回原路径并由调用方给出失败提示。
     *
     * @param sourcePath 外置卷上的归档绝对路径。
     * @param cacheDir 当前任务的私有暂存目录。
     * @param allowRoot 当前模式是否允许访问 Root 归档。
     * @param cancelCheck 复制期间的取消检查。
     * @return 应用可读取的归档文件，或无法准备时的原始路径。
     */
    private suspend fun materializeRootArchive(
        sourcePath: String,
        cacheDir: File,
        allowRoot: Boolean,
        cancelCheck: (() -> Boolean)? = null
    ): File {
        val source = File(sourcePath)
        if (!allowRoot || !RootStoragePathResolver.isRootManagedPath(sourcePath)) return source
        // FUSE 允许 stat 并不保证能打开文件，只有实际打开成功才交给普通 JNI。
        if (source.isFile && runCatching { source.inputStream().use { } }.isSuccess) return source
        if (!cacheDir.exists() && !cacheDir.mkdirs()) return source
        val target = File(
            cacheDir,
            "archive_${uniqueSequence.incrementAndGet()}_${source.name.ifBlank { "restore.cbak" }}"
        )
        return if (rootShellHelper.copyRootFileToApp(sourcePath, target, cancelCheck)) target else source
    }

    /**
     * 生成单调递增的毫秒级时间戳，确保并发备份产出的记录 ID 绝对唯一。
     *
     * @return 严格递增的毫秒级时间戳。
     */
    private fun nextMonotonicTimestampMs(): Long {
        while (true) {
            val prev = monotonicTimestampMs.get()
            val candidate = maxOf(System.currentTimeMillis(), prev + 1L)
            if (monotonicTimestampMs.compareAndSet(prev, candidate)) {
                return candidate
            }
        }
    }

    /**
     * 在应用私有缓存目录下线程安全地创建全局唯一的临时暂存目录。
     *
     * 结合纳秒时间戳与原子自增序号 [uniqueSequence]，杜绝多路并发备份时出现 `stagingRoot` 目录名冲突。
     *
     * @param prefix 目录名前缀（已自动过滤路径分隔符等非法字符）。
     * @return 新建并已确保存在的独立暂存根目录。
     */
    private fun createUniqueStagingDir(prefix: String): File {
        val cacheRoot = ensureDirExists(workCacheDir)
        val safePrefix = prefix.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val seq = uniqueSequence.incrementAndGet()
        val dir = File(cacheRoot, "${safePrefix}_${System.nanoTime()}_$seq")
        dir.mkdirs()
        return dir
    }

    /**
     * 线程安全地为本次打包预占唯一的目标归档文件路径。
     *
     * 当并发线程在同一秒内对同一包名发起打包或目标文件已存在时，自动追加原子序号后缀以避免互相覆盖；
     * 调用方必须在打包结束的 `finally` 块中调用 [releaseOutputFileReservation] 释放预占。
     *
     * @param outputDir 归档输出目录。
     * @param preferredFileName 首选归档文件名（如 `pkg_v1.0_20261210_120000.cbak`）。
     * @return 已完成预占、无并发冲突的输出 [File]。
     */
    private fun reserveUniqueOutputFile(outputDir: File, preferredFileName: String): File {
        ensureDirExists(outputDir)
        synchronized(fileAllocationLock) {
            var candidate = File(outputDir, preferredFileName)
            while (candidate.exists() || activeOutputPaths.contains(candidate.absolutePath)) {
                val dotIndex = preferredFileName.lastIndexOf('.')
                val seq = uniqueSequence.incrementAndGet()
                val nextName = if (dotIndex > 0) {
                    "${preferredFileName.substring(0, dotIndex)}_$seq${preferredFileName.substring(dotIndex)}"
                } else {
                    "${preferredFileName}_$seq"
                }
                candidate = File(outputDir, nextName)
            }
            activeOutputPaths.add(candidate.absolutePath)
            return candidate
        }
    }

    /**
     * 释放 [reserveUniqueOutputFile] 登记的输出路径预占标记。
     *
     * @param outputFile 已完成写入或中止的输出文件对象。
     */
    private fun releaseOutputFileReservation(outputFile: File?) {
        val path = outputFile?.absolutePath ?: return
        synchronized(fileAllocationLock) {
            activeOutputPaths.remove(path)
        }
    }

    /**
     * 解析随 APK 解压到 `nativeLibraryDir` 的 Rust Root 零暂存直读 CLI 可执行文件。
     *
     * @return 当 `libcratebackup_cli.so` 存在且可执行时返回其 [File]，否则返回 `null` 回落至传统暂存链路。
     */
    private fun resolveRootCliExecutable(): File? {
        val dir = nativeLibraryDir ?: return null
        val cli = File(dir, ROOT_CLI_BIN_NAME)
        return cli.takeIf { it.exists() && it.isFile && it.canExecute() }
    }

    /**
     * 为指定应用执行前置文件采集与 Root 单脚本批处理暂存，严格遵循该应用的 [AppBackupScope]（本体 / 数据开关）。
     *
     * 可直接由 [backupSingleApp] 调用，也可在上一应用打包完成时由上层提前在 `Dispatchers.IO` 并发触发以掩盖暂存耗时。
     * 支持通过 [cancelFlagFile] 实时中断耗时较长的 Root 暂存子进程，并通过 [onStageUpdate] 回传子阶段状态文案。
     *
     * @param app 待采集的应用元数据。
     * @param settings 当前全局备份设置。
     * @param scope 该应用的细粒度备份内容配置（是否包含 APK 本体、是否包含应用数据）。
     * @param cancelFlagFile 可选取消标志文件；存在时立即中止 Root 暂存。
     * @param onStageUpdate 可选暂存子阶段中文提示回调。
     * @return 封装了暂存路径与元信息的 [PreparedAppStaging]。
     */
    suspend fun prepareAppStaging(
        app: AppItem,
        settings: BackupSettings,
        scope: AppBackupScope = AppBackupScope(),
        cancelFlagFile: File? = null,
        onStageUpdate: ((String) -> Unit)? = null
    ): PreparedAppStaging = withContext(Dispatchers.IO) {
        val stagingRoot = createUniqueStagingDir("stage_u${app.userId}_${app.packageName}")

        val sourcePaths = ArrayList<String>()
        val archiveEntries = ArrayList<String>()
        val apkEntryNames = ArrayList<String>()

        if (scope.includeApk) {
            app.apkPaths.forEachIndexed { idx, apkPath ->
                val apkFile = File(apkPath)
                if (apkFile.exists() && apkFile.canRead()) {
                    val entryName = if (idx == 0) "base.apk" else "split_${idx}_${apkFile.name}"
                    sourcePaths.add(apkFile.absolutePath)
                    archiveEntries.add("apks/$entryName")
                    apkEntryNames.add(entryName)
                }
            }
        }

        var includesPrivateData = false
        var includesDeviceEncryptedData = false
        var includesExternalData = false
        var preservesLoginMeta = false
        var grantedPermissions: List<String> = emptyList()
        var plaintextSsaid: String? = null
        var useRootDirectCli = false

        if (scope.includeData) {
            if (settings.mode == BackupMode.ROOT) {
                val callerUid = runCatching { Process.myUid() }.getOrDefault(0)
                val rootCli = resolveRootCliExecutable()
                val batched = if (rootCli != null) {
                    // 优先启用 Rust Root 零暂存直读模式：仅做毫秒级目录探测与元信息导出，省去 GB 级临时拷贝。
                    useRootDirectCli = true
                    onStageUpdate?.invoke("正在探测应用数据目录（零暂存直读）")
                    val metaDir = File(stagingRoot, "meta").apply { mkdirs() }
                    rootShellHelper.prepareRootDirectMetadata(
                        userId = app.userId,
                        packageName = app.packageName,
                        metaDir = metaDir,
                        callerUid = callerUid,
                        cancelCheck = cancelFlagFile?.let { flag -> { flag.exists() } }
                    )
                } else {
                    // 兼容降级：若未打包 CLI 或处于 JVM 单元测试环境，回落至批处理暂存模式。
                    rootShellHelper.stageAllBackupDataBatched(
                        userId = app.userId,
                        packageName = app.packageName,
                        stagingRootDir = stagingRoot,
                        callerUid = callerUid,
                        cancelCheck = cancelFlagFile?.let { flag -> { flag.exists() } },
                        onStageUpdate = onStageUpdate
                    )
                }

                if (batched.probeFailed) {
                    return@withContext PreparedAppStaging(
                        stagingRoot = stagingRoot,
                        error = "无法读取应用数据目录，请检查 Root 授权及用户空间是否已解锁"
                    )
                }
                if (batched.hasCe) {
                    sourcePaths.add(
                        if (useRootDirectCli) "/data/user/${app.userId}/${app.packageName}"
                        else File(stagingRoot, "data_ce").absolutePath
                    )
                    archiveEntries.add("data_ce")
                    includesPrivateData = true
                }
                if (batched.hasDe) {
                    sourcePaths.add(
                        if (useRootDirectCli) "/data/user_de/${app.userId}/${app.packageName}"
                        else File(stagingRoot, "data_de").absolutePath
                    )
                    archiveEntries.add("data_de")
                    includesDeviceEncryptedData = true
                }
                if (batched.external.hasData) {
                    sourcePaths.add(
                        if (useRootDirectCli) "/data/media/${app.userId}/Android/data/${app.packageName}"
                        else File(stagingRoot, "external_data").absolutePath
                    )
                    archiveEntries.add("external_data")
                }
                if (batched.external.hasObb) {
                    sourcePaths.add(
                        if (useRootDirectCli) "/data/media/${app.userId}/Android/obb/${app.packageName}"
                        else File(stagingRoot, "external_obb").absolutePath
                    )
                    archiveEntries.add("external_obb")
                }
                if (batched.external.hasMedia) {
                    sourcePaths.add(
                        if (useRootDirectCli) "/data/media/${app.userId}/Android/media/${app.packageName}"
                        else File(stagingRoot, "external_media").absolutePath
                    )
                    archiveEntries.add("external_media")
                }
                includesExternalData = batched.external.hasAny

                grantedPermissions = batched.grantedPermissions
                plaintextSsaid = batched.plaintextSsaid
                preservesLoginMeta = includesPrivateData || includesDeviceEncryptedData || grantedPermissions.isNotEmpty()

                if (preservesLoginMeta) {
                    val metaDir = File(stagingRoot, "meta").apply { mkdirs() }
                    val loginMetaFile = File(metaDir, "login_meta.json")
                    val metaJson = buildLoginMetaJson(
                        userId = app.userId,
                        userLabel = app.userLabel,
                        packageName = app.packageName,
                        isSystemApp = app.isSystemApp,
                        grantedPermissions = grantedPermissions,
                        ssaid = plaintextSsaid
                    )
                    loginMetaFile.writeText(metaJson, Charsets.UTF_8)
                    sourcePaths.add(metaDir.absolutePath)
                    archiveEntries.add("meta")
                }
            } else if (settings.mode == BackupMode.SHIZUKU && shizukuShellHelper != null) {
                // Shizuku 只能访问受限外部目录，不能把暂存数据标记为应用私有数据。
                val external = shizukuShellHelper.stageExternalAndroidDirs(app.packageName, stagingRoot)
                if (external.hasData) {
                    sourcePaths.add(File(stagingRoot, "external_data").absolutePath)
                    archiveEntries.add("external_data")
                }
                if (external.hasObb) {
                    sourcePaths.add(File(stagingRoot, "external_obb").absolutePath)
                    archiveEntries.add("external_obb")
                }
                if (external.hasMedia) {
                    sourcePaths.add(File(stagingRoot, "external_media").absolutePath)
                    archiveEntries.add("external_media")
                }
                includesExternalData = external.hasAny
            } else {
                val externalDir = File("/sdcard/Android/data/${app.packageName}/files")
                if (externalDir.exists() && externalDir.isDirectory && externalDir.canRead()) {
                    val children = externalDir.listFiles()
                    if (children != null && children.isNotEmpty()) {
                        sourcePaths.add(externalDir.absolutePath)
                        archiveEntries.add("external_data")
                        includesExternalData = true
                    }
                }
            }
        }

        if (sourcePaths.isEmpty()) {
            return@withContext PreparedAppStaging(
                stagingRoot = stagingRoot,
                error = "未能采集到任何可备份文件"
            )
        }

        PreparedAppStaging(
            stagingRoot = stagingRoot,
            sourcePaths = sourcePaths,
            archiveEntries = archiveEntries,
            apkEntryNames = apkEntryNames,
            includesPrivateData = includesPrivateData,
            includesDeviceEncryptedData = includesDeviceEncryptedData,
            includesExternalData = includesExternalData,
            preservesLoginMeta = preservesLoginMeta,
            grantedPermissions = grantedPermissions,
            plaintextSsaid = plaintextSsaid,
            useRootDirectCli = useRootDirectCli
        )
    }

    /**
     * 在 IO 协程执行应用备份。即使仅选 APK，也按输出目录决定是否由 Root 写入；
     * 共享访问权覆盖基线选择到新归档登记，失败或取消时释放路径预占并清理暂存。
     *
     * 仅发射真实的 `SCANNING` 与 `SLICING`（Rust 0..64 实时分片进度）并在落盘后立即返回，
     * 由前端独立动画队列平滑衔接封箱、盖章与出库编排，彻底避免 UI 睡眠拖慢备份吞吐。
     *
     * @param app 待备份的应用信息（包含 `userId`、`userLabel`、`isSystemApp`、`iconPixelGrid` 等元数据）。
     * @param index 当前应用在批次中的 1-based 序号。
     * @param totalApps 本批次待备份应用总数。
     * @param settings 当前全局备份设置。
     * @param effectivePassphrase 本次生效的加密口令（严禁输出到日志）。
     * @param cancelFlagFile 取消标志文件；文件存在时中止任务。
     * @param completedPackages 已完成应用键（`appKey`）集合快照。
     * @param failedPackages 已失败应用键（`appKey`）及原因映射快照。
     * @param sessionId 本次批量备份共享的批次 ID。
     * @param sessionLabel 本次批量备份的中文可读标题。
     * @param preStaged 可选由流水线提前预热好的暂存快照；为 `null` 时现场调用 [prepareAppStaging]。
     * @param onPackingComplete 在 Rust 打包完成时触发的可选钩子，用于并发启动下一应用暂存。
     * @param onStateUpdate 状态更新回调。
     * @return 单应用备份结果封装 [SingleBackupOutcome]（含原始字节数用于累计汇总）。
     */
    suspend fun backupSingleApp(
        app: AppItem,
        index: Int,
        totalApps: Int,
        settings: BackupSettings,
        effectivePassphrase: String?,
        cancelFlagFile: File,
        completedPackages: Set<String>,
        failedPackages: Map<String, String>,
        sessionId: String = "",
        sessionLabel: String = "",
        scope: AppBackupScope = AppBackupScope(),
        preStaged: PreparedAppStaging? = null,
        onPackingComplete: (() -> Unit)? = null,
        onStateUpdate: (ActiveBackupState) -> Unit
    ): SingleBackupOutcome = ArchiveOperationGate.shared withContext@{
        val outputDir = ensureDirExists(File(settings.backupDirPath))
        val totalChunks = DEFAULT_TOTAL_CHUNKS
        val displayTag = if (app.isClonedApp) "${app.appName} (${app.userLabel})" else app.appName
        var staging: PreparedAppStaging? = preStaged
        var reservedOutputFile: File? = null
        var pendingIndexFile: File? = null
        var usedRootDirectCli = false
        var committed = false
        var cdcLocked = false

        fun emit(
            stage: BackupStage,
            chunkIndex: Int = 0,
            progressFraction: Float = 0f,
            bytesProcessed: Long = 0L,
            totalBytes: Long = app.estimatedSizeBytes,
            speedBytesPerSec: Long = 0L,
            statusMessage: String = ""
        ) {
            onStateUpdate(
                ActiveBackupState(
                    isRunning = true,
                    currentApp = app,
                    currentIndex = index,
                    totalApps = totalApps,
                    stage = stage,
                    chunkIndex = chunkIndex.coerceIn(0, totalChunks),
                    totalChunks = totalChunks,
                    progressFraction = progressFraction.coerceIn(0f, 1f),
                    bytesProcessed = bytesProcessed,
                    totalBytes = totalBytes,
                    speedBytesPerSec = speedBytesPerSec,
                    statusMessage = statusMessage,
                    completedPackages = completedPackages,
                    failedPackages = failedPackages
                )
            )
        }

        try {
            if (cancelFlagFile.exists()) {
                return@withContext SingleBackupOutcome(cancelled = true)
            }

            if (settings.encryptionEnabled && effectivePassphrase.isNullOrEmpty()) {
                return@withContext SingleBackupOutcome(error = "加密口令不可用，已停止备份")
            }

            // 1. SCANNING：采集 APK 与 Root 批处理暂存（实时汇报暂存子阶段并响应取消标志）
            emit(
                stage = BackupStage.SCANNING,
                chunkIndex = 0,
                progressFraction = 0.02f,
                statusMessage = "正在扫描 $displayTag..."
            )

            val scanStep = AtomicInteger(0)
            val prepared = staging ?: prepareAppStaging(
                app = app,
                settings = settings,
                scope = scope,
                cancelFlagFile = cancelFlagFile,
                onStageUpdate = { subStage ->
                    val currentStep = scanStep.incrementAndGet().coerceAtMost(6)
                    emit(
                        stage = BackupStage.SCANNING,
                        chunkIndex = 0,
                        progressFraction = 0.02f + currentStep * 0.01f,
                        statusMessage = "$subStage · $displayTag"
                    )
                }
            ).also { staging = it }
            if (cancelFlagFile.exists()) {
                return@withContext SingleBackupOutcome(cancelled = true)
            }
            if (prepared.error != null) {
                return@withContext SingleBackupOutcome(error = prepared.error)
            }

            val createdAt = nextMonotonicTimestampMs()
            val encrypted = settings.encryptionEnabled && !effectivePassphrase.isNullOrEmpty()
            val includesApk = scope.includeApk && prepared.apkEntryNames.isNotEmpty()
            val manifest = ArchiveManifest(
                packageName = app.packageName,
                appName = app.appName,
                versionName = app.versionName,
                versionCode = app.versionCode,
                backupMode = settings.mode,
                compressionLevel = settings.compressionLevel,
                encrypted = encrypted,
                createdAtEpochMs = createdAt,
                apkEntryNames = prepared.apkEntryNames,
                includesPrivateData = prepared.includesPrivateData,
                includesDeviceEncryptedData = prepared.includesDeviceEncryptedData,
                includesExternalData = prepared.includesExternalData,
                userId = app.userId,
                userLabel = app.userLabel,
                isSystemApp = app.isSystemApp,
                preservesLoginMeta = prepared.preservesLoginMeta,
                grantedPermissions = prepared.grantedPermissions,
                ssaid = prepared.plaintextSsaid,
                includesApk = includesApk,
                sessionId = sessionId,
                sessionLabel = sessionLabel
            )

            val fileName = buildArchiveFileName(app.userId, app.packageName, app.versionName, createdAt)
            val outputFile = reserveUniqueOutputFile(outputDir, fileName).also { reservedOutputFile = it }

            // 2. SLICING：根据是否启用增量备份选择全量打包或 Rust BLAKE3 文件指纹差异打包
            val scopeEstimateBytes = (
                (if (scope.includeApk) app.apkSizeBytes else 0L) +
                    (if (scope.includeData) app.dataSizeBytes.coerceAtLeast(0L) else 0L)
                ).coerceAtLeast(1L)
            // 使用原子变量保证 Rust/JNI 回调线程与调用协程线程之间的内存可见性。
            val lastTotalBytes = AtomicLong(scopeEstimateBytes)
            val lastSpeed = AtomicLong(0L)

            emit(
                stage = BackupStage.SLICING,
                chunkIndex = 1,
                progressFraction = 1f / totalChunks,
                statusMessage = if (settings.incrementalEnabled) {
                    "正在比对变动文件 $displayTag..."
                } else {
                    "正在高速压缩 $displayTag..."
                }
            )

            val callback = object : BackupProgressCallback {
                override fun onProgress(
                    chunkIndex: Int,
                    totalChunks: Int,
                    bytesProcessed: Long,
                    totalBytes: Long,
                    speedBytesPerSec: Long
                ) {
                    val safeTotal = totalChunks.coerceAtLeast(1)
                    val clampedChunk = chunkIndex.coerceIn(0, safeTotal)
                    val resolvedTotal = totalBytes.coerceAtLeast(bytesProcessed).coerceAtLeast(1L)
                    lastTotalBytes.set(resolvedTotal)
                    lastSpeed.set(speedBytesPerSec)
                    emit(
                        stage = BackupStage.SLICING,
                        chunkIndex = clampedChunk,
                        progressFraction = clampedChunk.toFloat() / safeTotal.toFloat(),
                        bytesProcessed = bytesProcessed,
                        totalBytes = resolvedTotal,
                        speedBytesPerSec = speedBytesPerSec,
                        statusMessage = "正在高速打包 $clampedChunk/$safeTotal · $displayTag"
                    )
                }
            }

            var finalArchivePath: String
            var finalSize: Long
            var blake3Hash: String
            var finalEncrypted: Boolean
            var isIncrementalArchive = false
            var parentArchiveId: String? = null
            var savedIndexPath: String? = null
            var skippedFilesCount = 0
            var isCdcSnapshot = false

            val rootDirectOutput = isRootDirectOutput(settings)
            val rootCliExec = if (prepared.useRootDirectCli || rootDirectOutput) resolveRootCliExecutable() else null
            if (rootDirectOutput && rootCliExec == null && !outputDir.canWrite()) {
                return@withContext SingleBackupOutcome(error = "Root 打包工具不可用，无法写入当前备份目录")
            }
            val callerUid = if (rootCliExec != null) runCatching { Process.myUid() }.getOrDefault(0) else 0

            if (settings.cdcDedupeEnabled && !encrypted) {
                // JNI 与 Root CLI 分属不同进程，在启动前取得同一把锁，直至快照登记完成。
                cdcMutex.lock()
                cdcLocked = true
                val vaultDir = ensureDirExists(File(outputDir, CDC_VAULT_DIR_NAME))
                val cdcResult = if (rootCliExec != null) {
                    usedRootDirectCli = true
                    val rawJson = runDirectRootCliBackup(
                        cliExecutable = rootCliExec,
                        stagingRoot = prepared.stagingRoot,
                        mode = "cdc",
                        manifestJson = manifest.toJsonString(),
                        sourcePaths = prepared.sourcePaths,
                        archiveEntries = prepared.archiveEntries,
                        outputPath = "",
                        vaultDir = vaultDir.absolutePath,
                        baseIndexPath = null,
                        newIndexPath = "",
                        compressionLevel = settings.compressionLevel.zstdLevel,
                        passphrase = null,
                        cancelFlagFile = cancelFlagFile,
                        chownTargets = listOf(vaultDir.absolutePath),
                        callerUid = callerUid,
                        callback = callback
                    )
                    if (rawJson == null) {
                        return@withContext if (cancelFlagFile.exists()) {
                            SingleBackupOutcome(cancelled = true)
                        } else {
                            SingleBackupOutcome(error = "Root 原生去重打包进程未返回结果")
                        }
                    }
                    RustJsonResultParser.parseCdcSnapshot(rawJson)
                } else {
                    nativeEngine.cdcCreateSnapshot(
                        vaultDir = vaultDir.absolutePath,
                        manifestJson = manifest.toJsonString(),
                        sourcePaths = prepared.sourcePaths,
                        archiveEntries = prepared.archiveEntries,
                        compressionLevel = settings.compressionLevel.zstdLevel,
                        cancelFlagPath = cancelFlagFile.absolutePath,
                        callback = callback
                    )
                }
                if (cdcResult.cancelled || cancelFlagFile.exists()) {
                    return@withContext SingleBackupOutcome(cancelled = true)
                }
                if (!cdcResult.ok) {
                    return@withContext SingleBackupOutcome(
                        error = cdcResult.error ?: "创建块级去重快照失败"
                    )
                }
                finalArchivePath = cdcResult.snapshotPath
                finalSize = cdcResult.newChunkBytes.coerceAtLeast(File(cdcResult.snapshotPath).length())
                blake3Hash = cdcResult.snapshotBlake3.ifBlank { cdcResult.snapshotId }
                finalEncrypted = false
                isCdcSnapshot = true
            } else if (settings.incrementalEnabled) {
                val existingRecords = catalogStore.loadRecords(pruneMissing = true)
                val baseArchive = existingRecords.firstOrNull { rec ->
                    rec.userId == app.userId &&
                        rec.packageName == app.packageName &&
                        rec.encrypted == encrypted &&
                        !rec.isCdcSnapshot && File(rec.archivePath).parentFile == outputDir &&
                        !rec.indexPath.isNullOrBlank() &&
                        (File(rec.indexPath).exists() ||
                            RootStoragePathResolver.isRootManagedPath(rec.indexPath))
                }
                val indexOutputFile = File(outputDir, "${outputFile.nameWithoutExtension}.index.json")
                    .also { pendingIndexFile = it }

                val incResult = if (rootCliExec != null) {
                    usedRootDirectCli = true
                    val rawJson = runDirectRootCliBackup(
                        cliExecutable = rootCliExec,
                        stagingRoot = prepared.stagingRoot,
                        mode = "incremental",
                        manifestJson = manifest.toJsonString(),
                        sourcePaths = prepared.sourcePaths,
                        archiveEntries = prepared.archiveEntries,
                        outputPath = outputFile.absolutePath,
                        vaultDir = "",
                        baseIndexPath = baseArchive?.indexPath,
                        newIndexPath = indexOutputFile.absolutePath,
                        compressionLevel = settings.compressionLevel.zstdLevel,
                        passphrase = if (encrypted) effectivePassphrase else null,
                        cancelFlagFile = cancelFlagFile,
                        chownTargets = listOf(outputFile.absolutePath, indexOutputFile.absolutePath),
                        callerUid = callerUid,
                        callback = callback
                    )
                    if (rawJson == null) {
                        return@withContext if (cancelFlagFile.exists()) {
                            SingleBackupOutcome(cancelled = true)
                        } else {
                            SingleBackupOutcome(error = "Root 原生增量打包进程未返回结果")
                        }
                    }
                    RustJsonResultParser.parseIncrementalBackup(rawJson)
                } else {
                    nativeEngine.createIncrementalBackup(
                        manifestJson = manifest.toJsonString(),
                        sourcePaths = prepared.sourcePaths,
                        archiveEntries = prepared.archiveEntries,
                        baseIndexPath = baseArchive?.indexPath,
                        outputPath = outputFile.absolutePath,
                        indexOutputPath = indexOutputFile.absolutePath,
                        compressionLevel = settings.compressionLevel.zstdLevel,
                        passphrase = if (encrypted) effectivePassphrase else null,
                        cancelFlagPath = cancelFlagFile.absolutePath,
                        callback = callback
                    )
                }

                if (incResult.cancelled || cancelFlagFile.exists()) {
                    return@withContext SingleBackupOutcome(cancelled = true)
                }
                if (!incResult.ok) {
                    return@withContext SingleBackupOutcome(
                        error = incResult.error ?: "增量打包失败"
                    )
                }
                finalArchivePath = incResult.archivePath.ifBlank { outputFile.absolutePath }
                finalSize = if (incResult.archiveSize > 0L) incResult.archiveSize else outputFile.length()
                blake3Hash = incResult.blake3
                finalEncrypted = incResult.encrypted || encrypted
                isIncrementalArchive = incResult.isIncremental
                parentArchiveId = if (incResult.isIncremental) baseArchive?.id else null
                savedIndexPath = indexOutputFile.absolutePath.takeIf {
                    (rootDirectOutput && rootCliExec != null) || indexOutputFile.exists()
                }
                skippedFilesCount = incResult.skippedFiles
            } else {
                val nativeResult = if (rootCliExec != null) {
                    usedRootDirectCli = true
                    val rawJson = runDirectRootCliBackup(
                        cliExecutable = rootCliExec,
                        stagingRoot = prepared.stagingRoot,
                        mode = "full",
                        manifestJson = manifest.toJsonString(),
                        sourcePaths = prepared.sourcePaths,
                        archiveEntries = prepared.archiveEntries,
                        outputPath = outputFile.absolutePath,
                        vaultDir = "",
                        baseIndexPath = null,
                        newIndexPath = "",
                        compressionLevel = settings.compressionLevel.zstdLevel,
                        passphrase = if (encrypted) effectivePassphrase else null,
                        cancelFlagFile = cancelFlagFile,
                        chownTargets = listOf(outputFile.absolutePath),
                        callerUid = callerUid,
                        callback = callback
                    )
                    if (rawJson == null) {
                        return@withContext if (cancelFlagFile.exists()) {
                            SingleBackupOutcome(cancelled = true)
                        } else {
                            SingleBackupOutcome(error = "Root 原生打包进程未返回结果")
                        }
                    }
                    RustJsonResultParser.parseCreateBackup(rawJson)
                } else {
                    nativeEngine.createBackup(
                        manifestJson = manifest.toJsonString(),
                        sourcePaths = prepared.sourcePaths,
                        archiveEntries = prepared.archiveEntries,
                        outputPath = outputFile.absolutePath,
                        compressionLevel = settings.compressionLevel.zstdLevel,
                        passphrase = if (encrypted) effectivePassphrase else null,
                        cancelFlagPath = cancelFlagFile.absolutePath,
                        callback = callback
                    )
                }

                if (nativeResult.cancelled || cancelFlagFile.exists()) {
                    return@withContext SingleBackupOutcome(cancelled = true)
                }
                if (!nativeResult.ok) {
                    return@withContext SingleBackupOutcome(
                        error = nativeResult.error ?: "打包归档失败"
                    )
                }
                finalArchivePath = nativeResult.archivePath.ifBlank { outputFile.absolutePath }
                finalSize = if (nativeResult.archiveSize > 0L) nativeResult.archiveSize else outputFile.length()
                blake3Hash = nativeResult.blake3
                finalEncrypted = nativeResult.encrypted || encrypted
            }

            // 若在落盘瞬间收到取消信号，放弃提交归档并立即回滚清理残余文件，不再执行 SAF/FTP 同步。
            if (cancelFlagFile.exists()) {
                return@withContext SingleBackupOutcome(cancelled = true)
            }

            // 打包已落盘：立即触发下一应用并发预热，并直接提交记录（零睡眠等待动画）
            onPackingComplete?.invoke()

            val finalBytesSnapshot = lastTotalBytes.get()
            emit(
                stage = BackupStage.SLICING,
                chunkIndex = totalChunks,
                progressFraction = 1f,
                bytesProcessed = finalBytesSnapshot,
                totalBytes = finalBytesSnapshot,
                speedBytesPerSec = lastSpeed.get(),
                statusMessage = "已完成归档写入 · $displayTag"
            )

            // 若开启备份后自动上传 FTP，使用纯 Rust FTP 客户端静默镜像上传（网络异常不影响本地归档成功）
            val ftp = settings.ftpConfig
            if (ftp.autoUploadAfterBackup && ftp.host.isNotBlank() && outputFile.exists() && !cancelFlagFile.exists()) {
                runCatching {
                    nativeEngine.ftpUpload(
                        host = ftp.host,
                        port = ftp.port,
                        username = ftp.username,
                        password = ftp.password,
                        remoteDir = ftp.remoteDir,
                        localFilePath = outputFile.absolutePath,
                        remoteFileName = outputFile.name,
                        cancelFlagPath = cancelFlagFile.absolutePath,
                        callback = object : BackupProgressCallback {
                            override fun onProgress(
                                chunkIndex: Int,
                                totalChunks: Int,
                                bytesProcessed: Long,
                                totalBytes: Long,
                                speedBytesPerSec: Long
                            ) = Unit
                        }
                    )
                }
            }

            if (cancelFlagFile.exists()) {
                return@withContext SingleBackupOutcome(cancelled = true)
            }

            val record = ArchiveRecord(
                id = "u${app.userId}_${app.packageName}_$createdAt",
                packageName = app.packageName,
                appName = app.appName,
                versionName = app.versionName,
                backupMode = settings.mode,
                archivePath = finalArchivePath,
                archiveSizeBytes = finalSize,
                blake3Hash = blake3Hash,
                encrypted = finalEncrypted,
                createdAtEpochMs = createdAt,
                compressionLevel = settings.compressionLevel,
                verifiedState = VerifyState.UNKNOWN,
                userId = app.userId,
                userLabel = app.userLabel,
                isSystemApp = app.isSystemApp,
                includesPrivateData = prepared.includesPrivateData || prepared.includesDeviceEncryptedData,
                preservesLoginMeta = prepared.preservesLoginMeta,
                sessionId = sessionId,
                sessionLabel = sessionLabel,
                iconPixelGrid = app.iconPixelGrid,
                includesApk = includesApk,
                isIncremental = isIncrementalArchive,
                parentArchiveId = parentArchiveId,
                indexPath = savedIndexPath,
                skippedFilesCount = skippedFilesCount,
                isCdcSnapshot = isCdcSnapshot
            )
            // 镜像失败或中断时本地文件仍是完整副本，不能进入半成品清理分支。
            val mirrorTree = settings.backupDirTreeUri?.takeIf { !rootDirectOutput && it.isNotBlank() }
            committed = mirrorTree != null
            val failure = registerWithMirror(record, mirrorTree, cancelFlagFile)
            committed = true
            if (failure != null) return@withContext failure

            SingleBackupOutcome(
                record = record,
                sourceBytesProcessed = finalBytesSnapshot.coerceAtLeast(scopeEstimateBytes)
            )
        } catch (cancelled: CancellationException) {
            if (cancelFlagFile.exists()) SingleBackupOutcome(cancelled = true) else throw cancelled
        } catch (error: Exception) {
            SingleBackupOutcome(error = error.message ?: "备份过程中出现未知错误")
        } finally {
            if (cdcLocked) cdcMutex.unlock()
            // 未成功提交到仓库索引时（包含用户取消或 Root CLI 失败/未完成 chown），兜底清理半成品。
            if (!committed) {
                reservedOutputFile?.let { out ->
                    deleteUncommittedFile(File("${out.absolutePath}.tmp"), allowRootFallback = usedRootDirectCli)
                    deleteUncommittedFile(out, allowRootFallback = usedRootDirectCli)
                }
                pendingIndexFile?.let { idx ->
                    deleteUncommittedFile(File("${idx.absolutePath}.tmp"), allowRootFallback = usedRootDirectCli)
                    deleteUncommittedFile(idx, allowRootFallback = usedRootDirectCli)
                }
            }
            releaseOutputFileReservation(reservedOutputFile)
            staging?.cleanup()
        }
    }

    /**
     * 将单项扩展数据（联系人/短信/通话记录/Wi-Fi/桌面布局/相册照片/相册视频）作为一等归档项接入统一 Rust 打包流水线。
     *
     * 在 IO 协程持有共享访问权，保护增量基线和分块，并独立选择数据来源和写入进程。普通扩展项先导出到私有缓存，Root 外置目录由 CLI 写入，
     * 避免普通 JNI 误用仅授予 SAF 的目录权限。CLI 缺失且目录不可写时提前报错，取消和失败均清理本次暂存。
     * 针对相册照片与相册视频提供双轨优化：
     * - **Root 模式**：当 `libcratebackup_cli.so` 可用时，调用 [ExtendedDataBackupService.prepareRootDirectMediaPlan]
     *   仅生成轻量 `gallery_manifest.json`，再经 [runDirectRootCliBackup] 以 `uid=0` 零暂存直读压缩所选目录，
     *   通过 `includeExtensions` 与 `excludeDirs` 过滤文件并实时流式上报 `chunkIndex (1..64)`、字节数与速率；
     * - **非 Root 模式**（或降级链路）：通过 [ExtendedExportProgressCallback] 在媒体导出阶段实时节流上报
     *   `bytesProcessed`、`totalBytes`、`speedBytesPerSec` 与分片 `1..32`，随后在 Rust 归档阶段平滑推进至 `33..64`。
     *
     * @param type 目标扩展数据类型。
     * @param index 当前项在整批任务（应用 + 扩展数据）中的 1-based 序号。
     * @param totalItems 整批待备份总项数。
     * @param settings 当前全局备份配置。
     * @param effectivePassphrase 本次生效的加密口令（严禁写日志）。
     * @param cancelFlagFile 取消标志文件。
     * @param completedKeys 已完成项键集合快照。
     * @param failedKeys 已失败项键及原因映射快照。
     * @param sessionId 本次批量备份共享的批次 ID。
     * @param sessionLabel 本次批量备份的中文可读标题。
     * @param iconPixelGrid 可选本次扩展数据归档写入的 4×4 像素色阵；为空时自动回落至该类型的专属默认配色网格。
     * @param onStateUpdate 状态更新回调。
     * @return 单项打包结果封装 [SingleBackupOutcome]。
     */
    suspend fun backupExtendedDataItem(
        type: ExtendedDataType,
        index: Int,
        totalItems: Int,
        settings: BackupSettings,
        effectivePassphrase: String?,
        cancelFlagFile: File,
        completedKeys: Set<String>,
        failedKeys: Map<String, String>,
        sessionId: String,
        sessionLabel: String,
        iconPixelGrid: List<Int> = ExtendedAnimationVisualProvider.defaultPixelGrid(type),
        onStateUpdate: (ActiveBackupState) -> Unit
    ): SingleBackupOutcome = ArchiveOperationGate.shared withContext@{
        if (settings.encryptionEnabled && effectivePassphrase.isNullOrEmpty()) {
            return@withContext SingleBackupOutcome(error = "加密口令不可用，已停止备份")
        }
        val service = extendedDataBackupService
            ?: return@withContext SingleBackupOutcome(error = "扩展数据备份服务未初始化")

        val outputDir = ensureDirExists(File(settings.backupDirPath))
        val stagingRoot = createUniqueStagingDir("stage_ext_${type.name.lowercase()}")
        var reservedOutputFile: File? = null
        var pendingIndexFile: File? = null
        var usedRootDirectCli = false
        var committed = false
        var cdcLocked = false

        val resolvedPixelGrid = iconPixelGrid.takeIf { it.size == 16 }
            ?: ExtendedAnimationVisualProvider.defaultPixelGrid(type)
        val syntheticPkg = "ext.${type.name.lowercase()}"
        val syntheticApp = AppItem(
            packageName = syntheticPkg,
            appName = type.label,
            versionName = "扩展数据",
            versionCode = 1L,
            apkPaths = emptyList(),
            estimatedSizeBytes = 0L,
            isSystemApp = false,
            iconPixelGrid = resolvedPixelGrid,
            accentColors = ExtendedAnimationVisualProvider.defaultAccentColors(type)
        )
        val totalChunks = DEFAULT_TOTAL_CHUNKS

        fun emit(
            stage: BackupStage,
            chunkIndex: Int,
            bytesProcessed: Long,
            totalBytes: Long,
            speedBytesPerSec: Long,
            statusMessage: String
        ) {
            onStateUpdate(
                ActiveBackupState(
                    isRunning = true,
                    currentApp = syntheticApp,
                    currentIndex = index,
                    totalApps = totalItems,
                    stage = stage,
                    chunkIndex = chunkIndex.coerceIn(0, totalChunks),
                    totalChunks = totalChunks,
                    progressFraction = (chunkIndex.toFloat() / totalChunks.toFloat()).coerceIn(0f, 1f),
                    bytesProcessed = bytesProcessed,
                    totalBytes = totalBytes,
                    speedBytesPerSec = speedBytesPerSec,
                    statusMessage = statusMessage,
                    completedPackages = completedKeys,
                    failedPackages = failedKeys
                )
            )
        }

        try {
            if (cancelFlagFile.exists()) {
                return@withContext SingleBackupOutcome(cancelled = true)
            }

            val mediaKind = MediaKind.fromExtendedDataType(type)
            val rootDirectOutput = isRootDirectOutput(settings)
            val rootCliExec = if (settings.mode == BackupMode.ROOT) resolveRootCliExecutable() else null
            if (rootDirectOutput && rootCliExec == null && !outputDir.canWrite()) {
                return@withContext SingleBackupOutcome(error = "Root 打包工具不可用，无法写入当前备份目录")
            }

            var useRootDirectMediaCli = false
            var useSplitProgressRange = false
            var sourcePaths: List<String> = emptyList()
            var archiveEntries: List<String> = emptyList()
            var includeExtensions: List<String> = emptyList()
            var excludeDirs: List<String> = emptyList()
            var lastTotalBytes = 1L
            var lastSpeed = 0L

            if (mediaKind != null && rootCliExec != null) {
                emit(
                    stage = BackupStage.SCANNING,
                    chunkIndex = 1,
                    bytesProcessed = 0L,
                    totalBytes = 1L,
                    speedBytesPerSec = 0L,
                    statusMessage = "正在扫描 ${type.label} 目录（零暂存直读）..."
                )
                val directPlan = service.prepareRootDirectMediaPlan(
                    kind = mediaKind,
                    stagingRoot = stagingRoot
                )
                if (cancelFlagFile.exists()) return@withContext SingleBackupOutcome(cancelled = true)
                if (directPlan.success && directPlan.sourcePaths.isNotEmpty()) {
                    useRootDirectMediaCli = true
                    sourcePaths = directPlan.sourcePaths
                    archiveEntries = directPlan.archiveEntries
                    includeExtensions = directPlan.includeExtensions
                    excludeDirs = directPlan.excludeDirs
                    lastTotalBytes = directPlan.estimatedTotalBytes.coerceAtLeast(1L)
                    emit(
                        stage = BackupStage.SLICING,
                        chunkIndex = 1,
                        bytesProcessed = 0L,
                        totalBytes = lastTotalBytes,
                        speedBytesPerSec = 0L,
                        statusMessage = "正在直读打包 ${type.label}..."
                    )
                } else if (!directPlan.recoverableFallback) {
                    return@withContext SingleBackupOutcome(
                        error = directPlan.errorMessage ?: "已勾选的${type.label}文件夹中没有可备份文件"
                    )
                }
            }

            if (!useRootDirectMediaCli) {
                emit(
                    stage = BackupStage.SCANNING,
                    chunkIndex = 1,
                    bytesProcessed = 0L,
                    totalBytes = 1L,
                    speedBytesPerSec = 0L,
                    statusMessage = "正在导出 ${type.label}..."
                )

                val exportProgressCallback = if (type.isMediaType) {
                    useSplitProgressRange = true
                    ExtendedExportProgressCallback { bytesProcessed, totalBytes, speedBytesPerSec, processedFiles, totalFiles ->
                        val safeTotal = totalBytes.coerceAtLeast(bytesProcessed).coerceAtLeast(1L)
                        val ratio = (bytesProcessed.toFloat() / safeTotal.toFloat()).coerceIn(0f, 1f)
                        val exportChunk = (1 + (ratio * 31f).toInt()).coerceIn(1, 32)
                        lastTotalBytes = safeTotal
                        lastSpeed = speedBytesPerSec
                        emit(
                            stage = BackupStage.SLICING,
                            chunkIndex = exportChunk,
                            bytesProcessed = bytesProcessed,
                            totalBytes = safeTotal,
                            speedBytesPerSec = speedBytesPerSec,
                            statusMessage = if (totalFiles > 0) {
                                "正在导出 ${type.label} ($processedFiles/$totalFiles)..."
                            } else {
                                "正在导出 ${type.label}..."
                            }
                        )
                    }
                } else {
                    null
                }

                val exportRes = service.backupSingle(
                    type = type,
                    backupDirPath = stagingRoot.absolutePath,
                    onProgress = exportProgressCallback
                ) { cancelFlagFile.exists() }
                if (cancelFlagFile.exists()) return@withContext SingleBackupOutcome(cancelled = true)
                if (!exportRes.success) {
                    return@withContext SingleBackupOutcome(error = exportRes.message)
                }

                val extendedDir = File(stagingRoot, "extended")
                if (!extendedDir.exists() || extendedDir.listFiles().isNullOrEmpty()) {
                    return@withContext SingleBackupOutcome(error = "${type.label}导出目录为空")
                }

                sourcePaths = listOf(extendedDir.absolutePath)
                archiveEntries = listOf("extended")
                lastTotalBytes = extendedDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }.coerceAtLeast(1L)
            }

            val createdAt = nextMonotonicTimestampMs()
            val encrypted = settings.encryptionEnabled && !effectivePassphrase.isNullOrEmpty()
            val manifest = ArchiveManifest(
                packageName = syntheticPkg,
                appName = type.label,
                versionName = "扩展数据",
                versionCode = 1L,
                backupMode = settings.mode,
                compressionLevel = settings.compressionLevel,
                encrypted = encrypted,
                createdAtEpochMs = createdAt,
                apkEntryNames = emptyList(),
                includesPrivateData = true,
                includesApk = false,
                userId = 0,
                userLabel = "扩展数据",
                sessionId = sessionId,
                sessionLabel = sessionLabel
            )

            val fileName = buildArchiveFileName(0, syntheticPkg, "ext", createdAt)
            val outputFile = reserveUniqueOutputFile(outputDir, fileName).also { reservedOutputFile = it }

            val callback = object : BackupProgressCallback {
                override fun onProgress(
                    chunkIndex: Int,
                    totalChunks: Int,
                    bytesProcessed: Long,
                    totalBytes: Long,
                    speedBytesPerSec: Long
                ) {
                    val safeTotal = totalChunks.coerceAtLeast(1)
                    val clampedRaw = chunkIndex.coerceIn(0, safeTotal)
                    val mappedChunk = if (useSplitProgressRange) {
                        val half = (safeTotal / 2).coerceAtLeast(1)
                        val scaled = half + ((clampedRaw.toLong() * (safeTotal - half)) / safeTotal.toLong()).toInt()
                        scaled.coerceIn(half + 1, safeTotal)
                    } else {
                        clampedRaw.coerceIn(1, safeTotal)
                    }
                    lastTotalBytes = totalBytes.coerceAtLeast(bytesProcessed).coerceAtLeast(1L)
                    lastSpeed = speedBytesPerSec
                    emit(
                        stage = BackupStage.SLICING,
                        chunkIndex = mappedChunk,
                        bytesProcessed = bytesProcessed,
                        totalBytes = lastTotalBytes,
                        speedBytesPerSec = speedBytesPerSec,
                        statusMessage = "正在打包 ${type.label} ($mappedChunk/$safeTotal)..."
                    )
                }
            }

            var finalArchivePath: String
            var finalSize: Long
            var blake3Hash: String
            var finalEncrypted: Boolean
            var isIncrementalArchive = false
            var parentArchiveId: String? = null
            var savedIndexPath: String? = null
            var skippedFilesCount = 0
            var isCdcSnapshot = false

            // 媒体直读失败后即使改为暂存导出，也必须保留目标卷所需的写入权限。
            val activeRootCli = selectExtendedBackupCli(rootCliExec, rootDirectOutput, useRootDirectMediaCli)
            val callerUid = if (activeRootCli != null) runCatching { Process.myUid() }.getOrDefault(0) else 0

            if (settings.cdcDedupeEnabled && !encrypted) {
                cdcMutex.lock()
                cdcLocked = true
                val vaultDir = ensureDirExists(File(outputDir, CDC_VAULT_DIR_NAME))
                val cdcRes = if (activeRootCli != null) {
                    usedRootDirectCli = true
                    val rawJson = runDirectRootCliBackup(
                        cliExecutable = activeRootCli,
                        stagingRoot = stagingRoot,
                        mode = "cdc",
                        manifestJson = manifest.toJsonString(),
                        sourcePaths = sourcePaths,
                        archiveEntries = archiveEntries,
                        outputPath = "",
                        vaultDir = vaultDir.absolutePath,
                        baseIndexPath = null,
                        newIndexPath = "",
                        compressionLevel = settings.compressionLevel.zstdLevel,
                        passphrase = null,
                        cancelFlagFile = cancelFlagFile,
                        chownTargets = listOf(vaultDir.absolutePath),
                        callerUid = callerUid,
                        callback = callback,
                        includeExtensions = includeExtensions,
                        excludeDirs = excludeDirs
                    )
                    if (rawJson == null) {
                        return@withContext if (cancelFlagFile.exists()) {
                            SingleBackupOutcome(cancelled = true)
                        } else {
                            SingleBackupOutcome(error = "Root 原生去重打包进程未返回结果")
                        }
                    }
                    RustJsonResultParser.parseCdcSnapshot(rawJson)
                } else {
                    nativeEngine.cdcCreateSnapshot(
                        vaultDir = vaultDir.absolutePath,
                        manifestJson = manifest.toJsonString(),
                        sourcePaths = sourcePaths,
                        archiveEntries = archiveEntries,
                        compressionLevel = settings.compressionLevel.zstdLevel,
                        cancelFlagPath = cancelFlagFile.absolutePath,
                        callback = callback
                    )
                }
                if (cdcRes.cancelled || cancelFlagFile.exists()) return@withContext SingleBackupOutcome(cancelled = true)
                if (!cdcRes.ok) return@withContext SingleBackupOutcome(error = cdcRes.error ?: "创建去重快照失败")
                finalArchivePath = cdcRes.snapshotPath
                finalSize = cdcRes.newChunkBytes.coerceAtLeast(File(cdcRes.snapshotPath).length())
                blake3Hash = cdcRes.snapshotBlake3.ifBlank { cdcRes.snapshotId }
                finalEncrypted = false
                isCdcSnapshot = true
            } else if (settings.incrementalEnabled) {
                val existing = catalogStore.loadRecords(pruneMissing = true)
                val baseArchive = existing.firstOrNull { rec ->
                    rec.isExtendedData &&
                        rec.extendedDataType == type &&
                        rec.encrypted == encrypted &&
                        !rec.isCdcSnapshot && File(rec.archivePath).parentFile == outputDir &&
                        !rec.indexPath.isNullOrBlank() &&
                        (File(rec.indexPath).exists() ||
                            RootStoragePathResolver.isRootManagedPath(rec.indexPath))
                }
                val indexOutputFile = File(outputDir, "${outputFile.nameWithoutExtension}.index.json")
                    .also { pendingIndexFile = it }
                val incRes = if (activeRootCli != null) {
                    usedRootDirectCli = true
                    val rawJson = runDirectRootCliBackup(
                        cliExecutable = activeRootCli,
                        stagingRoot = stagingRoot,
                        mode = "incremental",
                        manifestJson = manifest.toJsonString(),
                        sourcePaths = sourcePaths,
                        archiveEntries = archiveEntries,
                        outputPath = outputFile.absolutePath,
                        vaultDir = "",
                        baseIndexPath = baseArchive?.indexPath,
                        newIndexPath = indexOutputFile.absolutePath,
                        compressionLevel = settings.compressionLevel.zstdLevel,
                        passphrase = if (encrypted) effectivePassphrase else null,
                        cancelFlagFile = cancelFlagFile,
                        chownTargets = listOf(outputFile.absolutePath, indexOutputFile.absolutePath),
                        callerUid = callerUid,
                        callback = callback,
                        includeExtensions = includeExtensions,
                        excludeDirs = excludeDirs
                    )
                    if (rawJson == null) {
                        return@withContext if (cancelFlagFile.exists()) {
                            SingleBackupOutcome(cancelled = true)
                        } else {
                            SingleBackupOutcome(error = "Root 原生增量打包进程未返回结果")
                        }
                    }
                    RustJsonResultParser.parseIncrementalBackup(rawJson)
                } else {
                    nativeEngine.createIncrementalBackup(
                        manifestJson = manifest.toJsonString(),
                        sourcePaths = sourcePaths,
                        archiveEntries = archiveEntries,
                        baseIndexPath = baseArchive?.indexPath,
                        outputPath = outputFile.absolutePath,
                        indexOutputPath = indexOutputFile.absolutePath,
                        compressionLevel = settings.compressionLevel.zstdLevel,
                        passphrase = if (encrypted) effectivePassphrase else null,
                        cancelFlagPath = cancelFlagFile.absolutePath,
                        callback = callback
                    )
                }
                if (incRes.cancelled || cancelFlagFile.exists()) return@withContext SingleBackupOutcome(cancelled = true)
                if (!incRes.ok) return@withContext SingleBackupOutcome(error = incRes.error ?: "增量打包失败")
                finalArchivePath = incRes.archivePath.ifBlank { outputFile.absolutePath }
                finalSize = if (incRes.archiveSize > 0L) incRes.archiveSize else outputFile.length()
                blake3Hash = incRes.blake3
                finalEncrypted = incRes.encrypted || encrypted
                isIncrementalArchive = incRes.isIncremental
                parentArchiveId = if (incRes.isIncremental) baseArchive?.id else null
                // 共享存储上的索引可能仅对刚完成写入的 Root 进程可见，下一次增量仍由它读取。
                savedIndexPath = indexOutputFile.absolutePath.takeIf {
                    (activeRootCli != null && rootDirectOutput) || indexOutputFile.exists()
                }
                skippedFilesCount = incRes.skippedFiles
            } else {
                val nativeRes = if (activeRootCli != null) {
                    usedRootDirectCli = true
                    val rawJson = runDirectRootCliBackup(
                        cliExecutable = activeRootCli,
                        stagingRoot = stagingRoot,
                        mode = "full",
                        manifestJson = manifest.toJsonString(),
                        sourcePaths = sourcePaths,
                        archiveEntries = archiveEntries,
                        outputPath = outputFile.absolutePath,
                        vaultDir = "",
                        baseIndexPath = null,
                        newIndexPath = "",
                        compressionLevel = settings.compressionLevel.zstdLevel,
                        passphrase = if (encrypted) effectivePassphrase else null,
                        cancelFlagFile = cancelFlagFile,
                        chownTargets = listOf(outputFile.absolutePath),
                        callerUid = callerUid,
                        callback = callback,
                        includeExtensions = includeExtensions,
                        excludeDirs = excludeDirs
                    )
                    if (rawJson == null) {
                        return@withContext if (cancelFlagFile.exists()) {
                            SingleBackupOutcome(cancelled = true)
                        } else {
                            SingleBackupOutcome(error = "Root 原生打包进程未返回结果")
                        }
                    }
                    RustJsonResultParser.parseCreateBackup(rawJson)
                } else {
                    nativeEngine.createBackup(
                        manifestJson = manifest.toJsonString(),
                        sourcePaths = sourcePaths,
                        archiveEntries = archiveEntries,
                        outputPath = outputFile.absolutePath,
                        compressionLevel = settings.compressionLevel.zstdLevel,
                        passphrase = if (encrypted) effectivePassphrase else null,
                        cancelFlagPath = cancelFlagFile.absolutePath,
                        callback = callback
                    )
                }
                if (nativeRes.cancelled || cancelFlagFile.exists()) return@withContext SingleBackupOutcome(cancelled = true)
                if (!nativeRes.ok) return@withContext SingleBackupOutcome(error = nativeRes.error ?: "打包归档失败")
                finalArchivePath = nativeRes.archivePath.ifBlank { outputFile.absolutePath }
                finalSize = if (nativeRes.archiveSize > 0L) nativeRes.archiveSize else outputFile.length()
                blake3Hash = nativeRes.blake3
                finalEncrypted = nativeRes.encrypted || encrypted
            }

            if (cancelFlagFile.exists()) {
                return@withContext SingleBackupOutcome(cancelled = true)
            }

            emit(
                stage = BackupStage.SLICING,
                chunkIndex = totalChunks,
                bytesProcessed = lastTotalBytes,
                totalBytes = lastTotalBytes,
                speedBytesPerSec = lastSpeed,
                statusMessage = "已完成归档写入 · ${type.label}"
            )

            val ftp = settings.ftpConfig
            if (ftp.autoUploadAfterBackup && ftp.host.isNotBlank() && outputFile.exists() && !cancelFlagFile.exists()) {
                runCatching {
                    nativeEngine.ftpUpload(
                        host = ftp.host,
                        port = ftp.port,
                        username = ftp.username,
                        password = ftp.password,
                        remoteDir = ftp.remoteDir,
                        localFilePath = outputFile.absolutePath,
                        remoteFileName = outputFile.name,
                        cancelFlagPath = cancelFlagFile.absolutePath,
                        callback = object : BackupProgressCallback {
                            override fun onProgress(
                                chunkIndex: Int,
                                totalChunks: Int,
                                bytesProcessed: Long,
                                totalBytes: Long,
                                speedBytesPerSec: Long
                            ) = Unit
                        }
                    )
                }
            }

            if (cancelFlagFile.exists()) {
                return@withContext SingleBackupOutcome(cancelled = true)
            }

            val record = ArchiveRecord(
                id = "ext_${type.name.lowercase()}_$createdAt",
                packageName = syntheticPkg,
                appName = type.label,
                versionName = "扩展数据",
                backupMode = settings.mode,
                archivePath = finalArchivePath,
                archiveSizeBytes = finalSize,
                blake3Hash = blake3Hash,
                encrypted = finalEncrypted,
                createdAtEpochMs = createdAt,
                compressionLevel = settings.compressionLevel,
                verifiedState = VerifyState.UNKNOWN,
                userId = 0,
                userLabel = "扩展数据",
                isSystemApp = false,
                includesPrivateData = true,
                preservesLoginMeta = false,
                sessionId = sessionId,
                sessionLabel = sessionLabel,
                iconPixelGrid = resolvedPixelGrid,
                includesApk = false,
                isIncremental = isIncrementalArchive,
                parentArchiveId = parentArchiveId,
                indexPath = savedIndexPath,
                skippedFilesCount = skippedFilesCount,
                isCdcSnapshot = isCdcSnapshot,
                isExtendedData = true,
                extendedDataType = type
            )
            // 镜像失败或中断时本地文件仍是完整副本，不能进入半成品清理分支。
            val mirrorTree = settings.backupDirTreeUri?.takeIf { !rootDirectOutput && it.isNotBlank() }
            committed = mirrorTree != null
            val failure = registerWithMirror(record, mirrorTree, cancelFlagFile)
            committed = true
            if (failure != null) return@withContext failure

            SingleBackupOutcome(
                record = record,
                sourceBytesProcessed = lastTotalBytes
            )
        } catch (cancelled: CancellationException) {
            if (cancelFlagFile.exists()) SingleBackupOutcome(cancelled = true) else throw cancelled
        } catch (error: Exception) {
            SingleBackupOutcome(error = error.message ?: "${type.label}打包失败")
        } finally {
            if (cdcLocked) cdcMutex.unlock()
            // 未提交前取消或失败时，兜底清理残余 .tmp、未完成归档与索引文件（含 root 属主文件）。
            if (!committed) {
                reservedOutputFile?.let { out ->
                    deleteUncommittedFile(File("${out.absolutePath}.tmp"), allowRootFallback = usedRootDirectCli)
                    deleteUncommittedFile(out, allowRootFallback = usedRootDirectCli)
                }
                pendingIndexFile?.let { idx ->
                    deleteUncommittedFile(File("${idx.absolutePath}.tmp"), allowRootFallback = usedRootDirectCli)
                    deleteUncommittedFile(idx, allowRootFallback = usedRootDirectCli)
                }
            }
            releaseOutputFileReservation(reservedOutputFile)
            runCatching { stagingRoot.deleteRecursively() }
        }
    }

    /**
     * 在 IO 协程完成可选镜像后登记归档。生成摘要只提供后续比对基准，不能替代实际校验。
     *
     * @param record 已写完且尚未校验的本地记录。
     * @param tree 非空表示必须镜像，直写目标卷时为空。
     * @param cancelFlagFile 用户取消标记，镜像中断仍在不可取消区登记并锁定本地副本。
     * @return 无失败时为空，镜像失败不向调度器返回成功记录，禁止触发保留策略清理。
     */
    private suspend fun registerWithMirror(
        record: ArchiveRecord,
        tree: String?,
        cancelFlagFile: File
    ): SingleBackupOutcome? {
        if (tree == null) {
            catalogStore.upsertRecord(record)
            return null
        }
        var mirrored = false
        try {
            // CDC 快照不是独立归档，单独复制 JSON 会产生不可恢复的镜像。
            mirrored = !record.isCdcSnapshot && !cancelFlagFile.exists() &&
                safMirrorHelper?.mirrorArchiveToTree(File(record.archivePath), tree) { cancelFlagFile.exists() } == true
        } finally {
            withContext(NonCancellable) {
                catalogStore.upsertRecord(if (mirrored) record else record.copy(isLocked = true))
            }
        }
        return when {
            cancelFlagFile.exists() -> SingleBackupOutcome(cancelled = true)
            mirrored -> null
            record.isCdcSnapshot -> SingleBackupOutcome(
                error = "SAF 无法单独镜像去重快照，已保留并锁定本地副本，请改用 Root 直写目录"
            )
            else -> SingleBackupOutcome(error = "SAF 镜像失败，已保留并锁定本地副本，请检查目录授权和剩余空间")
        }
    }

    /**
     * 在 IO 协程持有共享访问权，只读校验普通归档或 CDC 快照。选定的 Root 目录优先直读，普通归档可回退到
     * JNI，CDC 必须使用分块校验。读取和认证失败记为未确认，避免标记为内容损坏。
     *
     * @param archive 本次校验的索引记录。
     * @param passphrase 可选解密口令，仅通过应用私有请求文件或 JNI 传递。
     * @param settings 当前模式和选定目录，缺失时不请求 Root。
     * @param persistResult 默认为单项落库，批量校验传入 false 时仅返回结果，由调用方统一写入。
     * @param onProgress 在工作线程回传已读字节与总量。
     * @return 终态和脱敏提示，协程取消时向上抛出并清理暂存。
     */
    suspend fun verifyArchive(
        archive: ArchiveRecord,
        passphrase: String?,
        settings: BackupSettings? = null,
        persistResult: Boolean = true,
        onProgress: (bytesProcessed: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): VerifyOutcome = ArchiveOperationGate.shared withContext@{
        val source = File(archive.archivePath)
        val cdc = archive.isCdcSnapshot
        val directory = if (cdc) resolveCdcVaultDir(archive.archivePath)?.parentFile else source.parentFile
        val asRoot = settings != null && settings.mode == BackupMode.ROOT &&
            directory == File(settings.backupDirPath) &&
            (if (cdc) {
                canReadCdcAsRoot(source)
            } else {
                isRootDirectOutput(settings) && RootStoragePathResolver.isRootManagedPath(archive.archivePath)
            })
        val expected = archive.blake3Hash.takeIf { it.isNotBlank() }
        val temporaryRoot = File(workCacheDir, "verify_root_${System.nanoTime()}")
        try {
            // 仅对本应用可读文件或已验证的 Root 仓库启动 CLI，避免非 Root 调用触碰未授权路径。
            val cli = resolveRootCliExecutable()
            val direct = cli?.let {
                if (asRoot || (source.isFile && source.canRead())) {
                    verifyWithCli(it, source, expected, passphrase, cdc, asRoot, false, onProgress)
                } else null
            }
            // 快照是 JSON，旧索引还可能仅保存快照 ID，必须交给专用分块校验器。
            val result = if (direct != null || cdc) direct else {
                val file = materializeRootArchive(source.absolutePath, temporaryRoot, asRoot)
                if (!file.isFile || !file.canRead()) null else nativeEngine.verifyArchive(
                    archivePath = file.absolutePath,
                    expectedBlake3 = expected,
                    passphrase = passphrase,
                    callback = object : BackupProgressCallback {
                        /** 在原生回调线程仅转发字节进度，不阻塞或持有索引锁。 */
                        override fun onProgress(
                            chunkIndex: Int,
                            totalChunks: Int,
                            bytesProcessed: Long,
                            totalBytes: Long,
                            speedBytesPerSec: Long
                        ) = onProgress(bytesProcessed, totalBytes)
                    }
                )
            }
            val outcome = verificationOutcome(result, cdc)
            if (persistResult) catalogStore.updateVerifyState(archive.id, outcome.verifyState)
            outcome
        } finally {
            temporaryRoot.deleteRecursively()
        }
    }

    /**
     * 在调用方 IO 协程中创建独占 UTF-8 请求，子进程结束或取消后立即删除，不把口令写入命令行。
     *
     * @param cli 已校验可执行性的随包工具。
     * @param file 待检文件，特权路径已由调用方检查。
     * @param expected 预期摘要或旧索引中的快照 ID，首次导入为空。
     * @param passphrase 可选口令，未加密的快照不传递。
     * @param cdc 是否按去重快照校验。
     * @param asRoot 是否使用 Root 访问所选目录。
     * @param includeManifest 仅首次导入需要读取清单。
     * @param onProgress 管道读取线程上的字节进度回调。
     * @return 结构化结果，子进程未返回结果时为 null。
     */
    private suspend fun verifyWithCli(
        cli: File,
        file: File,
        expected: String?,
        passphrase: String?,
        cdc: Boolean,
        asRoot: Boolean,
        includeManifest: Boolean,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): NativeVerifyArchiveResult? {
        val request = File.createTempFile("verify_", ".json", ensureDirExists(workCacheDir))
        try {
            val payload = JSONObject().apply {
                put("archivePath", file.absolutePath)
                put("expected", expected)
                put("cdc", cdc)
                put("includeManifest", includeManifest)
                if (!cdc && !passphrase.isNullOrEmpty()) put("passphrase", passphrase)
            }
            request.writeText(payload.toString(), Charsets.UTF_8)
            return rootShellHelper.runArchiveVerifyCli(cli, request, asRoot, onProgress)
                ?.let(RustJsonResultParser::parseVerifyArchive)
        } finally {
            request.delete()
        }
    }

    private suspend fun verifyCdcForRestore(
        snapshot: File,
        expected: String?,
        asRoot: Boolean,
        cancelFlag: File,
        progress: (Long, Long) -> Unit
    ): NativeVerifyArchiveResult? = kotlinx.coroutines.coroutineScope {
        val cli = resolveRootCliExecutable() ?: return@coroutineScope null
        val task = async(Dispatchers.IO) {
            verifyWithCli(cli, snapshot, expected, null, true, asRoot, false, progress)
        }
        while (!task.isCompleted) {
            if (cancelFlag.exists()) {
                task.cancel()
                return@coroutineScope null
            }
            kotlinx.coroutines.delay(150L)
        }
        task.await()
    }

    /**
     * 只允许从唯一的完整基线按父子关系恢复，同一链不得跨包、跨用户或混用去重快照。
     * @param target 待恢复记录。
     * @return IO 协程内读取索引得到的有序链，循环、缺项、冲突、重复路径均返回空列表。
     */
    private suspend fun restoreDependencies(target: ArchiveRecord): List<ArchiveRecord> {
        if (!target.isIncremental) {
            return if (target.parentArchiveId.isNullOrBlank()) listOf(target) else emptyList()
        }
        val records = catalogStore.loadRecords(pruneMissing = false)
        val chain = resolveIncrementalChain(target, records)
        val counts = records.groupingBy { it.id }.eachCount()
        val paths = HashSet<String>()
        if (chain.size < 2) return emptyList()
        for ((index, record) in chain.withIndex()) {
            if (record.id.isBlank() || counts[record.id] != 1 || !paths.add(record.archivePath) ||
                record.isCdcSnapshot || record.userId != target.userId || record.packageName != target.packageName ||
                record.encrypted != target.encrypted || record.isExtendedData != target.isExtendedData ||
                record.extendedDataType != target.extendedDataType || record.isIncremental != (index > 0) ||
                (if (index == 0) !record.parentArchiveId.isNullOrBlank() else record.parentArchiveId != chain[index - 1].id)
            ) return emptyList()
        }
        val latest = records.single { it.id == target.id }
        if (latest.archivePath != target.archivePath || latest.parentArchiveId != target.parentArchiveId ||
            latest.blake3Hash != target.blake3Hash || !latest.isIncremental
        ) return emptyList()
        return chain
    }

    /**
     * 防止单独导入的差异包被当作全量数据写回。旧全量包无增量描述，首个基线的依赖为空。
     * @param directory 本次解包目录。
     * @return IO 线程按 UTF-8 流式跳过大索引，只接受无父归档的独立包，格式异常交给恢复入口停止操作。
     */
    private fun isStandaloneArchive(directory: File): Boolean {
        val delta = File(directory, "incremental_delta.json")
        if (!delta.exists()) return true
        if (!delta.isFile || delta.length() > 64L * 1024 * 1024) return false
        android.util.JsonReader(delta.bufferedReader(Charsets.UTF_8)).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) {
                if (reader.nextName() == "baseArchiveId" && reader.peek() != android.util.JsonToken.NULL) return false
                reader.skipValue()
            }
            reader.endObject()
            return reader.peek() == android.util.JsonToken.END_DOCUMENT
        }
    }

    /**
     * 校验归档清单与绑定到本次操作的目录记录是否一致，兼容旧版省略的创建时间。
     * @param record 已选定的依赖记录。
     * @param manifest 原生验证或实际解包得到的清单。
     * @return 身份与已知时间一致时为真，不访问磁盘。
     */
    private fun matchesRestoreRecord(record: ArchiveRecord, manifest: ArchiveManifest): Boolean =
        manifest.packageName == record.packageName && manifest.userId == record.userId &&
            (manifest.createdAtEpochMs <= 0L || record.createdAtEpochMs <= 0L ||
                manifest.createdAtEpochMs == record.createdAtEpochMs || record.id.startsWith("import_"))

    /**
     * 限制 CDC 特权读取范围。仓库必须位于受管挂载卷或本应用默认的私有备份目录。
     * @param snapshot 索引记录中的原始快照路径。
     * @return IO 线程核对路径后给出是否可使用 Root，拒绝穿越段和异常目录结构。
     */
    private fun canReadCdcAsRoot(snapshot: File): Boolean {
        val vault = resolveCdcVaultDir(snapshot.absolutePath) ?: return false
        // JVM Windows 会把以斜线开头的 Android 路径规范为根相对反斜线。
        // 这里按 Android 的 POSIX 语义检查，不用宿主系统的 File.isAbsolute() 判定。
        val posixPath = snapshot.path.replace('\\', '/')
        if (!posixPath.startsWith("/") || snapshot.parentFile?.name != "snapshots" ||
            !snapshot.name.matches(Regex("snap_[a-zA-Z0-9_-]+[.]json"))
        ) return false
        if (RootStoragePathResolver.isRootManagedPath(posixPath)) return true
        val appDir = workCacheDir.parentFile?.parentFile ?: return false
        return vault.parentFile == File(appDir, "files/CrateBackups") &&
            snapshot.canonicalFile == snapshot.absoluteFile
    }

    /**
     * 独占仓库直至本次恢复结束。在 IO 协程校验每层内容和身份，解包完成后再安装或切换应用数据。
     * 归档副本与解包目录相互隔离。失败或取消清理私有暂存，应用事务另行执行不可取消的回滚。
     *
     * @param archive 待还原的归档记录。
     * @param activeMode 当前选中的 Root、Shizuku 或免 Root 运行模式。
     * @param passphrase 可选解密口令（严禁输出到日志）。
     * @param externalCancelFlag 可选由批量还原任务共享的取消标志文件；为 `null` 时内部创建单次临时取消标记。
     * @param onExtendedMediaExtracted 可选回调：当扩展数据归档解压至临时目录后、尚未开始写入系统前触发，
     *   供上层在内存中零落盘采样模糊缩略图帧以驱动解包纸箱动画。
     * @param fileRestoreTarget 用户为本次文件归档选择的 SAF 目录，留空时使用原目录授权。
     * @param onProgress 还原进度回调（0f..1f 及实时文案）。
     * @return 还原结果与提示文案。
     */
    suspend fun restoreArchive(
        archive: ArchiveRecord,
        activeMode: BackupMode,
        passphrase: String?,
        externalCancelFlag: File? = null,
        onExtendedMediaExtracted: (suspend (File) -> Unit)? = null,
        fileRestoreTarget: Uri? = null,
        onProgress: (Float, String) -> Unit
    ): RestoreOutcome = ArchiveOperationGate.exclusive {
        restoreLocked(archive, activeMode, passphrase, externalCancelFlag, onExtendedMediaExtracted, fileRestoreTarget, onProgress)
    }

    /**
     * 让不同应用在同一次仓库独占期间并行校验、解包及切换各自的数据目录。
     * @param scheduler 负责取得仓库锁和等待所有子任务结束的批次调度器。
     * @param archives 按归档 ID 去重的队列。
     * @param activeMode 批次启动时选择的运行模式。
     * @param passphrase 本次解密口令，不落盘。
     * @param cancelFlag 提供给原生引擎和 Root 命令的共享取消文件，调用方负责在全部任务结束后删除。
     * @param stop 内存取消信号，避免文件写入前领取新任务。
     * @param fileRestoreTarget 用户指定的文件恢复目录，为空时使用原目录。
     * @param onMedia 仅在扩展数据解包后采样，失败降级为静态图标。
     * @param onProgress 从工作线程回传归档、进度和阶段。
     * @param onResult 从工作线程报告单项结果，回调须支持乱序与并发。
     * @return 用户取消后等待在途操作退出；单项异常隔离，父协程取消向上传播。
     */
    internal suspend fun restoreBatch(
        scheduler: RestoreBatchScheduler,
        archives: List<ArchiveRecord>,
        activeMode: BackupMode,
        passphrase: String?,
        cancelFlag: File,
        stop: kotlinx.coroutines.Deferred<Unit>,
        fileRestoreTarget: Uri?,
        onMedia: suspend (ArchiveRecord, File) -> Unit,
        onProgress: (ArchiveRecord, Float, String) -> Unit,
        onResult: (ArchiveRecord, RestoreOutcome) -> Unit
    ) = scheduler.execute(archives, stop) { archive ->
        if (stop.isCompleted || cancelFlag.exists()) return@execute
        onProgress(archive, 0f, "正在准备恢复")
        val result = try {
            restoreLocked(
                archive, activeMode, passphrase, cancelFlag,
                { directory -> onMedia(archive, directory) }, fileRestoreTarget
            ) { fraction, message -> onProgress(archive, fraction, message) }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            RestoreOutcome(false, "已取消还原")
        } catch (_: Exception) {
            RestoreOutcome(false, "还原失败，请检查归档、所选运行模式的授权与可用空间")
        }
        onResult(archive, result)
    }

    /** 仅约束系统包安装阶段，其他包的解包与数据恢复仍可继续。单批独占仓库，锁不跨批次竞争。 */
    private val installerMutex = Mutex()

    /**
     * 在调用方已取得的仓库独占权内执行单项恢复，使用独立暂存目录并按包名调度避免同包同时写入。
     * @param archive 待恢复归档。
     * @param activeMode 当前运行模式。
     * @param passphrase 可选解密口令。
     * @param externalCancelFlag 共享取消文件，空时在私有暂存区创建。
     * @param onExtendedMediaExtracted 扩展媒体解包后可选的预览采样回调。
     * @param fileRestoreTarget 文件恢复的可选 SAF 目标。
     * @param onProgress 当前项实时阶段进度，可从原生回调线程调用。
     * @return 单项恢复结果；取消向上传播，退出时清理本项私有暂存。
     */
    private suspend fun restoreLocked(
        archive: ArchiveRecord,
        activeMode: BackupMode,
        passphrase: String?,
        externalCancelFlag: File?,
        onExtendedMediaExtracted: (suspend (File) -> Unit)?,
        fileRestoreTarget: Uri?,
        onProgress: (Float, String) -> Unit
    ): RestoreOutcome = withContext(Dispatchers.IO) {
        if (archive.userId < 0 || !RootShellHelper.isValidPackageName(archive.packageName) ||
            archive.isExtendedData != (archive.extendedDataType != null)
        ) return@withContext RestoreOutcome(false, "归档身份无效，已停止恢复")
        // 目录名不拼接清单字段，避免覆盖旧目录或在解包目录中混入临时归档。
        val workspace = createUniqueStagingDir("restore")
        val restoreDir = File(workspace, "payload")
        if (!restoreDir.mkdir()) {
            workspace.delete()
            return@withContext RestoreOutcome(false, "无法创建恢复暂存目录，请检查应用存储空间")
        }
        val ownsCancelFlag = externalCancelFlag == null
        val cancelFlag = externalCancelFlag ?: File(workspace, "cancel.flag")
        try {
            val chain = restoreDependencies(archive)
            if (chain.isEmpty()) return@withContext RestoreOutcome(false, "增量依赖缺失、重复或不匹配，已停止恢复")
            val files = ArrayList<File>(chain.size)
            val cache = File(workspace, "archives")
            var useRootCdc = false
            for ((index, layer) in chain.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (cancelFlag.exists()) return@withContext RestoreOutcome(false, "已取消还原")
                val phase = "正在校验归档及依赖 (${index + 1}/${chain.size})"
                /** 按链中层次折算校验进度，原生总量未知时停留在该层起点。 */
                val reportCheck: (Long, Long) -> Unit = { read, total ->
                    val portion = if (total > 0L) (read.toDouble() / total).coerceIn(0.0, 1.0) else 0.0
                    onProgress((0.25 * (index + portion) / chain.size).toFloat(), phase)
                }
                reportCheck(0, 0)
                val expected = layer.blake3Hash.takeIf { it.isNotBlank() }
                val file: File
                val verified: NativeVerifyArchiveResult?
                if (layer.isCdcSnapshot) {
                    // 先检查目录结构，避免路径错误被归类为通用校验失败。
                    if (resolveCdcVaultDir(layer.archivePath) == null) {
                        return@withContext RestoreOutcome(false, "去重快照路径无效：未找到 $CDC_VAULT_DIR_NAME 目录")
                    }
                    // 快照文件可见并不代表 FUSE 允许读取所有分块。以完整验证判断 JNI 是否可用。
                    file = File(layer.archivePath)
                    val direct = if (file.isFile && file.canRead()) {
                        verifyCdcForRestore(file, expected, false, cancelFlag, reportCheck)
                    } else null
                    if (cancelFlag.exists()) return@withContext RestoreOutcome(false, "已取消还原")
                    useRootCdc = (direct == null || !direct.ok || !direct.valid) &&
                        activeMode == BackupMode.ROOT && canReadCdcAsRoot(file) &&
                        verificationOutcome(direct, true).verifyState != VerifyState.CORRUPTED
                    verified = if (useRootCdc) verifyCdcForRestore(file, expected, true, cancelFlag, reportCheck) else direct
                } else {
                    file = materializeRootArchive(layer.archivePath, cache, activeMode == BackupMode.ROOT) { cancelFlag.exists() }
                    if (!file.isFile || !file.canRead()) {
                        return@withContext RestoreOutcome(false, "无法读取归档或依赖，请检查授权与可用空间")
                    }
                    verified = nativeEngine.verifyArchive(file.absolutePath, expected, passphrase,
                        object : BackupProgressCallback {
                            /** JNI 逐段回调，除字节数外的分片及速度不参与校验进度计算。 */
                            override fun onProgress(
                                chunkIndex: Int, totalChunks: Int, bytesProcessed: Long,
                                totalBytes: Long, speedBytesPerSec: Long
                            ) = reportCheck(bytesProcessed, totalBytes)
                        }
                )
                }
                val outcome = verificationOutcome(verified, layer.isCdcSnapshot)
                if (outcome.verifyState != VerifyState.VALID) {
                    return@withContext RestoreOutcome(false, "恢复前校验失败，${outcome.message}")
                }
                if (!layer.isCdcSnapshot) {
                    val checked = verified?.manifestJson?.let(ArchiveManifest::fromJsonString)
                    if (checked == null || !matchesRestoreRecord(layer, checked)) {
                        return@withContext RestoreOutcome(false, "归档或依赖清单与记录不匹配，已停止恢复")
                    }
                }
                files.add(file)
            }
            currentCoroutineContext().ensureActive()
            if (cancelFlag.exists()) return@withContext RestoreOutcome(false, "已取消还原")
            val archiveFile = files.last()
            onProgress(0.05f, "正在解包 ${archive.appName}...")

            val callback = object : BackupProgressCallback {
                override fun onProgress(
                    chunkIndex: Int,
                    totalChunks: Int,
                    bytesProcessed: Long,
                    totalBytes: Long,
                    speedBytesPerSec: Long
                ) {
                    val ratio = if (totalChunks > 0) {
                        chunkIndex.toFloat() / totalChunks.toFloat()
                    } else {
                        0f
                    }
                    onProgress(0.05f + ratio.coerceIn(0f, 1f) * 0.55f, "正在解包数据 ($chunkIndex/$totalChunks)...")
                }
            }

            val unpackManifestJson: String?
            if (archive.isCdcSnapshot) {
                val sourceVaultDir = resolveCdcVaultDir(archiveFile.path)
                    ?: return@withContext RestoreOutcome(
                        success = false,
                        message = "去重快照路径无效：未找到 $CDC_VAULT_DIR_NAME 目录"
                    )
                var snapshotForRestore = archiveFile
                var vaultForRestore = sourceVaultDir
                var cdcRestore = nativeEngine.cdcRestoreSnapshot(
                    vaultDir = vaultForRestore.absolutePath,
                    snapshotPath = snapshotForRestore.absolutePath,
                    targetDir = restoreDir.absolutePath,
                    cancelFlagPath = cancelFlag.absolutePath,
                    callback = callback
                )
                // FUSE 可能允许打开快照却拒绝读取块；Root 模式失败后仅复制已限定的完整去重仓再重试。
                if (!cdcRestore.ok && activeMode == BackupMode.ROOT &&
                    canReadCdcAsRoot(File(archive.archivePath))
                ) {
                    val localVaultDir = File(workspace, CDC_VAULT_DIR_NAME)
                    val copied = rootShellHelper.copyRootDirectoryToApp(
                        sourceDir = sourceVaultDir.absolutePath,
                        destinationDir = localVaultDir,
                        cancelCheck = { cancelFlag.exists() }
                    )
                    if (cancelFlag.exists()) return@withContext RestoreOutcome(false, "已取消还原")
                    if (!copied) return@withContext RestoreOutcome(false, "无法读取 Root 外置卷中的去重仓")
                    restoreDir.listFiles()?.forEach { it.deleteRecursively() }
                    snapshotForRestore = File(localVaultDir, "snapshots/${archiveFile.name}")
                    vaultForRestore = localVaultDir
                    cdcRestore = nativeEngine.cdcRestoreSnapshot(
                        vaultDir = vaultForRestore.absolutePath,
                        snapshotPath = snapshotForRestore.absolutePath,
                        targetDir = restoreDir.absolutePath,
                        cancelFlagPath = cancelFlag.absolutePath,
                        callback = callback
                    )
                }
                if (!cdcRestore.ok) {
                    return@withContext RestoreOutcome(
                        success = false,
                        message = cdcRestore.error ?: "去重快照解包失败"
                    )
                }
                unpackManifestJson = cdcRestore.manifestJson
            } else if (archive.isIncremental) {
                val chainPaths = files.map { it.absolutePath }
                val incRestore = nativeEngine.restoreIncrementalChain(
                    chainArchivePaths = chainPaths,
                    targetDir = restoreDir.absolutePath,
                    passphrase = passphrase,
                    cancelFlagPath = cancelFlag.absolutePath,
                    callback = callback
                )
                if (!incRestore.ok) {
                    return@withContext RestoreOutcome(
                        success = false,
                        message = if (cancelFlag.exists()) "已取消还原" else "增量归档链解包失败，请检查可用空间"
                    )
                }
                unpackManifestJson = incRestore.manifestJson
            } else {
                val unpackResult = nativeEngine.restoreBackup(
                    archivePath = archiveFile.absolutePath,
                    targetDir = restoreDir.absolutePath,
                    passphrase = passphrase,
                    cancelFlagPath = cancelFlag.absolutePath,
                    callback = callback
                )
                if (!unpackResult.ok) {
                    return@withContext RestoreOutcome(
                        success = false,
                        message = if (cancelFlag.exists()) "已取消还原" else "归档解包失败，请检查可用空间"
                    )
                }
                unpackManifestJson = unpackResult.manifestJson
            }

            val manifest = unpackManifestJson?.let { ArchiveManifest.fromJsonString(it) }
                ?: File(restoreDir, "manifest.json").takeIf { it.exists() }
                    ?.let { ArchiveManifest.fromJsonString(it.readText(Charsets.UTF_8)) }

            currentCoroutineContext().ensureActive()
            if (cancelFlag.exists()) return@withContext RestoreOutcome(false, "已取消还原")
            if (manifest == null || !matchesRestoreRecord(archive, manifest)) {
                return@withContext RestoreOutcome(false, "解包清单与所选归档不一致，已停止恢复")
            }
            if (!archive.isIncremental && !archive.isCdcSnapshot && !isStandaloneArchive(restoreDir)) {
                return@withContext RestoreOutcome(false, "此差异包缺少增量依赖，请从完整仓库恢复")
            }

            // 扩展数据归档：解包后先回调上层执行纯内存模糊缩略图采样（若有），再交给 ExtendedDataBackupService 恢复对应系统/个人数据
            if (archive.isExtendedData && archive.extendedDataType != null) {
                if (onExtendedMediaExtracted != null && !cancelFlag.exists()) {
                    try {
                        onExtendedMediaExtracted(restoreDir)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        // 缩略图采样属于纯视觉增强，异常时安全降级，绝不阻断真实数据恢复。
                    }
                }
                val service = extendedDataBackupService
                    ?: return@withContext RestoreOutcome(
                        success = false,
                        message = "扩展数据恢复服务未初始化"
                    )
                currentCoroutineContext().ensureActive()
                if (cancelFlag.exists()) return@withContext RestoreOutcome(false, "已取消还原")
                onProgress(0.75f, "正在恢复 ${archive.extendedDataType.label}...")
                val extRes = service.restoreSingle(
                    archive.extendedDataType,
                    restoreDir.absolutePath,
                    mode = activeMode,
                    fileRestoreTarget = fileRestoreTarget
                ) { cancelFlag.exists() }
                onProgress(1f, extRes.message)
                return@withContext RestoreOutcome(
                    success = extRes.success,
                    message = extRes.message
                )
            }

            val targetUserId = manifest.userId
            val isSystemApp = manifest.isSystemApp
            val includesApk = manifest.includesApk

            val sourceNotes = NoteVendor.entries.firstOrNull { it.packageName == archive.packageName }
            val targetNotes = sourceNotes?.let { NoteVendor.forDevice(Build.BRAND, Build.MANUFACTURER) }
            if (sourceNotes != null && targetNotes != null && sourceNotes != targetNotes) {
                val sourceDb = CrossBrandNoteRestore.sourceDatabase(restoreDir, sourceNotes)
                if (sourceDb != null || manifest.includesPrivateData) {
                    // 必须在 APK 安装前分流，避免把源厂商应用或完整私有目录写到目标设备。
                    if (activeMode != BackupMode.ROOT || targetUserId != 0) {
                        return@withContext RestoreOutcome(false, "跨品牌笔记迁移需要 Root 模式和主空间备份")
                    }
                    if (manifest.packageName != sourceNotes.packageName || manifest.versionName != sourceNotes.versionName ||
                        sourceDb == null
                    ) {
                        return@withContext RestoreOutcome(false, "笔记备份版本不受支持或缺少数据库")
                    }
                    onProgress(0.72f, "正在转换并恢复到${targetNotes.label}笔记...")
                    val result = try {
                        CrossBrandNoteRestore.restore(rootShellHelper, restoreDir, sourceDb, sourceNotes, targetNotes) {
                            cancelFlag.exists()
                        }
                    } catch (_: CancellationException) {
                        return@withContext RestoreOutcome(false, "已取消笔记迁移")
                    } catch (error: NoteMigrationException) {
                        // 只显示受控的迁移提示，底层文件路径和 SQLite 内容留在应用内部。
                        return@withContext RestoreOutcome(false, error.message ?: "笔记迁移失败")
                    } catch (_: Exception) {
                        return@withContext RestoreOutcome(false, "无法读写笔记迁移数据")
                    }
                    val message = result.message()
                    onProgress(1f, message)
                    return@withContext RestoreOutcome(result.hasRestoredNotes, message)
                }
            }

            val apksDir = File(restoreDir, "apks")
            val apkFiles = apksDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".apk", ignoreCase = true) }
                ?.sortedBy { if (it.name == "base.apk") "" else it.name }
                .orEmpty()

            if (activeMode == BackupMode.ROOT) {
                val ceDir = File(restoreDir, "data_ce").takeIf { it.isDirectory }
                    ?: File(restoreDir, "data").takeIf { it.isDirectory }
                val deDir = File(restoreDir, "data_de").takeIf { it.isDirectory }
                val external = listOf("data", "obb", "media")
                    .associateWith { File(restoreDir, "external_$it") }
                    .filterValues { it.isDirectory }
                val sources = buildMap {
                    ceDir?.let { put("ce", it) }
                    deDir?.let { put("de", it) }
                    putAll(external)
                }
                // 旧版清单可能低报 APK 或数据内容。解包实物是兼容恢复依据，缺失内容仍按实际范围说明。
                if (sources.isEmpty() && apkFiles.isEmpty()) {
                    return@withContext RestoreOutcome(false, "归档中没有可恢复的 APK 或应用数据")
                }
                val transaction = AppDataRestoreTransaction(rootShellHelper, targetUserId, archive.packageName)
                if (!transaction.recover()) {
                    return@withContext RestoreOutcome(false, "无法确认旧事务或目标应用状态，请检查 Root 授权及用户空间")
                }
                currentCoroutineContext().ensureActive()
                if (cancelFlag.exists()) return@withContext RestoreOutcome(false, "已取消还原")
                var apkRestoreSummary = when {
                    apkFiles.isNotEmpty() -> "APK 尚未安装"
                    includesApk -> "清单声明含 APK，但未找到实际 APK"
                    else -> "归档未包含 APK"
                }
                if (apkFiles.isNotEmpty()) {
                    val installRes = installerMutex.withLock {
                        // 等待系统安装队列时可能已取消，必须在持锁后再次检查。
                        if (cancelFlag.exists()) return@withContext RestoreOutcome(false, "已取消还原")
                        onProgress(0.65f, "正在为 ${archive.userLabel} 安装 ${archive.appName}...")
                        rootShellHelper.installApksAsRoot(targetUserId, apkFiles)
                    }
                    if (!installRes.isSuccess && (!isSystemApp || sources.isEmpty())) {
                        return@withContext RestoreOutcome(false, "Root 安装 APK 失败，请检查签名、版本和剩余空间")
                    }
                    apkRestoreSummary = if (installRes.isSuccess) {
                        "APK 已安装"
                    } else {
                        "APK 安装失败，已继续恢复数据"
                    }
                }
                if (sources.isNotEmpty()) {
                    onProgress(0.80f, "正在准备并切换应用数据...")
                    val dataRes = transaction.execute(sources) { cancelFlag.exists() }
                    if (!dataRes.isSuccess) return@withContext RestoreOutcome(false, dataRes.stderr)
                }
                var permissionsRestoreSummary: String? = null
                val recordedPerms = manifest.grantedPermissions
                if (recordedPerms.isNotEmpty()) {
                    onProgress(0.95f, "正在恢复应用权限...")
                    val permissionResult = rootShellHelper.regrantRuntimePermissions(
                        targetUserId,
                        archive.packageName,
                        recordedPerms
                    )
                    if (!permissionResult.isSuccess) {
                        val failedCount = permissionResult.stdout.lineSequence()
                            .count { it.startsWith("@@PERMISSION_FAILED:") }
                        permissionsRestoreSummary = if (failedCount > 0) {
                            "${failedCount} 项运行时权限未恢复"
                        } else {
                            "运行时权限未能全部恢复"
                        }
                    }
                }

                val restoredAreas = sources.keys.joinToString("、").ifEmpty { "无应用数据" }
                val completionMessage = buildList {
                    add("数据范围：$restoredAreas")
                    add(apkRestoreSummary)
                    permissionsRestoreSummary?.let(::add)
                }.joinToString("；")
                val apkWarning = when {
                    apkFiles.isEmpty() && includesApk -> "清单声明包含 APK，但归档中未找到实际 APK"
                    apkFiles.isNotEmpty() && apkRestoreSummary != "APK 已安装" -> apkRestoreSummary
                    else -> null
                }
                val warningMessage = listOfNotNull(apkWarning, permissionsRestoreSummary).joinToString("；")
                    .ifBlank { null }
                onProgress(1f, completionMessage)
                RestoreOutcome(
                    success = true,
                    message = "${archive.appName}（${archive.userLabel}）$completionMessage",
                    warningMessage = warningMessage
                )
            } else if (activeMode == BackupMode.SHIZUKU) {
                val helper = shizukuShellHelper
                    ?: return@withContext RestoreOutcome(false, "未连接 Shizuku")
                val hasApks = includesApk && apkFiles.isNotEmpty()
                val hasExternalData = listOf("data", "obb", "media").any { name ->
                    File(restoreDir, "external_$name").isDirectory
                }
                if (!hasApks && !hasExternalData) {
                    return@withContext RestoreOutcome(false, "归档内没有 Shizuku 可恢复的 APK 或外部应用数据")
                }
                if (hasApks) {
                    onProgress(0.70f, "正在静默安装 ${archive.appName}...")
                    val installed = installerMutex.withLock {
                        if (cancelFlag.exists()) return@withContext RestoreOutcome(false, "已取消还原")
                        helper.installApksSilently(apkFiles)
                    }
                    if (!installed) {
                        return@withContext RestoreOutcome(false, "Shizuku 静默安装失败，请检查 Shizuku 授权状态")
                    }
                }
                if (cancelFlag.exists()) return@withContext RestoreOutcome(false, "已取消还原")
                if (hasExternalData) {
                    onProgress(0.88f, "正在恢复外部应用数据...")
                    val restored = helper.restoreExternalAndroidDirs(archive.packageName, restoreDir)
                    if (!restored.isSuccess) {
                        return@withContext RestoreOutcome(false, "Shizuku 外部应用数据恢复失败，请检查授权与可用空间")
                    }
                }
                onProgress(1f, "应用与外部数据已还原完成")
                RestoreOutcome(true, "${archive.appName} 已通过 Shizuku 静默还原完成")
            } else {
                val baseApk = apkFiles.firstOrNull { it.name.equals("base.apk", ignoreCase = true) }
                    ?: apkFiles.firstOrNull()
                    ?: return@withContext RestoreOutcome(
                        success = false,
                        message = "归档内未找到可安装的 APK 文件"
                    )

                onProgress(0.85f, "正在准备系统安装器...")
                val installed = installerMutex.withLock {
                    if (cancelFlag.exists()) return@withContext RestoreOutcome(false, "已取消还原")
                    onProgress(0.90f, "等待系统安装器确认 ${archive.appName}...")
                    apkInstallerLauncher?.invoke(baseApk) ?: false
                }
                if (cancelFlag.exists()) return@withContext RestoreOutcome(false, "已取消还原")
                if (!installed) {
                    return@withContext RestoreOutcome(
                        success = false,
                        message = "系统 APK 安装未完成，可能已取消或安装失败"
                    )
                }
                val splitWarning = (apkFiles.size - 1).takeIf { it > 0 }?.let {
                    "；归档另含 $it 个 Split APK，本次只移交基础 APK，安装结果可能不完整"
                }.orEmpty()
                val installerMessage = "APK 安装已确认$splitWarning"
                onProgress(1f, installerMessage)
                RestoreOutcome(
                    success = true,
                    message = "${archive.appName}：$installerMessage",
                    warningMessage = splitWarning.takeIf { it.isNotBlank() }
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            RestoreOutcome(
                success = false,
                message = if (cancelFlag.exists()) "已取消还原" else "还原失败，请检查归档、Root 授权与可用空间"
            )
        } finally {
            if (ownsCancelFlag) {
                cancelFlag.delete()
            }
            workspace.deleteRecursively()
        }
    }

    /**
     * 在 IO 协程独占仓库后取得快照锁，逐个核对本卷快照目录、索引和应用进程读取能力。
     * @param backupDirPath 当前配置的仓库父目录，其他卷及 SAF 缓存不参与回收。
     * @return 原生回收结果，访问受限、索引不完整或清单为空时不调用删除接口。
     */
    suspend fun pruneCdcVault(
        backupDirPath: String,
        appOwnedDirectory: Boolean = false
    ): CdcPruneResult = ArchiveOperationGate.exclusive withContext@{
        cdcMutex.withLock {
            val skipped = CdcPruneResult(ok = false, error = "无法确认全部去重快照，已跳过清理")
            try {
                val vault = File(backupDirPath, CDC_VAULT_DIR_NAME)
                val snapshots = File(vault, "snapshots")
                if (backupDirPath.isBlank() || !vault.isDirectory || !snapshots.isDirectory ||
                    listOf(vault, snapshots, File(vault, "chunks")).any { java.nio.file.Files.isSymbolicLink(it.toPath()) }
                ) return@withLock skipped

                val indexed = catalogStore.loadRecords(pruneMissing = false)
                    .filter { it.isCdcSnapshot }
                    .map { File(it.archivePath) }
                    .filter { it.parentFile == snapshots }
                    .toSet()
                if (indexed.isEmpty()) return@withLock skipped
                val visible = snapshots.listFiles()?.toSet() ?: return@withLock skipped
                if (visible != indexed || visible.any {
                        !it.isFile || !it.canRead() || !it.name.matches(Regex("snap_[a-zA-Z0-9_-]+[.]json")) ||
                            java.nio.file.Files.isSymbolicLink(it.toPath())
                    }
                ) return@withLock skipped

                // ColorOS 可能只向应用进程显示部分文件。Root 枚举和应用枚举必须完全一致。
                if (!appOwnedDirectory && RootStoragePathResolver.isRootManagedPath(backupDirPath)) {
                    val dir = RootShellHelper.quoteShellArg(snapshots.absolutePath)
                    val listing = rootShellHelper.execSu("cd $dir && find . -mindepth 1 -maxdepth 1 -print")
                    if (!listing.isSuccess || listing.stderr.isNotBlank() ||
                        listing.stdout.lines().toSet() != visible.map { "./${it.name}" }.toSet()
                    ) return@withLock skipped
                }
                nativeEngine.cdcPruneVault(vault.absolutePath, visible.map { it.absolutePath })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                skipped
            }
        }
    }

    /**
     * 等待在途备份和恢复结束，独占仓库后复核最新锁定状态、路径与增量依赖。删除失败或仍有子归档时保留索引。
     *
     * @param archive 待删除的归档记录。
     * @return 更新后的归档列表。
     */
    suspend fun deleteArchive(archive: ArchiveRecord): List<ArchiveRecord> =
        ArchiveOperationGate.exclusive withContext@{
            val records = catalogStore.loadRecords(pruneMissing = false)
            val current = records.singleOrNull { it.id == archive.id } ?: return@withContext records
            if (archive.isLocked || current.isLocked || current.archivePath != archive.archivePath ||
                records.any { it.parentArchiveId == current.id }
            ) return@withContext records
            val file = File(current.archivePath)
            val deleted = if (RootStoragePathResolver.isRootManagedPath(current.archivePath)) {
                rootShellHelper.deleteRootPath(current.archivePath)
            } else {
                runCatching { file.delete() }.getOrDefault(false)
            }
            if (deleted) catalogStore.removeRecord(current.id) else records
        }

    /**
     * 清理未成功提交的临时/归档/索引文件；当应用 UID 无法删除且文件由 Root CLI 产生时，通过 Root 兜底删除。
     *
     * 使用 [NonCancellable] 确保协程已处于取消态时仍可完成特权清理，避免遗留 root 属主垃圾文件。
     *
     * @param file 待清理的文件对象。
     * @param allowRootFallback 是否允许在本地删除失败且路径受 Root 管理时调用 [RootShellHelper.deleteRootPath]。
     */
    private suspend fun deleteUncommittedFile(file: File, allowRootFallback: Boolean) {
        val deletedLocally = runCatching { !file.exists() || file.delete() }.getOrDefault(false)
        if (!deletedLocally && allowRootFallback && RootStoragePathResolver.isRootManagedPath(file.absolutePath)) {
            withContext(NonCancellable) {
                runCatching { rootShellHelper.deleteRootPath(file.absolutePath) }
            }
        }
    }

    /**
     * 将 Root 零暂存打包参数写入私有临时 UTF-8 JSON 任务文件（避免口令暴露在命令行），
     * 调用 [RootShellHelper.runRootNativeBackupCli] 执行原生打包，并在 `finally` 中立即清理任务文件。
     *
     * @param cliExecutable `libcratebackup_cli.so` 可执行文件。
     * @param stagingRoot 当前应用的私有临时目录。
     * @param mode 打包模式（`full` / `incremental` / `cdc`）。
     * @param manifestJson UTF-8 清单 JSON。
     * @param sourcePaths 源路径列表。
     * @param archiveEntries 归档内相对路径列表。
     * @param outputPath 目标归档路径。
     * @param vaultDir CDC 去重仓目录。
     * @param baseIndexPath 增量基线索引路径。
     * @param newIndexPath 新索引输出路径。
     * @param compressionLevel zstd 压缩等级。
     * @param passphrase 可选加密口令（严禁输出到日志）。
     * @param cancelFlagFile 取消标志文件。
     * @param chownTargets 完成后归还属主的输出路径列表。
     * @param callerUid 调用方进程 UID。
     * @param callback 实时进度回调。
     * @param includeExtensions 可选目录递归扩展名白名单（小写、不含前导点号；显式单文件不受限制）。
     * @param excludeDirs 可选目录递归排除路径列表（支持相对路径或归档内完整路径前缀）。
     * @param archivePrefix 可选归档条目统一路径前缀。
     * @return CLI 输出的结果 JSON；失败或中断时返回 `null`。
     */
    private suspend fun runDirectRootCliBackup(
        cliExecutable: File,
        stagingRoot: File,
        mode: String,
        manifestJson: String,
        sourcePaths: List<String>,
        archiveEntries: List<String>,
        outputPath: String,
        vaultDir: String,
        baseIndexPath: String?,
        newIndexPath: String,
        compressionLevel: Int,
        passphrase: String?,
        cancelFlagFile: File,
        chownTargets: List<String>,
        callerUid: Int,
        callback: BackupProgressCallback,
        includeExtensions: List<String> = emptyList(),
        excludeDirs: List<String> = emptyList(),
        archivePrefix: String? = null
    ): String? {
        stagingRoot.mkdirs()
        val requestFile = File(
            stagingRoot,
            "root_cli_req_${System.nanoTime()}_${uniqueSequence.incrementAndGet()}.json"
        )
        return try {
            val payload = JSONObject().apply {
                put("mode", mode)
                put("manifestJson", manifestJson)
                put("sourcePaths", JSONArray(sourcePaths))
                put("archiveEntries", JSONArray(archiveEntries))
                put("outputPath", outputPath)
                put("vaultDir", vaultDir)
                if (!baseIndexPath.isNullOrBlank()) {
                    put("baseIndexPath", baseIndexPath)
                }
                put("newIndexPath", newIndexPath)
                put("compressionLevel", compressionLevel)
                if (!passphrase.isNullOrEmpty()) {
                    put("passphrase", passphrase)
                }
                put("cancelFlagPath", cancelFlagFile.absolutePath)
                if (includeExtensions.isNotEmpty()) {
                    put("includeExtensions", JSONArray(includeExtensions))
                }
                if (excludeDirs.isNotEmpty()) {
                    put("excludeDirs", JSONArray(excludeDirs))
                }
                if (!archivePrefix.isNullOrBlank()) {
                    put("archivePrefix", archivePrefix)
                }
            }
            requestFile.writeText(payload.toString(), Charsets.UTF_8)
            rootShellHelper.runRootNativeBackupCli(
                cliExecutablePath = cliExecutable.absolutePath,
                requestJsonFile = requestFile,
                chownTargets = chownTargets,
                callerUid = callerUid,
                cancelCheck = { cancelFlagFile.exists() },
                onProgress = { chunk, total, bytes, totalBytes, speed ->
                    callback.onProgress(chunk, total, bytes, totalBytes, speed)
                }
            )
        } finally {
            runCatching { requestFile.delete() }
        }
    }

    companion object {
        /**
         * 默认逻辑分片数（对应 4×4×4 亚克力体素立方体）。
         */
        const val DEFAULT_TOTAL_CHUNKS = 64

        /**
         * 省空间块级去重仓（FastCDC）子目录名称。
         */
        const val CDC_VAULT_DIR_NAME = "cdc_vault"

        /** 同一应用进程的前台与 Worker 实例共用，避免回收尚未提交快照引用的新块。 */
        private val cdcMutex = Mutex()

        /**
         * 多线程并发备份下用于生成全局唯一暂存目录、请求文件与防冲突归档后缀的原子自增序号。
         */
        private val uniqueSequence = AtomicLong(0L)

        /**
         * 单调递增毫秒时间戳生成器，避免高并发场景下同一毫秒内产生重复的 [ArchiveRecord.id]。
         */
        private val monotonicTimestampMs = AtomicLong(0L)

        /**
         * 保护输出目录创建与并发输出归档路径预占集合的互斥锁，防止多线程同时写入同一 `.cbak` 文件。
         */
        private val fileAllocationLock = Any()

        /**
         * 当前正在写入中的输出归档绝对路径集合（受 [fileAllocationLock] 保护），用于消除并发同名冲突。
         */
        private val activeOutputPaths = HashSet<String>()

        /**
         * 将原生校验结果转为可持久化的状态及脱敏文案，不回显摘要、原始错误或路径。
         *
         * @param result 原生结果，缺失表示无法读取或执行。
         * @param cdc 是否校验去重块。
         * @return 仅明确的格式或摘要错误可标记损坏，其他失败留待重试。
         */
        internal fun verificationOutcome(result: NativeVerifyArchiveResult?, cdc: Boolean): VerifyOutcome {
            val error = result?.error.orEmpty()
            return when {
                result?.ok == true && result.valid -> VerifyOutcome(VerifyState.VALID, "归档校验通过")
                error.startsWith("BLAKE3 checksum mismatch") ->
                    VerifyOutcome(VerifyState.CORRUPTED, "BLAKE3 摘要不一致")
                error.startsWith("Invalid archive:") ->
                    VerifyOutcome(VerifyState.CORRUPTED, "归档格式异常或数据不完整")
                error.startsWith("Authentication failed:") ->
                    VerifyOutcome(VerifyState.UNKNOWN, "认证未通过，请核对备份口令", VerifyIssue.AUTHENTICATION)
                cdc -> VerifyOutcome(VerifyState.UNKNOWN, "无法读取去重快照或分块，请检查备份目录和权限")
                else -> VerifyOutcome(VerifyState.UNKNOWN, "无法读取归档，请检查文件、目录授权和可用空间")
            }
        }

        /**
         * 按源读取或目标写入所需的权限选择扩展数据打包进程，三种归档模式共享判断。
         * 纯函数不访问文件系统，也不启动进程。
         *
         * @param rootCli 仅在 Root 模式下解析出的可执行文件，缺失时为 null。
         * @param rootDirectOutput 目标是否为已校验的 Root 直写路径。
         * @param directMediaInput 是否使用需要特权读取的媒体源。
         * @return 任一端需要特权时返回可用的 CLI，否则返回 null 交给 JNI。
         */
        internal fun selectExtendedBackupCli(rootCli: File?, rootDirectOutput: Boolean, directMediaInput: Boolean): File? =
            rootCli?.takeIf { rootDirectOutput || directMediaInput }

        /**
         * 从 CDC 快照路径向上解析并校验去重仓目录，仅当祖父目录名严格等于 [CDC_VAULT_DIR_NAME] 时返回。
         *
         * @param archivePath CDC 快照文件绝对路径。
         * @return 校验通过的去重仓目录；路径结构不符时返回 `null`。
         */
        internal fun resolveCdcVaultDir(archivePath: String): File? {
            val candidate = File(archivePath).parentFile?.parentFile ?: return null
            return candidate.takeIf { it.name == CDC_VAULT_DIR_NAME }
        }

        /**
         * 从目标增量归档向上回溯 `parentArchiveId`，构造从基线包到目标包的有序增量还原链 `[base, inc1, ..., target]`。
         *
         * 内置环路检测集合，避免异常索引导致无限循环。
         *
         * @param target 目标待还原归档记录。
         * @param allRecords 仓库中的全部归档记录。
         * @return 按时间从基线到目标有序排列的归档链列表。
         */
        fun resolveIncrementalChain(
            target: ArchiveRecord,
            allRecords: List<ArchiveRecord>
        ): List<ArchiveRecord> {
            val byId = allRecords.associateBy { it.id }
            val chain = ArrayList<ArchiveRecord>()
            val visited = HashSet<String>()
            var current: ArchiveRecord? = target
            while (current != null && visited.add(current.id)) {
                chain.add(current)
                val parentId = current.parentArchiveId
                current = if (!parentId.isNullOrBlank()) byId[parentId] else null
            }
            chain.reverse()
            return chain
        }

        /**
         * 构造写入 `meta/login_meta.json` 的登录态元信息 UTF-8 JSON 内容。
         *
         * @param userId 目标用户空间 ID。
         * @param userLabel 用户空间标签。
         * @param packageName 应用包名。
         * @param isSystemApp 是否为系统应用。
         * @param grantedPermissions 已授予的运行时权限列表。
         * @param ssaid 可选明文 SSAID。
         * @return 格式化后的 JSON 字符串。
         */
        fun buildLoginMetaJson(
            userId: Int,
            userLabel: String,
            packageName: String,
            isSystemApp: Boolean,
            grantedPermissions: List<String>,
            ssaid: String?
        ): String {
            val obj = JSONObject()
            obj.put("userId", userId)
            obj.put("userLabel", userLabel)
            obj.put("packageName", packageName)
            obj.put("isSystemApp", isSystemApp)
            val perms = JSONArray()
            grantedPermissions.forEach { perms.put(it) }
            obj.put("grantedPermissions", perms)
            if (!ssaid.isNullOrBlank()) {
                obj.put("ssaid", ssaid)
            }
            return obj.toString(2)
        }

        /**
         * 线程局部归档文件名时间戳格式化器，避免并发备份时重复构造 [SimpleDateFormat]。
         */
        private val archiveFileDateFormat = object : ThreadLocal<SimpleDateFormat>() {
            /**
             * 为当前工作线程初始化固定的美式紧凑时间戳格式器。
             *
             * @return 线程独占的 `yyyyMMdd_HHmmss` 格式化器实例。
             */
            override fun initialValue(): SimpleDateFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        }

        /**
         * 根据用户空间 ID、包名、版本名与时间戳生成文件系统安全的 `.cbak` 归档文件名。
         *
         * @param userId 用户空间 ID（非零时附加 `u<uid>_` 前缀避免与主空间重名）。
         * @param packageName 应用包名。
         * @param versionName 应用版本名。
         * @param createdAtEpochMs 创建时间戳（毫秒）。
         * @return 规范化后的归档文件名。
         */
        fun buildArchiveFileName(
            userId: Int,
            packageName: String,
            versionName: String,
            createdAtEpochMs: Long
        ): String {
            val safePkg = packageName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val safeVer = versionName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "1.0" }
            val formatter = archiveFileDateFormat.get() ?: SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
            val timestamp = formatter.format(Date(createdAtEpochMs))
            val userPrefix = if (userId == 0) "" else "u${userId}_"
            return "${userPrefix}${safePkg}_v${safeVer}_${timestamp}.cbak"
        }

        /**
         * Rust Root 零暂存直读 CLI 在 `nativeLibraryDir` 中的固定文件名。
         */
        const val ROOT_CLI_BIN_NAME: String = "libcratebackup_cli.so"
    }
}

/**
 * 单个应用备份的执行结果。
 *
 * @property record 成功时产出的归档记录。
 * @property cancelled 是否因用户主动取消而终止。
 * @property error 失败时的可读错误描述。
 * @property sourceBytesProcessed 本次应用参与打包的原始总字节数（用于汇总最终批次进度统计）。
 */
data class SingleBackupOutcome(
    val record: ArchiveRecord? = null,
    val cancelled: Boolean = false,
    val error: String? = null,
    val sourceBytesProcessed: Long = 0L
)
