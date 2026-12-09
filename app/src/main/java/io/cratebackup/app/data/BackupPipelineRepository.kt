package io.cratebackup.app.data

import android.content.Context
import android.content.Intent
import android.os.Process
import androidx.core.content.FileProvider
import io.cratebackup.app.domain.ActiveBackupState
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.ArchiveManifest
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSettings
import io.cratebackup.app.domain.BackupStage
import io.cratebackup.app.domain.VerifyState
import io.cratebackup.app.nativebridge.BackupNativeEngine
import io.cratebackup.app.nativebridge.BackupProgressCallback
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 动画阶段节拍参数配置。
 *
 * 用于保证即使是体积很小的 APK 也能完整呈现“扫描 -> 64 块亚克力抛物线切片 -> 装入纸箱 -> 封箱盖章 -> 传送带送出”的视觉编排；
 * 在单元测试中可将各时长设为 0 以实现毫秒级断言。
 *
 * @property scanningHoldMs `SCANNING` 扫描激光阶段的最短展示时间（毫秒）。
 * @property minSlicingStepMs `SLICING` 补齐未覆盖体素分片时的每步过渡延迟（毫秒）。
 * @property packingBoxHoldMs `PACKING_BOX` 完整立方体抛入纸箱阶段展示时间（毫秒）。
 * @property sealingHoldMs `SEALING` 折页合拢、贴胶带与盖章阶段展示时间（毫秒）。
 * @property dispatchingHoldMs `DISPATCHING` 传送带送出并切换新纸箱阶段展示时间（毫秒）。
 */
data class StagePacingConfig(
    val scanningHoldMs: Long = 320L,
    val minSlicingStepMs: Long = 10L,
    val packingBoxHoldMs: Long = 520L,
    val sealingHoldMs: Long = 620L,
    val dispatchingHoldMs: Long = 520L
)

/**
 * 单个归档校验后的业务结果。
 *
 * @property verifyState 校验状态（`VALID` 或 `CORRUPTED`）。
 * @property message 面向用户的可读结果说明。
 */
data class VerifyOutcome(
    val verifyState: VerifyState,
    val message: String
)

/**
 * 单个归档还原后的业务结果。
 *
 * @property success 还原流程是否成功完成（非 Root 模式成功拉起系统安装器即视为成功）。
 * @property message 面向用户的可读结果说明。
 */
data class RestoreOutcome(
    val success: Boolean,
    val message: String
)

/**
 * 核心备份、校验与还原流水线仓库。
 *
 * 统筹协调 Root（含多用户分身、系统应用、CE/DE 双区私有数据与登录态保留）与无 Root 两种模式的文件采集、
 * 临时暂存清理、Rust 原生引擎调用、64 分片阶段节拍推进、SAF 镜像拷贝以及系统安装器拉起，
 * 并保证所有临时目录与取消标记文件在 `finally` 中回收。
 *
 * @property workCacheDir 应用私有临时缓存目录（用于暂存与解包）。
 * @property nativeEngine Rust 原生引擎适配器。
 * @property rootShellHelper Root 命令执行助手。
 * @property catalogStore 归档索引持久化存储。
 * @property safMirrorHelper 可选的 SAF 目录镜像同步助手。
 * @property apkInstallerLauncher 非 Root 模式下将解包后的 APK 移交系统安装器的回调。
 * @property pacing 阶段动画节拍配置。
 */
class BackupPipelineRepository(
    private val workCacheDir: File,
    private val nativeEngine: BackupNativeEngine,
    private val rootShellHelper: RootShellHelper,
    private val catalogStore: ArchiveCatalogStore,
    private val safMirrorHelper: SafMirrorHelper? = null,
    private val apkInstallerLauncher: ((File) -> Boolean)? = null,
    private val pacing: StagePacingConfig = StagePacingConfig()
) {

    /**
     * 执行单个应用的完整备份流水线，并通过 [onStateUpdate] 持续发布实时状态以驱动工坊动画。
     *
     * 在 Root 模式下会先执行 `am force-stop --user <uid> <pkg>` 以刷盘 SQLite WAL/SHM 与 `shared_prefs`，
     * 随后分别暂存 `data_ce`（`/data/user/<uid>/<pkg>`）、`data_de`（`/data/user_de/<uid>/<pkg>`）、
     * 外部 `Android/{data,obb,media}/<pkg>` 以及 `meta/login_meta.json`（运行时权限与可读明文 SSAID）。
     *
     * @param app 待备份的应用信息（包含 `userId`、`userLabel`、`isSystemApp` 等多用户元数据）。
     * @param index 当前应用在批次中的 1-based 序号。
     * @param totalApps 本批次待备份应用总数。
     * @param settings 当前全局备份设置。
     * @param effectivePassphrase 本次生效的加密口令（严禁输出到日志）。
     * @param cancelFlagFile 取消标志文件；文件存在时中止任务。
     * @param completedPackages 已完成应用键（`appKey`）集合快照。
     * @param failedPackages 已失败应用键（`appKey`）及原因映射快照。
     * @param onStateUpdate 状态更新回调。
     * @return 单应用备份结果封装 [SingleBackupOutcome]。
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
        onStateUpdate: (ActiveBackupState) -> Unit
    ): SingleBackupOutcome = withContext(Dispatchers.IO) {
        val outputDir = File(settings.backupDirPath).apply { if (!exists()) mkdirs() }
        val stagingRoot = File(
            workCacheDir,
            "stage_u${app.userId}_${app.packageName}_${System.currentTimeMillis()}"
        )
        val totalChunks = DEFAULT_TOTAL_CHUNKS
        val displayTag = if (app.isClonedApp) "${app.appName} (${app.userLabel})" else app.appName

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

            // 1. SCANNING：扫描 APK 与数据目录，驱动顶部应用卡激光光束
            emit(
                stage = BackupStage.SCANNING,
                chunkIndex = 0,
                progressFraction = 0.02f,
                statusMessage = "正在扫描 $displayTag..."
            )

            val sourcePaths = ArrayList<String>()
            val archiveEntries = ArrayList<String>()
            val apkEntryNames = ArrayList<String>()

            app.apkPaths.forEachIndexed { idx, apkPath ->
                val apkFile = File(apkPath)
                if (apkFile.exists() && apkFile.canRead()) {
                    val entryName = if (idx == 0) "base.apk" else "split_${idx}_${apkFile.name}"
                    sourcePaths.add(apkFile.absolutePath)
                    archiveEntries.add("apks/$entryName")
                    apkEntryNames.add(entryName)
                }
            }

            if (sourcePaths.isEmpty()) {
                return@withContext SingleBackupOutcome(
                    error = "未能读取 $displayTag 的 APK 文件"
                )
            }

            var includesPrivateData = false
            var includesDeviceEncryptedData = false
            var includesExternalData = false
            var preservesLoginMeta = false
            var grantedPermissions: List<String> = emptyList()
            var plaintextSsaid: String? = null

            if (settings.mode == BackupMode.ROOT) {
                val callerUid = runCatching { Process.myUid() }.getOrDefault(0)

                // 先停止目标用户空间下的应用进程，确保 SQLite WAL/SHM 与 shared_prefs 完整落盘
                rootShellHelper.forceStopPackage(app.userId, app.packageName)

                val ceStageDir = File(stagingRoot, "data_ce")
                if (rootShellHelper.stagePrivateDataCe(app.userId, app.packageName, ceStageDir, callerUid)) {
                    sourcePaths.add(ceStageDir.absolutePath)
                    archiveEntries.add("data_ce")
                    includesPrivateData = true
                }

                val deStageDir = File(stagingRoot, "data_de")
                if (rootShellHelper.stagePrivateDataDe(app.userId, app.packageName, deStageDir, callerUid)) {
                    sourcePaths.add(deStageDir.absolutePath)
                    archiveEntries.add("data_de")
                    includesDeviceEncryptedData = true
                }

                val externalStage = rootShellHelper.stageExternalMediaDirs(
                    userId = app.userId,
                    packageName = app.packageName,
                    stagingRootDir = stagingRoot,
                    callerUid = callerUid
                )
                if (externalStage.hasData) {
                    sourcePaths.add(File(stagingRoot, "external_data").absolutePath)
                    archiveEntries.add("external_data")
                }
                if (externalStage.hasObb) {
                    sourcePaths.add(File(stagingRoot, "external_obb").absolutePath)
                    archiveEntries.add("external_obb")
                }
                if (externalStage.hasMedia) {
                    sourcePaths.add(File(stagingRoot, "external_media").absolutePath)
                    archiveEntries.add("external_media")
                }
                includesExternalData = externalStage.hasAny

                // 采集登录态恢复元信息（已授权运行时权限与仅明文 XML 下的 SSAID）
                grantedPermissions = rootShellHelper.queryGrantedRuntimePermissions(app.userId, app.packageName)
                plaintextSsaid = rootShellHelper.readPlaintextSsaidOrNull(app.userId, app.packageName)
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
            } else {
                // 非 Root 模式尝试采集当前进程可读的外部数据目录（若无权限则静默跳过）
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

            if (pacing.scanningHoldMs > 0L) {
                delay(pacing.scanningHoldMs)
            }
            if (cancelFlagFile.exists()) {
                return@withContext SingleBackupOutcome(cancelled = true)
            }

            val createdAt = System.currentTimeMillis()
            val encrypted = settings.encryptionEnabled && !effectivePassphrase.isNullOrEmpty()
            val manifest = ArchiveManifest(
                packageName = app.packageName,
                appName = app.appName,
                versionName = app.versionName,
                versionCode = app.versionCode,
                backupMode = settings.mode,
                compressionLevel = settings.compressionLevel,
                encrypted = encrypted,
                createdAtEpochMs = createdAt,
                apkEntryNames = apkEntryNames,
                includesPrivateData = includesPrivateData,
                includesDeviceEncryptedData = includesDeviceEncryptedData,
                includesExternalData = includesExternalData,
                userId = app.userId,
                userLabel = app.userLabel,
                isSystemApp = app.isSystemApp,
                preservesLoginMeta = preservesLoginMeta,
                grantedPermissions = grantedPermissions,
                ssaid = plaintextSsaid
            )

            val fileName = buildArchiveFileName(app.userId, app.packageName, app.versionName, createdAt)
            val outputFile = File(outputDir, fileName)

            // 2. SLICING：调用 Rust 引擎打包并接收 1..64 分片进度
            var highestReportedChunk = 0
            var lastTotalBytes = app.estimatedSizeBytes.coerceAtLeast(1L)
            var lastSpeed = 0L

            emit(
                stage = BackupStage.SLICING,
                chunkIndex = 1,
                progressFraction = 1f / totalChunks,
                statusMessage = "正在切片压缩 $displayTag..."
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
                    if (clampedChunk > highestReportedChunk) {
                        highestReportedChunk = clampedChunk
                    }
                    lastTotalBytes = totalBytes.coerceAtLeast(bytesProcessed).coerceAtLeast(1L)
                    lastSpeed = speedBytesPerSec
                    emit(
                        stage = BackupStage.SLICING,
                        chunkIndex = clampedChunk,
                        progressFraction = clampedChunk.toFloat() / safeTotal.toFloat(),
                        bytesProcessed = bytesProcessed,
                        totalBytes = lastTotalBytes,
                        speedBytesPerSec = speedBytesPerSec,
                        statusMessage = "正在封装体素块 $clampedChunk/$safeTotal · $displayTag"
                    )
                }
            }

            val nativeResult = nativeEngine.createBackup(
                manifestJson = manifest.toJsonString(),
                sourcePaths = sourcePaths,
                archiveEntries = archiveEntries,
                outputPath = outputFile.absolutePath,
                compressionLevel = settings.compressionLevel.zstdLevel,
                passphrase = if (encrypted) effectivePassphrase else null,
                cancelFlagPath = cancelFlagFile.absolutePath,
                callback = callback
            )

            if (nativeResult.cancelled || cancelFlagFile.exists()) {
                return@withContext SingleBackupOutcome(cancelled = true)
            }
            if (!nativeResult.ok) {
                return@withContext SingleBackupOutcome(
                    error = nativeResult.error ?: "Rust 引擎打包失败"
                )
            }

            // 对极小 APK 补齐平滑分片过渡，确保 4×4×4 亚克力立方体完整堆叠到 64/64
            if (highestReportedChunk < totalChunks && pacing.minSlicingStepMs > 0L) {
                val startChunk = (highestReportedChunk + 1).coerceAtLeast(1)
                val stepStride = ((totalChunks - startChunk) / 16).coerceAtLeast(1)
                var current = startChunk
                while (current <= totalChunks) {
                    emit(
                        stage = BackupStage.SLICING,
                        chunkIndex = current,
                        progressFraction = current.toFloat() / totalChunks.toFloat(),
                        bytesProcessed = lastTotalBytes,
                        totalBytes = lastTotalBytes,
                        speedBytesPerSec = lastSpeed,
                        statusMessage = "正在封装体素块 $current/$totalChunks · $displayTag"
                    )
                    delay(pacing.minSlicingStepMs)
                    if (current == totalChunks) break
                    current = (current + stepStride).coerceAtMost(totalChunks)
                }
            } else {
                emit(
                    stage = BackupStage.SLICING,
                    chunkIndex = totalChunks,
                    progressFraction = 1f,
                    bytesProcessed = lastTotalBytes,
                    totalBytes = lastTotalBytes,
                    speedBytesPerSec = lastSpeed,
                    statusMessage = "体素立方体构建完成 · $displayTag"
                )
            }

            // 若用户配置了 SAF 目录树，额外镜像同步副本（非致命降级）
            if (!settings.backupDirTreeUri.isNullOrBlank()) {
                safMirrorHelper?.mirrorArchiveToTree(outputFile, settings.backupDirTreeUri)
            }

            val finalArchivePath = nativeResult.archivePath.ifBlank { outputFile.absolutePath }
            val finalSize = if (nativeResult.archiveSize > 0L) {
                nativeResult.archiveSize
            } else {
                outputFile.length()
            }

            val record = ArchiveRecord(
                id = "u${app.userId}_${app.packageName}_$createdAt",
                packageName = app.packageName,
                appName = app.appName,
                versionName = app.versionName,
                backupMode = settings.mode,
                archivePath = finalArchivePath,
                archiveSizeBytes = finalSize,
                blake3Hash = nativeResult.blake3,
                encrypted = nativeResult.encrypted || encrypted,
                createdAtEpochMs = createdAt,
                compressionLevel = settings.compressionLevel,
                verifiedState = if (nativeResult.blake3.isNotBlank()) VerifyState.VALID else VerifyState.UNKNOWN,
                userId = app.userId,
                userLabel = app.userLabel,
                isSystemApp = app.isSystemApp,
                includesPrivateData = includesPrivateData || includesDeviceEncryptedData,
                preservesLoginMeta = preservesLoginMeta
            )
            catalogStore.upsertRecord(record)

            // 3. PACKING_BOX：完整亚克力立方体抛入卡通纸箱
            emit(
                stage = BackupStage.PACKING_BOX,
                chunkIndex = totalChunks,
                progressFraction = 1f,
                bytesProcessed = lastTotalBytes,
                totalBytes = lastTotalBytes,
                speedBytesPerSec = lastSpeed,
                statusMessage = "正在将 $displayTag 装入纸箱..."
            )
            if (pacing.packingBoxHoldMs > 0L) {
                delay(pacing.packingBoxHoldMs)
            }

            // 4. SEALING：折页合拢、封箱胶带封装并加盖 BLAKE3 校验章
            emit(
                stage = BackupStage.SEALING,
                chunkIndex = totalChunks,
                progressFraction = 1f,
                bytesProcessed = lastTotalBytes,
                totalBytes = lastTotalBytes,
                speedBytesPerSec = lastSpeed,
                statusMessage = "正在封箱并加盖 BLAKE3 校验印章..."
            )
            if (pacing.sealingHoldMs > 0L) {
                delay(pacing.sealingHoldMs)
            }

            // 5. DISPATCHING：传送带运转将纸箱送出画面
            emit(
                stage = BackupStage.DISPATCHING,
                chunkIndex = totalChunks,
                progressFraction = 1f,
                bytesProcessed = lastTotalBytes,
                totalBytes = lastTotalBytes,
                speedBytesPerSec = lastSpeed,
                statusMessage = "纸箱已封存出库 · $displayTag"
            )
            if (pacing.dispatchingHoldMs > 0L) {
                delay(pacing.dispatchingHoldMs)
            }

            SingleBackupOutcome(record = record)
        } catch (t: Throwable) {
            SingleBackupOutcome(error = t.message ?: "备份过程中出现未知错误")
        } finally {
            stagingRoot.deleteRecursively()
        }
    }

    /**
     * 校验指定归档文件的 BLAKE3 完整性（及可选加密口令验证），并更新仓库索引状态。
     *
     * @param archive 待校验的归档记录。
     * @param passphrase 可选解密口令（严禁输出到日志）。
     * @return 校验结果与提示文案。
     */
    suspend fun verifyArchive(
        archive: ArchiveRecord,
        passphrase: String?
    ): VerifyOutcome = withContext(Dispatchers.IO) {
        val file = File(archive.archivePath)
        if (!file.exists()) {
            catalogStore.updateVerifyState(archive.id, VerifyState.CORRUPTED)
            return@withContext VerifyOutcome(
                verifyState = VerifyState.CORRUPTED,
                message = "归档文件不存在，可能已被移动或删除"
            )
        }

        val result = nativeEngine.verifyArchive(
            archivePath = archive.archivePath,
            expectedBlake3 = archive.blake3Hash.takeIf { it.isNotBlank() },
            passphrase = passphrase
        )
        val state = if (result.ok && result.valid) VerifyState.VALID else VerifyState.CORRUPTED
        catalogStore.updateVerifyState(archive.id, state)

        val message = if (state == VerifyState.VALID) {
            "BLAKE3 完整性校验通过 (${result.actualBlake3.take(12)}…)"
        } else {
            result.error ?: "归档校验失败，文件可能已损坏或口令错误"
        }
        VerifyOutcome(verifyState = state, message = message)
    }

    /**
     * 还原指定归档。
     *
     * - Root 模式下：先由 Rust 解包至临时目录，按归档目标 `userId` 安装 Base+Split APK（对于预装系统应用，
     *   若系统分区签名/降级限制导致重装 APK 失败则自动跳过而不中断后续数据恢复）；
     *   随后执行 `am force-stop --user <uid>`，读取真实 `uid:gid`，恢复 CE（`data_ce` / 兼容旧 `data`）与 DE（`data_de`），
     *   对 CE 与 DE 目录均执行 `chown -R` 与 `restorecon -RF`，恢复外部 `{data,obb,media}`，
     *   最后通过 `pm grant --user <uid>` 重新授予记录的运行时权限以完整保留登录态。
     * - 无 Root 模式下：由 Rust 解包至专属还原目录，找到主 APK 后调用系统安装器（通过 `FileProvider` URI）。
     *
     * @param archive 待还原的归档记录。
     * @param activeMode 当前选中的运行模式（Root 或无 Root）。
     * @param passphrase 可选解密口令（严禁输出到日志）。
     * @param onProgress 还原进度回调（0f..1f 及实时文案）。
     * @return 还原结果与提示文案。
     */
    suspend fun restoreArchive(
        archive: ArchiveRecord,
        activeMode: BackupMode,
        passphrase: String?,
        onProgress: (Float, String) -> Unit
    ): RestoreOutcome = withContext(Dispatchers.IO) {
        val archiveFile = File(archive.archivePath)
        if (!archiveFile.exists()) {
            return@withContext RestoreOutcome(
                success = false,
                message = "归档文件不存在，无法还原"
            )
        }

        val restoreDir = File(
            workCacheDir,
            "restore_u${archive.userId}_${archive.packageName}_${System.currentTimeMillis()}"
        )
        val cancelFlag = File(workCacheDir, "restore_cancel_${System.currentTimeMillis()}.flag")
        var keepDirForSystemInstaller = false

        try {
            restoreDir.mkdirs()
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
                    onProgress((ratio * 0.55f).coerceIn(0.05f, 0.55f), "正在解包数据 ($chunkIndex/$totalChunks)...")
                }
            }

            val unpackResult = nativeEngine.restoreBackup(
                archivePath = archive.archivePath,
                targetDir = restoreDir.absolutePath,
                passphrase = passphrase,
                cancelFlagPath = cancelFlag.absolutePath,
                callback = callback
            )

            if (!unpackResult.ok) {
                return@withContext RestoreOutcome(
                    success = false,
                    message = unpackResult.error ?: "归档解包失败"
                )
            }

            val manifest = unpackResult.manifestJson?.let { ArchiveManifest.fromJsonString(it) }
                ?: File(restoreDir, "manifest.json").takeIf { it.exists() }
                    ?.let { ArchiveManifest.fromJsonString(it.readText(Charsets.UTF_8)) }

            val targetUserId = manifest?.userId ?: archive.userId
            val isSystemApp = manifest?.isSystemApp ?: archive.isSystemApp

            val apksDir = File(restoreDir, "apks")
            val apkFiles = apksDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".apk", ignoreCase = true) }
                ?.sortedBy { if (it.name == "base.apk") "" else it.name }
                .orEmpty()

            if (activeMode == BackupMode.ROOT) {
                if (apkFiles.isNotEmpty()) {
                    onProgress(0.65f, "正在为 ${archive.userLabel} 安装 ${archive.appName}...")
                    val installRes = rootShellHelper.installApksAsRoot(targetUserId, apkFiles)
                    // 预装系统应用重装 APK 可能因系统分区或版本降级被 pm 拒绝，此时跳过 APK 安装继续恢复私有数据
                    if (!installRes.isSuccess && !isSystemApp) {
                        return@withContext RestoreOutcome(
                            success = false,
                            message = "Root 安装 APK 失败: ${installRes.stderr.ifBlank { installRes.stdout }}"
                        )
                    }
                }

                val ceDir = File(restoreDir, "data_ce").takeIf { it.exists() }
                    ?: File(restoreDir, "data").takeIf { it.exists() }
                val deDir = File(restoreDir, "data_de").takeIf { it.exists() }

                if (ceDir != null || deDir != null) {
                    onProgress(0.80f, "正在恢复 CE/DE 私有数据并修复 UID/SELinux 权限...")
                    val dataRes = rootShellHelper.restorePrivateDataCeAndDe(
                        userId = targetUserId,
                        packageName = archive.packageName,
                        unpackedCeDir = ceDir,
                        unpackedDeDir = deDir
                    )
                    if (!dataRes.isSuccess) {
                        return@withContext RestoreOutcome(
                            success = false,
                            message = "恢复 CE/DE 私有数据失败: ${dataRes.stderr.ifBlank { dataRes.stdout }}"
                        )
                    }
                }

                onProgress(0.90f, "正在恢复外部存储数据...")
                rootShellHelper.restoreExternalMediaDirs(targetUserId, archive.packageName, restoreDir)

                val recordedPerms = manifest?.grantedPermissions.orEmpty()
                if (recordedPerms.isNotEmpty()) {
                    onProgress(0.95f, "正在重新授予已记录的运行时权限...")
                    rootShellHelper.regrantRuntimePermissions(targetUserId, archive.packageName, recordedPerms)
                }

                onProgress(1f, "Root 全量还原完成（已修复权限与登录态数据）")
                RestoreOutcome(
                    success = true,
                    message = "${archive.appName} (${archive.userLabel}) 已通过 Root 全量还原完成"
                )
            } else {
                val baseApk = apkFiles.firstOrNull()
                    ?: return@withContext RestoreOutcome(
                        success = false,
                        message = "归档内未找到可安装的 APK 文件"
                    )

                onProgress(0.85f, "正在拉起系统安装器...")
                val launched = apkInstallerLauncher?.invoke(baseApk) ?: false
                if (!launched) {
                    return@withContext RestoreOutcome(
                        success = false,
                        message = "无法启动系统安装器，请检查安装未知应用权限"
                    )
                }
                keepDirForSystemInstaller = true
                onProgress(1f, "已拉起系统安装器，请在系统弹窗中确认安装")
                RestoreOutcome(
                    success = true,
                    message = "已为 ${archive.appName} 拉起系统安装器"
                )
            }
        } catch (t: Throwable) {
            RestoreOutcome(
                success = false,
                message = "还原异常: ${t.message ?: t.javaClass.simpleName}"
            )
        } finally {
            cancelFlag.delete()
            if (!keepDirForSystemInstaller) {
                restoreDir.deleteRecursively()
            }
        }
    }

    /**
     * 删除本地归档文件并同步移除仓库索引记录。
     *
     * @param archive 待删除的归档记录。
     * @return 更新后的归档列表。
     */
    suspend fun deleteArchive(archive: ArchiveRecord): List<ArchiveRecord> =
        withContext(Dispatchers.IO) {
            runCatching { File(archive.archivePath).delete() }
            catalogStore.removeRecord(archive.id)
        }

    companion object {
        /**
         * 默认逻辑分片数（对应 4×4×4 亚克力体素立方体）。
         */
        const val DEFAULT_TOTAL_CHUNKS = 64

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
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(createdAtEpochMs))
            val userPrefix = if (userId == 0) "" else "u${userId}_"
            return "${userPrefix}${safePkg}_v${safeVer}_${timestamp}.cbak"
        }

        /**
         * 构造非 Root 模式下通过 [FileProvider] 拉起系统 APK 安装器的标准启动器。
         *
         * @param context 应用上下文。
         * @return 接收解包 APK 文件并返回是否成功启动安装器的函数。
         */
        fun createSystemApkInstaller(context: Context): (File) -> Boolean = { apkFile ->
            try {
                val authority = "${context.packageName}.fileprovider"
                val contentUri = FileProvider.getUriForFile(context, authority, apkFile)
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(contentUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(installIntent)
                true
            } catch (_: Throwable) {
                false
            }
        }
    }
}

/**
 * 单个应用备份的执行结果。
 *
 * @property record 成功时产出的归档记录。
 * @property cancelled 是否因用户主动取消而终止。
 * @property error 失败时的可读错误描述。
 */
data class SingleBackupOutcome(
    val record: ArchiveRecord? = null,
    val cancelled: Boolean = false,
    val error: String? = null
)
