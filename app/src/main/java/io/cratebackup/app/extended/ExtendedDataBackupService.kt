package io.cratebackup.app.extended

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.os.Process
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.util.Log
import androidx.core.content.ContextCompat
import io.cratebackup.app.data.ExtendedDataSourceStore
import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.data.ShellCommandResult
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.ExtendedBackupResult
import io.cratebackup.app.domain.ExtendedDataEstimate
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.GalleryManifest
import io.cratebackup.app.domain.GalleryManifestFolderEntry
import io.cratebackup.app.domain.MediaFolderBucket
import io.cratebackup.app.domain.MediaKind
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Root 零暂存直读相册媒体打包计划，封装了传给 `libcratebackup_cli.so` 的源路径、归档条目、
 * 扩展名白名单、排除目录与预生成的 `gallery_manifest.json` 统计信息。
 *
 * @property success 是否成功生成可直读打包的计划。
 * @property recoverableFallback 若为 `true`，表示直读计划不可用但允许安全降级到非 Root 导出链路；
 *   若为 `false`（例如用户未勾选任何文件夹或无媒体文件），应直接向用户返回 [errorMessage]。
 * @property errorMessage 失败时的中文错误说明。
 * @property sourcePaths 宿主机源目录与显式清单文件路径列表（与 [archiveEntries] 一一对应）。
 * @property archiveEntries 归档内部相对路径列表（严格兼容 `ExtendedArchiveContent.restorePhotos/restoreVideos`）。
 * @property includeExtensions 目录递归过滤扩展名白名单（小写、不含前导点号）。
 * @property excludeDirs 目录递归排除路径列表（覆盖用户取消勾选的文件夹及缩略图缓存目录）。
 * @property estimatedTotalBytes 本次直读预计处理的总字节数。
 * @property totalFiles 本次直读预计处理的文件总数。
 */
data class RootDirectMediaPlan(
    val success: Boolean,
    val recoverableFallback: Boolean = false,
    val errorMessage: String? = null,
    val sourcePaths: List<String> = emptyList(),
    val archiveEntries: List<String> = emptyList(),
    val includeExtensions: List<String> = emptyList(),
    val excludeDirs: List<String> = emptyList(),
    val estimatedTotalBytes: Long = 0L,
    val totalFiles: Int = 0
)

/**
 * 扩展个人与系统数据备份/恢复服务。
 *
 * 支持将个人数据文件与系统配置备份至 `<backupDir>/extended/`，
 * 并在具备对应运行时权限或 Root 权限时执行安全恢复：
 * - [ExtendedDataType.CONTACTS]：联系人（姓名 + 电话号码）；
 * - [ExtendedDataType.SMS]：短信记录（归档校验后通过默认短信应用角色写回系统短信 Provider）；
 * - [ExtendedDataType.CALL_LOGS]：通话记录（导出与批量回写）；
 * - [ExtendedDataType.WIFI_CONFIG]：已保存 Wi-Fi 配置（需 Root，备份/还原 `WifiConfigStore.xml`）；
 * - [ExtendedDataType.LAUNCHER_LAYOUT]：默认桌面布局（需 Root，备份/还原默认启动器的 `databases` 与 `shared_prefs`）；
 * - [ExtendedDataType.NOTES] 与 [ExtendedDataType.RECORDINGS]：用户选择的笔记或录音文件夹；
 * - [ExtendedDataType.PHOTOS] 与 [ExtendedDataType.VIDEOS]：按文件夹细选备份与恢复的相册照片、视频；
 * - 历史兼容项 [ExtendedDataType.PHOTOS_VIDEOS]：旧版合并相册归档的向后兼容入口。
 *
 * 严格隐私约束：禁止在任何日志中输出联系人姓名、手机号、短信正文、通话记录或 Wi-Fi 密码。
 *
 * @property context 应用上下文，用于访问 ContentResolver 与包管理器。
 * @property rootShellHelper Root 特权命令执行助手。
 * @property mediaFolderScanner 相册双引擎（Rust vs MediaStore）文件夹扫描器。
 */
@Suppress("DEPRECATION")
class ExtendedDataBackupService(
    private val context: Context,
    private val rootShellHelper: RootShellHelper = RootShellHelper(),
    private val mediaFolderScanner: MediaFolderScanner = MediaFolderScanner(context)
) {

    /**
     * 在 Root 模式下静默为本应用授予完整相册媒体读取权限（`pm grant` + `appops set`），
     * 彻底绕过 Android 13–15+ 运行时权限弹窗与系统「媒体选择工具」，并立即解锁 MediaStore 扫描与模糊缩略图采样。
     *
     * 若当前已具备照片与视频的完整读取权限，直接返回 `true` 而不启动 `su` 子进程。
     *
     * @param rootAvailable 当前设备是否具备可用 Root 权限（或用户已启用 Root 模式）。
     * @return 已具备完整媒体读取权限或 Root 静默授权成功时返回 `true`，否则返回 `false`。
     */
    suspend fun ensureMediaPermissionsIfRoot(rootAvailable: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (!rootAvailable) return@withContext false
        val alreadyHasFull = ExtendedArchiveContent.hasFullMediaReadPermission(context, MediaKind.PHOTOS) &&
            ExtendedArchiveContent.hasFullMediaReadPermission(context, MediaKind.VIDEOS)
        if (alreadyHasFull) return@withContext true

        val currentUserId = runCatching { Process.myUid() / 100_000 }.getOrDefault(0).coerceAtLeast(0)
        val grantedBySu = rootShellHelper.ensureMediaPermissionsViaRoot(
            packageName = context.packageName,
            userId = currentUserId
        )
        grantedBySu ||
            ExtendedArchiveContent.canReadMediaKind(context, MediaKind.PHOTOS) ||
            ExtendedArchiveContent.canReadMediaKind(context, MediaKind.VIDEOS)
    }

    /**
     * 异步并行估算全部（或指定集合）扩展数据类型的条目数量与预计备份体积。
     *
     * 当 [rootAvailable] 为 `true` 且待估算项包含相册媒体时，先串行静默执行一次 Root 媒体自授权，
     * 避免并发启动多次重复的 `su` 进程；单项估算失败或缺少权限时不会中断其他项。
     *
     * @param rootAvailable 当前设备是否已检测到可用 Root 权限。
     * @param types 需要统计的扩展数据类型列表，默认为 [ExtendedDataType.selectableEntries]。
     * @return 按 [ExtendedDataType] 索引的预计统计映射表。
     */
    suspend fun estimateAllExtendedData(
        rootAvailable: Boolean = false,
        types: List<ExtendedDataType> = ExtendedDataType.selectableEntries
    ): Map<ExtendedDataType, ExtendedDataEstimate> = withContext(Dispatchers.IO) {
        if (rootAvailable && types.any { it.isMediaType }) {
            ensureMediaPermissionsIfRoot(rootAvailable = true)
        }
        coroutineScope {
            types.map { type ->
                async {
                    type to estimateSingleExtendedData(type = type, rootAvailable = rootAvailable)
                }
            }.awaitAll().toMap(LinkedHashMap())
        }
    }

    /**
     * 异步估算单个扩展数据类型的条目数量与预计占用字节数。
     *
     * @param type 目标扩展数据类型。
     * @param rootAvailable 当前设备是否具备 Root 权限。
     * @return 结构化预计统计结果 [ExtendedDataEstimate]。
     */
    suspend fun estimateSingleExtendedData(
        type: ExtendedDataType,
        rootAvailable: Boolean = false
    ): ExtendedDataEstimate = withContext(Dispatchers.IO) {
        val startedMs = System.currentTimeMillis()
        try {
            when (type) {
                ExtendedDataType.CONTACTS -> estimateContacts(startedMs)
                ExtendedDataType.SMS -> estimateSms(startedMs)
                ExtendedDataType.CALL_LOGS -> estimateCallLogs(startedMs)
                ExtendedDataType.WIFI_CONFIG -> estimateWifiConfig(rootAvailable, startedMs)
                ExtendedDataType.LAUNCHER_LAYOUT -> estimateLauncherLayout(rootAvailable, startedMs)
                ExtendedDataType.NOTES,
                ExtendedDataType.RECORDINGS -> estimateSelectedSafFolder(type, startedMs)
                ExtendedDataType.FILES -> UserFileBackup.estimate(context, rootShellHelper)

                ExtendedDataType.PHOTOS -> estimateMediaKind(type, MediaKind.PHOTOS, rootAvailable)
                ExtendedDataType.VIDEOS -> estimateMediaKind(type, MediaKind.VIDEOS, rootAvailable)
                ExtendedDataType.PHOTOS_VIDEOS -> estimateLegacyPhotosVideos(rootAvailable, startedMs)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            Log.w(TAG, "估算扩展数据体积失败 type=${type.name}: ${t.javaClass.simpleName}")
            ExtendedDataEstimate(
                type = type,
                available = false,
                summaryText = "统计失败",
                scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L),
                errorMessage = t.message ?: t.javaClass.simpleName
            )
        }
    }

    /**
     * 为 Root 零暂存直读模式准备相册照片或视频的原生打包计划，并生成兼容恢复链路的 `gallery_manifest.json`（显式 UTF-8）。
     *
     * 整个过程仅执行毫秒级目录扫描与清单生成，**不拷贝任何照片或视频文件**；
     * 实际流式压缩与扩展名/排除目录过滤交由 `libcratebackup_cli.so` 以 `uid=0` 直读完成。
     *
     * @param kind 目标媒体分类（[MediaKind.PHOTOS] 或 [MediaKind.VIDEOS]）。
     * @param stagingRoot 本次任务用于存放轻量 `gallery_manifest.json` 的临时目录。
     * @param selectedFolders 可选的显式文件夹白名单；为 `null` 时自动遵循 [ExtendedDataSourceStore] 的排除集。
     * @return 封装源路径、归档条目、过滤条件与预计体积的 [RootDirectMediaPlan]。
     */
    suspend fun prepareRootDirectMediaPlan(
        kind: MediaKind,
        stagingRoot: File,
        selectedFolders: Set<String>? = null
    ): RootDirectMediaPlan = withContext(Dispatchers.IO) {
        ensureMediaPermissionsIfRoot(rootAvailable = true)

        if (selectedFolders != null && selectedFolders.isEmpty()) {
            return@withContext RootDirectMediaPlan(
                success = false,
                recoverableFallback = false,
                errorMessage = "未勾选任何${kind.label}文件夹"
            )
        }

        val scanResult = runCatching {
            mediaFolderScanner.scanFolders(kind = kind)
        }.getOrElse { err ->
            Log.w(TAG, "Root 直读媒体扫描失败 kind=${kind.name}: ${err.javaClass.simpleName}")
            return@withContext RootDirectMediaPlan(
                success = false,
                recoverableFallback = true,
                errorMessage = err.message ?: "扫描${kind.label}目录失败"
            )
        }

        val excludedFolders = if (selectedFolders == null) {
            ExtendedDataSourceStore.excludedMediaFolders(context, kind)
        } else {
            emptySet()
        }

        val storageRoot = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
        val storageRootPath = storageRoot?.absolutePath?.trimEnd('/') ?: "/storage/emulated/0"

        val built = buildRootDirectMediaEntries(
            kind = kind,
            scannedBuckets = scanResult.folders,
            storageRootPath = storageRootPath,
            selectedFolders = selectedFolders,
            excludedFolders = excludedFolders
        )
        if (built.selectedBuckets.isEmpty() || built.sourcePaths.isEmpty()) {
            return@withContext RootDirectMediaPlan(
                success = false,
                recoverableFallback = false,
                errorMessage = "已勾选的${kind.label}文件夹中没有可备份文件"
            )
        }

        val totalFiles = built.selectedBuckets.sumOf { it.fileCount }
        val totalBytes = built.selectedBuckets.sumOf { it.totalSizeBytes }
        val manifestFolders = built.selectedBuckets.map { bucket ->
            GalleryManifestFolderEntry(
                relativePath = ExtendedFileOperations.normalizeRelativeFolderPath(bucket.relativePath),
                displayName = bucket.displayName,
                kind = kind,
                fileCount = bucket.fileCount,
                totalSizeBytes = bucket.totalSizeBytes
            )
        }
        val selectedFolderPaths = manifestFolders.map { it.relativePath }.sorted()
        val manifest = when (kind) {
            MediaKind.PHOTOS -> GalleryManifest(
                imageCount = totalFiles,
                imageTotalBytes = totalBytes,
                authorizedImages = true,
                selectedPhotoFolders = selectedFolderPaths,
                folders = manifestFolders,
                exportedAtEpochMs = System.currentTimeMillis()
            )

            MediaKind.VIDEOS -> GalleryManifest(
                videoCount = totalFiles,
                videoTotalBytes = totalBytes,
                authorizedVideos = true,
                selectedVideoFolders = selectedFolderPaths,
                folders = manifestFolders,
                exportedAtEpochMs = System.currentTimeMillis()
            )
        }

        stagingRoot.mkdirs()
        val manifestFile = File(stagingRoot, "gallery_manifest.json")
        writeFileAtomicallyUtf8(manifestFile, manifest.toJsonString())

        val finalSources = built.sourcePaths + manifestFile.absolutePath
        val finalEntries = built.archiveEntries + "extended/gallery/gallery_manifest.json"

        RootDirectMediaPlan(
            success = true,
            recoverableFallback = false,
            sourcePaths = finalSources,
            archiveEntries = finalEntries,
            includeExtensions = ExtendedFileOperations.extensionsFor(kind),
            excludeDirs = built.excludeDirs,
            estimatedTotalBytes = totalBytes.coerceAtLeast(1L),
            totalFiles = totalFiles
        )
    }

    /**
     * 批量备份用户选中的全部扩展数据类型。
     *
     * 单项失败不会阻断其余项目的备份执行。
     *
     * @param types 需要备份的扩展数据类型集合。
     * @param backupDirPath 本地备份根目录绝对路径（将在其下创建 `extended/` 子目录）。
     * @return 按枚举声明顺序排列的单项备份结果列表。
     */
    suspend fun backupSelected(
        types: Set<ExtendedDataType>,
        backupDirPath: String
    ): List<ExtendedBackupResult> = withContext(Dispatchers.IO) {
        val ordered = ExtendedDataType.entries.filter { it in types }
        ordered.map { type -> backupSingle(type, backupDirPath) }
    }

    /**
     * 在 IO 协程中执行单项备份，Wi-Fi 和桌面操作分别跨实例互斥，失败时隐藏敏感异常，取消继续传播。
     *
     * @param type 目标扩展数据类型。
     * @param backupDirPath 本地备份根目录绝对路径。
     * @param selectedMediaFolders 可选的相册文件夹白名单（仅对 [ExtendedDataType.PHOTOS] / [ExtendedDataType.VIDEOS] 生效；
     * 为 `null` 时自动遵循 [io.cratebackup.app.data.ExtendedDataSourceStore] 持久化勾选范围）。
     * @param onProgress 可选的流式导出进度回调（用于非 Root 相册导出阶段实时上报字节数与速率）。
     * @param shouldCancel 取消状态检测回调。
     * @return 结构化备份结果 [ExtendedBackupResult]。
     */
    suspend fun backupSingle(
        type: ExtendedDataType,
        backupDirPath: String,
        selectedMediaFolders: Set<String>? = null,
        onProgress: ExtendedExportProgressCallback? = null,
        shouldCancel: () -> Boolean = { false }
    ): ExtendedBackupResult = withContext(Dispatchers.IO) {
        val extendedDir = resolveExtendedDir(backupDirPath)
        val coroutineContext = currentCoroutineContext()
        val isCancelled = { shouldCancel() || !coroutineContext.isActive }
        try {
            when (type) {
                ExtendedDataType.CONTACTS -> backupContacts(extendedDir)
                ExtendedDataType.SMS -> backupSms(extendedDir)
                ExtendedDataType.CALL_LOGS -> backupCallLogs(extendedDir)
                ExtendedDataType.WIFI_CONFIG -> wifiMutex.withLock { backupWifiConfig(extendedDir) }
                ExtendedDataType.LAUNCHER_LAYOUT -> launcherMutex.withLock { backupLauncherLayout(extendedDir) }
                ExtendedDataType.NOTES,
                ExtendedDataType.RECORDINGS -> ExtendedArchiveContent.backupSelectedFolder(context, type, extendedDir, isCancelled)
                    .toBackupResult(type, extendedDir)
                ExtendedDataType.FILES -> UserFileBackup.backup(context, extendedDir, rootShellHelper, isCancelled)
                    .toBackupResult(type, extendedDir)
                ExtendedDataType.PHOTOS -> ExtendedArchiveContent.backupPhotos(
                    context = context,
                    extendedDir = extendedDir,
                    selectedFolders = selectedMediaFolders,
                    shouldCancel = isCancelled,
                    onProgress = onProgress
                ).toBackupResult(type, extendedDir)
                ExtendedDataType.VIDEOS -> ExtendedArchiveContent.backupVideos(
                    context = context,
                    extendedDir = extendedDir,
                    selectedFolders = selectedMediaFolders,
                    shouldCancel = isCancelled,
                    onProgress = onProgress
                ).toBackupResult(type, extendedDir)
                ExtendedDataType.PHOTOS_VIDEOS -> ExtendedArchiveContent.backupGallery(
                    context = context,
                    extendedDir = extendedDir,
                    shouldCancel = isCancelled,
                    onProgress = onProgress
                ).toBackupResult(type, extendedDir)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            Log.w(TAG, "备份扩展数据失败 type=${type.name}: ${t.javaClass.simpleName}")
            ExtendedBackupResult(
                type = type,
                success = false,
                itemCount = 0,
                filePath = "",
                message = if (type == ExtendedDataType.WIFI_CONFIG || type == ExtendedDataType.LAUNCHER_LAYOUT) {
                    "${type.label}备份失败，请检查文件和存储权限"
                } else {
                    "${type.label}备份失败：${t.message ?: t.javaClass.simpleName}"
                }
            )
        }
    }

    /**
     * 批量恢复用户选中的扩展数据类型。
     *
     * @param types 需要恢复的扩展数据类型集合。
     * @param backupDirPath 本地备份根目录绝对路径。
     * @param mode 本次恢复的运行模式，Root 模式使用 Rust 写入相册文件，也可写入小米录音机目录。
     * @return 按枚举声明顺序排列的单项恢复结果列表。
     */
    suspend fun restoreSelected(
        types: Set<ExtendedDataType>,
        backupDirPath: String,
        mode: BackupMode = BackupMode.NON_ROOT
    ): List<ExtendedBackupResult> = withContext(Dispatchers.IO) {
        val ordered = ExtendedDataType.entries.filter { it in types }
        ordered.map { type -> restoreSingle(type, backupDirPath, mode = mode) }
    }

    /**
     * 在 IO 协程中执行单项恢复，Wi-Fi 和桌面操作分别跨实例互斥，失败时隐藏敏感异常，取消继续传播。
     *
     * @param type 目标扩展数据类型。
     * @param backupDirPath 本地备份根目录绝对路径。
     * @param selectedMediaFolders 可选的相册文件夹白名单（仅对 [ExtendedDataType.PHOTOS] / [ExtendedDataType.VIDEOS] 生效；
     * 为 `null` 时恢复归档内该分类的全部文件夹）。
     * @param mode 本次恢复的运行模式，Root 模式允许写入小米录音机目录。
     * @param fileRestoreTarget 仅用于文件归档的本次恢复目录，留空时使用原目录授权。
     * @param shouldCancel 取消状态检测回调。
     * @return 结构化恢复结果 [ExtendedBackupResult]。
     */
    suspend fun restoreSingle(
        type: ExtendedDataType,
        backupDirPath: String,
        selectedMediaFolders: Set<String>? = null,
        mode: BackupMode = BackupMode.NON_ROOT,
        fileRestoreTarget: Uri? = null,
        shouldCancel: () -> Boolean = { false }
    ): ExtendedBackupResult = withContext(Dispatchers.IO) {
        val extendedDir = resolveExtendedDir(backupDirPath)
        val coroutineContext = currentCoroutineContext()
        val isCancelled = { shouldCancel() || !coroutineContext.isActive }
        val rootRestoreShell = rootShellHelper.takeIf { mode == BackupMode.ROOT }
        try {
            when (type) {
                ExtendedDataType.CONTACTS -> restoreContacts(extendedDir)
                ExtendedDataType.SMS -> restoreSms(extendedDir)
                ExtendedDataType.CALL_LOGS -> restoreCallLogs(extendedDir)
                ExtendedDataType.WIFI_CONFIG -> wifiMutex.withLock { restoreWifiConfig(extendedDir) }
                ExtendedDataType.LAUNCHER_LAYOUT -> launcherMutex.withLock {
                    restoreLauncherLayout(extendedDir, isCancelled)
                }
                ExtendedDataType.FILES -> UserFileBackup.restore(context, extendedDir, fileRestoreTarget, rootShellHelper, isCancelled)
                    .toBackupResult(type, extendedDir)
                ExtendedDataType.NOTES,
                ExtendedDataType.RECORDINGS -> ExtendedArchiveContent.restoreSelectedFolder(
                    context = context,
                    type = type,
                    extendedDir = extendedDir,
                    rootShellHelper = rootRestoreShell,
                    shouldCancel = isCancelled
                ).toBackupResult(type, extendedDir)
                ExtendedDataType.PHOTOS -> ExtendedArchiveContent.restorePhotos(
                    context = context,
                    extendedDir = extendedDir,
                    selectedFolders = selectedMediaFolders,
                    rootShellHelper = rootRestoreShell,
                    shouldCancel = isCancelled
                ).toBackupResult(type, extendedDir)
                ExtendedDataType.VIDEOS -> ExtendedArchiveContent.restoreVideos(
                    context = context,
                    extendedDir = extendedDir,
                    selectedFolders = selectedMediaFolders,
                    rootShellHelper = rootRestoreShell,
                    shouldCancel = isCancelled
                ).toBackupResult(type, extendedDir)
                ExtendedDataType.PHOTOS_VIDEOS -> ExtendedArchiveContent.restoreGallery(
                    context = context,
                    extendedDir = extendedDir,
                    rootShellHelper = rootRestoreShell,
                    shouldCancel = isCancelled
                ).toBackupResult(type, extendedDir)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            Log.w(TAG, "恢复扩展数据失败 type=${type.name}: ${t.javaClass.simpleName}")
            ExtendedBackupResult(
                type = type,
                success = false,
                itemCount = 0,
                filePath = "",
                message = if (type == ExtendedDataType.WIFI_CONFIG || type == ExtendedDataType.LAUNCHER_LAYOUT) {
                    "${type.label}恢复失败，请检查文件和存储权限"
                } else {
                    "${type.label}恢复失败：${t.message ?: t.javaClass.simpleName}"
                }
            )
        }
    }

    /**
     * 检查当前进程是否已获得指定扩展数据类型的运行时权限或系统角色授权。
     * SMS 写入通过系统 `ROLE_SMS` 判定，Root 类型返回 `true` 并交由执行阶段检查 Root 可用性。
     *
     * @param type 扩展数据类型。
     * @param forWrite 是否检测写入权限（恢复场景）。
     * @return 已满足权限或角色授权返回 `true`，缺少授权返回 `false`。
     */
    fun hasPermissionFor(type: ExtendedDataType, forWrite: Boolean = false): Boolean {
        val permission = when (type) {
            ExtendedDataType.CONTACTS -> if (forWrite) {
                Manifest.permission.WRITE_CONTACTS
            } else {
                Manifest.permission.READ_CONTACTS
            }

            ExtendedDataType.SMS -> if (forWrite) {
                return SmsRestoreSupport.isDefaultSmsApp(context)
            } else {
                Manifest.permission.READ_SMS
            }

            ExtendedDataType.CALL_LOGS -> if (forWrite) {
                Manifest.permission.WRITE_CALL_LOG
            } else {
                Manifest.permission.READ_CALL_LOG
            }

            ExtendedDataType.WIFI_CONFIG,
            ExtendedDataType.LAUNCHER_LAYOUT,
            ExtendedDataType.NOTES,
            ExtendedDataType.FILES,
            ExtendedDataType.RECORDINGS -> return true
            ExtendedDataType.PHOTOS -> return forWrite ||
                ExtendedArchiveContent.canReadMediaKind(context, MediaKind.PHOTOS)
            ExtendedDataType.VIDEOS -> return forWrite ||
                ExtendedArchiveContent.canReadMediaKind(context, MediaKind.VIDEOS)
            ExtendedDataType.PHOTOS_VIDEOS -> return forWrite ||
                ExtendedArchiveContent.hasVisualReadPermission(context)
        }
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 备份联系人（姓名与全部关联电话号码）至 UTF-8 JSON 文件。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return 联系人备份结果。
     */
    private fun backupContacts(extendedDir: File): ExtendedBackupResult {
        if (!hasPermissionFor(ExtendedDataType.CONTACTS, forWrite = false)) {
            return ExtendedBackupResult(
                type = ExtendedDataType.CONTACTS,
                success = false,
                message = "缺少读取联系人权限，请先授权后再备份"
            )
        }

        val resolver = context.contentResolver
        val contactsMap = LinkedHashMap<Long, MutableContactRecord>()

        // 第一步：读取 StructuredName，收集完整姓名字段
        val nameProjection = arrayOf(
            ContactsContract.Data.CONTACT_ID,
            ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME,
            ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME
        )
        resolver.query(
            ContactsContract.Data.CONTENT_URI,
            nameProjection,
            "${ContactsContract.Data.MIMETYPE} = ?",
            arrayOf(ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE),
            null
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(ContactsContract.Data.CONTACT_ID)
            val displayIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME)
            val givenIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME)
            val familyIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME)

            while (cursor.moveToNext()) {
                if (idIdx < 0) continue
                val contactId = cursor.getLong(idIdx)
                val record = contactsMap.getOrPut(contactId) { MutableContactRecord() }
                if (displayIdx >= 0) {
                    cursor.getString(displayIdx)?.takeIf { it.isNotBlank() }?.let { record.displayName = it }
                }
                if (givenIdx >= 0) {
                    cursor.getString(givenIdx)?.takeIf { it.isNotBlank() }?.let { record.givenName = it }
                }
                if (familyIdx >= 0) {
                    cursor.getString(familyIdx)?.takeIf { it.isNotBlank() }?.let { record.familyName = it }
                }
            }
        }

        // 第二步：读取 Phone 表，补齐所有电话号码及类型标签
        val phoneProjection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE,
            ContactsContract.CommonDataKinds.Phone.LABEL
        )
        resolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            phoneProjection,
            null,
            null,
            null
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
            val displayIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numberIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            val typeIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE)
            val labelIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LABEL)

            while (cursor.moveToNext()) {
                if (idIdx < 0 || numberIdx < 0) continue
                val contactId = cursor.getLong(idIdx)
                val number = cursor.getString(numberIdx)?.trim().orEmpty()
                if (number.isEmpty()) continue

                val record = contactsMap.getOrPut(contactId) { MutableContactRecord() }
                if (record.displayName.isBlank() && displayIdx >= 0) {
                    record.displayName = cursor.getString(displayIdx)?.trim().orEmpty()
                }
                val phoneType = if (typeIdx >= 0) {
                    cursor.getInt(typeIdx)
                } else {
                    ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                }
                val phoneLabel = if (labelIdx >= 0) cursor.getString(labelIdx).orEmpty() else ""
                record.phones.add(PhoneEntry(number = number, type = phoneType, label = phoneLabel))
            }
        }

        val validContacts = contactsMap.values.filter {
            it.displayName.isNotBlank() || it.givenName.isNotBlank() || it.familyName.isNotBlank() || it.phones.isNotEmpty()
        }

        val rootObj = JSONObject().apply {
            put("type", ExtendedDataType.CONTACTS.name)
            put("exportedAtEpochMs", System.currentTimeMillis())
            put("count", validContacts.size)
            val items = JSONArray()
            validContacts.forEach { contact ->
                val obj = JSONObject().apply {
                    put("displayName", contact.displayName)
                    put("givenName", contact.givenName)
                    put("familyName", contact.familyName)
                    val phonesArr = JSONArray()
                    contact.phones.distinctBy { it.number to it.type }.forEach { phone ->
                        phonesArr.put(
                            JSONObject().apply {
                                put("number", phone.number)
                                put("type", phone.type)
                                put("label", phone.label)
                            }
                        )
                    }
                    put("phones", phonesArr)
                }
                items.put(obj)
            }
            put("items", items)
        }

        val outFile = File(extendedDir, CONTACTS_FILE_NAME)
        writeFileAtomicallyUtf8(outFile, rootObj.toString(2))
        return ExtendedBackupResult(
            type = ExtendedDataType.CONTACTS,
            success = true,
            itemCount = validContacts.size,
            filePath = outFile.absolutePath,
            message = "已备份 ${validContacts.size} 位联系人"
        )
    }

    /**
     * 在恢复任务的 IO 协程中读取 UTF-8 JSON，并逐位联系人调用 [ContentProviderOperation] 写入系统 Provider。
     * 单条写入异常按失败计数并允许后续记录继续；诊断只记录异常类型，不记录姓名或号码。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return 联系人恢复结果；至少一条成功写入时允许部分成功，全部失败时返回失败。
     */
    private fun restoreContacts(extendedDir: File): ExtendedBackupResult {
        if (!hasPermissionFor(ExtendedDataType.CONTACTS, forWrite = true)) {
            return ExtendedBackupResult(
                type = ExtendedDataType.CONTACTS,
                success = false,
                message = "缺少写入联系人权限，请先授权后再恢复"
            )
        }

        val inFile = File(extendedDir, CONTACTS_FILE_NAME)
        if (!inFile.exists() || !inFile.isFile) {
            return ExtendedBackupResult(
                type = ExtendedDataType.CONTACTS,
                success = false,
                filePath = inFile.absolutePath,
                message = "未找到联系人备份文件，请先执行备份"
            )
        }

        val root = JSONObject(inFile.readText(Charsets.UTF_8))
        val items = root.optJSONArray("items") ?: JSONArray()
        var restoredCount = 0
        var failedCount = 0
        var firstWriteFailureType: String? = null

        for (i in 0 until items.length()) {
            val obj = items.optJSONObject(i)
            if (obj == null) {
                failedCount++
                continue
            }
            val displayName = obj.optString("displayName", "").trim()
            val givenName = obj.optString("givenName", "").trim()
            val familyName = obj.optString("familyName", "").trim()
            val phonesArr = obj.optJSONArray("phones") ?: JSONArray()

            val ops = ArrayList<ContentProviderOperation>()
            ops.add(
                ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                    .build()
            )

            if (displayName.isNotEmpty() || givenName.isNotEmpty() || familyName.isNotEmpty()) {
                val nameBuilder = ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(
                        ContactsContract.Data.MIMETYPE,
                        ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE
                    )
                if (displayName.isNotEmpty()) {
                    nameBuilder.withValue(
                        ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME,
                        displayName
                    )
                }
                if (givenName.isNotEmpty()) {
                    nameBuilder.withValue(
                        ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME,
                        givenName
                    )
                }
                if (familyName.isNotEmpty()) {
                    nameBuilder.withValue(
                        ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME,
                        familyName
                    )
                }
                ops.add(nameBuilder.build())
            }

            for (p in 0 until phonesArr.length()) {
                val phoneObj = phonesArr.optJSONObject(p) ?: continue
                val number = phoneObj.optString("number", "").trim()
                if (number.isEmpty()) continue
                val phoneType = phoneObj.optInt(
                    "type",
                    ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                )
                val phoneLabel = phoneObj.optString("label", "")
                val phoneBuilder = ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(
                        ContactsContract.Data.MIMETYPE,
                        ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE
                    )
                    .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, number)
                    .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, phoneType)
                if (phoneLabel.isNotEmpty()) {
                    phoneBuilder.withValue(ContactsContract.CommonDataKinds.Phone.LABEL, phoneLabel)
                }
                ops.add(phoneBuilder.build())
            }

            if (ops.size > 1) {
                val applied = try {
                    context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
                    true
                } catch (error: Exception) {
                    if (firstWriteFailureType == null) {
                        firstWriteFailureType = error.javaClass.simpleName
                    }
                    false
                }
                if (applied) {
                    restoredCount++
                } else {
                    failedCount++
                }
            } else {
                failedCount++
            }
        }

        val totalRows = items.length()
        val success = isBatchRestoreSuccessful(totalRows, restoredCount)
        firstWriteFailureType?.let { Log.w(TAG, "联系人恢复写入失败，异常类型=$it") }
        val failureHint = firstWriteFailureType?.let { "（系统异常类型：$it）" }.orEmpty()
        val message = when {
            !success -> "恢复联系人失败：共 $totalRows 位均未写入$failureHint"
            failedCount > 0 -> "已恢复 $restoredCount/$totalRows 位联系人（$failedCount 位失败）$failureHint"
            else -> "已恢复 $restoredCount 位联系人"
        }
        return ExtendedBackupResult(
            type = ExtendedDataType.CONTACTS,
            success = success,
            itemCount = restoredCount,
            filePath = inFile.absolutePath,
            message = message
        )
    }

    /**
     * 只读导出系统短信记录至 UTF-8 JSON 文件。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return 短信备份结果。
     */
    private fun backupSms(extendedDir: File): ExtendedBackupResult {
        if (!hasPermissionFor(ExtendedDataType.SMS, forWrite = false)) {
            return ExtendedBackupResult(
                type = ExtendedDataType.SMS,
                success = false,
                message = "缺少读取短信权限，请先授权后再备份"
            )
        }

        val projection = arrayOf(
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE,
            Telephony.Sms.READ,
            Telephony.Sms.THREAD_ID
        )

        val items = JSONArray()
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            projection,
            null,
            null,
            "${Telephony.Sms.DATE} DESC"
        )?.use { cursor ->
            val addrIdx = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
            val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
            val dateIdx = cursor.getColumnIndex(Telephony.Sms.DATE)
            val typeIdx = cursor.getColumnIndex(Telephony.Sms.TYPE)
            val readIdx = cursor.getColumnIndex(Telephony.Sms.READ)
            val threadIdx = cursor.getColumnIndex(Telephony.Sms.THREAD_ID)

            while (cursor.moveToNext()) {
                val obj = JSONObject().apply {
                    put("address", if (addrIdx >= 0) cursor.getString(addrIdx).orEmpty() else "")
                    put("body", if (bodyIdx >= 0) cursor.getString(bodyIdx).orEmpty() else "")
                    put("date", if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L)
                    put("type", if (typeIdx >= 0) cursor.getInt(typeIdx) else 1)
                    put("read", if (readIdx >= 0) cursor.getInt(readIdx) else 1)
                    put("threadId", if (threadIdx >= 0) cursor.getLong(threadIdx) else 0L)
                }
                items.put(obj)
            }
        }

        val rootObj = JSONObject().apply {
            put("type", ExtendedDataType.SMS.name)
            put("exportedAtEpochMs", System.currentTimeMillis())
            put("count", items.length())
            put("items", items)
        }

        val outFile = File(extendedDir, SMS_FILE_NAME)
        writeFileAtomicallyUtf8(outFile, rootObj.toString(2))
        return ExtendedBackupResult(
            type = ExtendedDataType.SMS,
            success = true,
            itemCount = items.length(),
            filePath = outFile.absolutePath,
            message = "已导出 ${items.length()} 条短信记录"
        )
    }

    /**
     * 校验 UTF-8 短信归档、去重后逐条写入系统短信 Provider。
     *
     * 调用前要求用户已将 CrateBackup 设为默认短信应用；Provider I/O 在恢复任务的 IO 协程内执行，
     * 单条插入失败不会阻断后续记录，短信正文及号码不会写入日志。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return 实际新增、已存在跳过及失败数量；空归档可成功返回，缺少默认短信角色时明确失败。
     */
    private fun restoreSms(extendedDir: File): ExtendedBackupResult {
        if (!hasPermissionFor(ExtendedDataType.SMS, forWrite = true)) {
            return ExtendedBackupResult(
                type = ExtendedDataType.SMS,
                success = false,
                message = "写入短信库需要先将 CrateBackup 设为默认短信应用，请授权后重试"
            )
        }
        val inFile = File(extendedDir, SMS_FILE_NAME)
        if (!inFile.exists() || !inFile.isFile) {
            return ExtendedBackupResult(
                type = ExtendedDataType.SMS,
                success = false,
                filePath = inFile.absolutePath,
                message = "未找到短信备份文件，请先执行备份"
            )
        }

        val plan = SmsRestoreSupport.parseArchive(inFile.readText(Charsets.UTF_8))
        if (plan.totalCount == 0) {
            return ExtendedBackupResult(
                type = ExtendedDataType.SMS,
                success = true,
                itemCount = 0,
                filePath = inFile.absolutePath,
                message = "短信归档为空，没有需要写入的记录"
            )
        }

        val existing = queryExistingSmsIdentities()
        var firstFailureType: String? = null
        val writeResult = SmsRestoreSupport.writeDistinctRecords(
            records = plan.records,
            existingIdentities = existing
        ) { record ->
            try {
                SmsRestoreSupport.insertSms(context, record)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (firstFailureType == null) firstFailureType = error.javaClass.simpleName
                false
            }
        }
        val handledCount = writeResult.insertedCount + writeResult.duplicateCount
        val failedCount = plan.invalidCount + writeResult.failedCount
        val success = isBatchRestoreSuccessful(plan.totalCount, handledCount)
        firstFailureType?.let { Log.w(TAG, "短信 Provider 写入失败，异常类型=$it") }
        val message = buildString {
            append("已写入 ${writeResult.insertedCount} 条短信")
            if (writeResult.duplicateCount > 0) append("，跳过已存在或重复的 ${writeResult.duplicateCount} 条")
            if (failedCount > 0) append("，${failedCount} 条失败")
            if (firstFailureType != null) append("（系统异常类型：$firstFailureType）")
            append("。请在恢复完成后把默认短信应用切回原来的应用")
        }
        return ExtendedBackupResult(
            type = ExtendedDataType.SMS,
            success = success,
            itemCount = writeResult.insertedCount,
            filePath = inFile.absolutePath,
            message = message
        )
    }

    /**
     * 读取当前短信 Provider 的最小去重字段；正文仅短暂驻留内存，不落日志或额外文件。
     *
     * @return 设备现存短信的地址、正文、时间与类型集合。
     * @throws IllegalStateException 当 Provider 未返回可查询游标时抛出，避免在无法去重时继续写入。
     */
    private fun queryExistingSmsIdentities(): Set<SmsRestoreIdentity> {
        val projection = arrayOf(
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE
        )
        val identities = HashSet<SmsRestoreIdentity>()
        val cursor = context.contentResolver.query(Telephony.Sms.CONTENT_URI, projection, null, null, null)
            ?: throw IllegalStateException("系统短信 Provider 未返回查询游标")
        cursor.use {
            val addressIndex = it.getColumnIndex(Telephony.Sms.ADDRESS)
            val bodyIndex = it.getColumnIndex(Telephony.Sms.BODY)
            val dateIndex = it.getColumnIndex(Telephony.Sms.DATE)
            val typeIndex = it.getColumnIndex(Telephony.Sms.TYPE)
            while (it.moveToNext()) {
                val address = if (addressIndex >= 0) it.getString(addressIndex).orEmpty() else ""
                val body = if (bodyIndex >= 0) it.getString(bodyIndex).orEmpty() else ""
                val date = if (dateIndex >= 0) it.getLong(dateIndex).coerceAtLeast(0L) else 0L
                val type = if (typeIndex >= 0) {
                    SmsRestoreSupport.normalizedMessageType(it.getInt(typeIndex))
                } else {
                    Telephony.Sms.MESSAGE_TYPE_INBOX
                }
                identities += SmsRestoreIdentity(address, body, date, type)
            }
        }
        return identities
    }

    /**
     * 备份通话记录至 UTF-8 JSON 文件。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return 通话记录备份结果。
     */
    private fun backupCallLogs(extendedDir: File): ExtendedBackupResult {
        if (!hasPermissionFor(ExtendedDataType.CALL_LOGS, forWrite = false)) {
            return ExtendedBackupResult(
                type = ExtendedDataType.CALL_LOGS,
                success = false,
                message = "缺少读取通话记录权限，请先授权后再备份"
            )
        }

        val projection = arrayOf(
            CallLog.Calls.NUMBER,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
            CallLog.Calls.DURATION,
            CallLog.Calls.CACHED_NAME
        )

        val items = JSONArray()
        context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            projection,
            null,
            null,
            "${CallLog.Calls.DATE} DESC"
        )?.use { cursor ->
            val numIdx = cursor.getColumnIndex(CallLog.Calls.NUMBER)
            val typeIdx = cursor.getColumnIndex(CallLog.Calls.TYPE)
            val dateIdx = cursor.getColumnIndex(CallLog.Calls.DATE)
            val durIdx = cursor.getColumnIndex(CallLog.Calls.DURATION)
            val nameIdx = cursor.getColumnIndex(CallLog.Calls.CACHED_NAME)

            while (cursor.moveToNext()) {
                val obj = JSONObject().apply {
                    put("number", if (numIdx >= 0) cursor.getString(numIdx).orEmpty() else "")
                    put("type", if (typeIdx >= 0) cursor.getInt(typeIdx) else CallLog.Calls.INCOMING_TYPE)
                    put("date", if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L)
                    put("duration", if (durIdx >= 0) cursor.getLong(durIdx) else 0L)
                    put("cachedName", if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else "")
                }
                items.put(obj)
            }
        }

        val rootObj = JSONObject().apply {
            put("type", ExtendedDataType.CALL_LOGS.name)
            put("exportedAtEpochMs", System.currentTimeMillis())
            put("count", items.length())
            put("items", items)
        }

        val outFile = File(extendedDir, CALL_LOGS_FILE_NAME)
        writeFileAtomicallyUtf8(outFile, rootObj.toString(2))
        return ExtendedBackupResult(
            type = ExtendedDataType.CALL_LOGS,
            success = true,
            itemCount = items.length(),
            filePath = outFile.absolutePath,
            message = "已备份 ${items.length()} 条通话记录"
        )
    }

    /**
     * 在恢复任务的 IO 协程中读取 UTF-8 JSON，并逐条插入系统 [CallLog.Calls.CONTENT_URI]。
     * 单条写入异常按失败计数并允许后续记录继续；诊断只记录异常类型，不记录号码或通话内容。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return 通话记录恢复结果；至少一条成功写入时允许部分成功，全部失败时返回失败。
     */
    private fun restoreCallLogs(extendedDir: File): ExtendedBackupResult {
        if (!hasPermissionFor(ExtendedDataType.CALL_LOGS, forWrite = true)) {
            return ExtendedBackupResult(
                type = ExtendedDataType.CALL_LOGS,
                success = false,
                message = "缺少写入通话记录权限，请先授权后再恢复"
            )
        }

        val inFile = File(extendedDir, CALL_LOGS_FILE_NAME)
        if (!inFile.exists() || !inFile.isFile) {
            return ExtendedBackupResult(
                type = ExtendedDataType.CALL_LOGS,
                success = false,
                filePath = inFile.absolutePath,
                message = "未找到通话记录备份文件，请先执行备份"
            )
        }

        val root = JSONObject(inFile.readText(Charsets.UTF_8))
        val items = root.optJSONArray("items") ?: JSONArray()
        var restoredCount = 0
        var failedCount = 0
        var firstWriteFailureType: String? = null

        for (i in 0 until items.length()) {
            val obj = items.optJSONObject(i)
            if (obj == null) {
                failedCount++
                continue
            }
            val number = obj.optString("number", "").trim()
            if (number.isEmpty()) {
                failedCount++
                continue
            }

            val values = ContentValues().apply {
                put(CallLog.Calls.NUMBER, number)
                put(CallLog.Calls.TYPE, obj.optInt("type", CallLog.Calls.INCOMING_TYPE))
                put(CallLog.Calls.DATE, obj.optLong("date", System.currentTimeMillis()))
                put(CallLog.Calls.DURATION, obj.optLong("duration", 0L))
                val cachedName = obj.optString("cachedName", "").trim()
                if (cachedName.isNotEmpty()) {
                    put(CallLog.Calls.CACHED_NAME, cachedName)
                }
                put(CallLog.Calls.NEW, 0)
            }

            val inserted = try {
                context.contentResolver.insert(CallLog.Calls.CONTENT_URI, values) != null
            } catch (error: Exception) {
                if (firstWriteFailureType == null) {
                    firstWriteFailureType = error.javaClass.simpleName
                }
                false
            }
            if (inserted) {
                restoredCount++
            } else {
                failedCount++
            }
        }

        val totalRows = items.length()
        val success = isBatchRestoreSuccessful(totalRows, restoredCount)
        firstWriteFailureType?.let { Log.w(TAG, "通话记录恢复写入失败，异常类型=$it") }
        val failureHint = firstWriteFailureType?.let { "（系统异常类型：$it）" }.orEmpty()
        val message = when {
            !success -> "恢复通话记录失败：共 $totalRows 条均未写入$failureHint"
            failedCount > 0 -> "已恢复 $restoredCount/$totalRows 条通话记录（$failedCount 条失败）$failureHint"
            else -> "已恢复 $restoredCount 条通话记录"
        }
        return ExtendedBackupResult(
            type = ExtendedDataType.CALL_LOGS,
            success = success,
            itemCount = restoredCount,
            filePath = inFile.absolutePath,
            message = message
        )
    }

    /**
     * 在调用方 IO 协程中将系统 Wi-Fi 文件复制到本次独占的私有快照。
     * 只有源文件稳定且完整解析成功才发布归档，失败或取消时清理快照，保留旧备份。
     *
     * @param extendedDir 备份根目录下的 extended 目录，Root 不直接写入该目录。
     * @return Wi-Fi 配置备份结果，文件异常由上层转换为不含敏感信息的提示。
     */
    private suspend fun backupWifiConfig(extendedDir: File): ExtendedBackupResult {
        val type = ExtendedDataType.WIFI_CONFIG
        if (!rootShellHelper.isRootAvailable()) {
            return ExtendedBackupResult(type = type, success = false, message = "Wi-Fi 配置备份需要 Root 权限")
        }
        val wifiDir = File(extendedDir, "wifi_config")
        val destFile = File(wifiDir, WIFI_CONFIG_FILE_NAME)
        val snapshot = Files.createTempFile(context.cacheDir.toPath(), ".wifi-", ".tmp").toFile()
        try {
            val script = buildBackupWifiConfigScript(snapshot.absolutePath, Process.myUid())
            val result = rootShellHelper.execSu(script, timeoutMs = 15_000L)
            val count = if (result.isSuccess) WifiConfigSnapshot.networkCount(snapshot) else 0
            if (count == 0) {
                return ExtendedBackupResult(
                    type = type,
                    success = false,
                    filePath = destFile.absolutePath,
                    message = when {
                        result.timedOut -> "读取 Wi-Fi 配置超时，请稍后重试"
                        result.exitCode == 7 -> "系统正在更新 Wi-Fi 配置，请稍后重试"
                        else -> "未找到可读取且包含有效网络的 Wi-Fi 配置"
                    }
                )
            }
            require(!Files.isSymbolicLink(extendedDir.toPath()) && !Files.isSymbolicLink(wifiDir.toPath()))
            Files.createDirectories(wifiDir.toPath())
            WifiConfigSnapshot.publish(snapshot, destFile)
            return ExtendedBackupResult(
                type = type,
                success = true,
                itemCount = count,
                filePath = destFile.absolutePath,
                message = "已备份 Wi-Fi 配置文件（含 $count 个网络条目）"
            )
        } finally {
            snapshot.delete()
        }
    }

    /**
     * 在调用方 IO 协程中以应用权限复制并校验归档，仅允许 Root 读取已校验的独占快照。
     * 系统目录中的替换和回滚在同一个 Shell 进程中完成，退出时清理私有快照。
     *
     * @param extendedDir 已解包的 extended 目录，保持旧归档单文件路径。
     * @return Wi-Fi 配置恢复结果，不回显解析异常或 Shell 输出，取消继续向上传播。
     */
    private suspend fun restoreWifiConfig(extendedDir: File): ExtendedBackupResult {
        val type = ExtendedDataType.WIFI_CONFIG
        val wifiDir = File(extendedDir, "wifi_config")
        val srcFile = File(wifiDir, WIFI_CONFIG_FILE_NAME)
        if (Files.isSymbolicLink(extendedDir.toPath()) || Files.isSymbolicLink(wifiDir.toPath()) ||
            !Files.isRegularFile(srcFile.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            return ExtendedBackupResult(type = type, success = false, message = "未找到有效的 Wi-Fi 配置文件")
        }
        val snapshot = Files.createTempFile(context.cacheDir.toPath(), ".wifi-", ".tmp").toFile()
        try {
            WifiConfigSnapshot.copyArchive(srcFile, snapshot)
            if (WifiConfigSnapshot.networkCount(snapshot) == 0) {
                return ExtendedBackupResult(type = type, success = false, message = "Wi-Fi 配置损坏或不含有效网络，已停止恢复")
            }
            if (!rootShellHelper.isRootAvailable()) {
                return ExtendedBackupResult(type = type, success = false, message = "Wi-Fi 配置恢复需要 Root 权限")
            }
            val script = buildRestoreWifiConfigScript(snapshot.absolutePath)
            val result = rootShellHelper.execSu(script, timeoutMs = 15_000L)
            return ExtendedBackupResult(
                type = type,
                success = result.isSuccess,
                itemCount = if (result.isSuccess) 1 else 0,
                filePath = srcFile.absolutePath,
                message = when {
                    result.isSuccess -> "已恢复 Wi-Fi 配置文件（开关一次 Wi-Fi 或重启后生效）"
                    result.timedOut -> "恢复 Wi-Fi 配置超时，请检查系统网络设置"
                    result.exitCode == 7 -> "系统正在更新 Wi-Fi 配置，请稍后重试"
                    result.exitCode == 9 -> "恢复 Wi-Fi 配置失败，无法确认回滚结果，请检查系统网络设置"
                    else -> "恢复 Wi-Fi 配置失败（退出码 ${result.exitCode}）"
                }
            )
        } finally {
            snapshot.delete()
        }
    }

    /**
     * 在调用方 IO 协程中导出主用户默认桌面的 CE 和 DE 数据库及偏好设置。
     * 每次使用独立暂存目录，复制失败不替换旧布局，文件异常交给上层统一报告。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return 桌面布局备份结果。
     */
    private suspend fun backupLauncherLayout(extendedDir: File): ExtendedBackupResult {
        if (!rootShellHelper.isRootAvailable()) {
            return ExtendedBackupResult(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                success = false,
                message = "桌面布局备份需要 Root 权限"
            )
        }

        val launcherPkg = resolveDefaultLauncherPackage()
        if (launcherPkg == null || !RootShellHelper.isValidPackageName(launcherPkg)) {
            return ExtendedBackupResult(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                success = false,
                message = "未能识别当前系统默认桌面应用包名"
            )
        }

        val layoutRoot = File(extendedDir, "launcher_layout")
        val pkgDir = File(layoutRoot, launcherPkg)
        require(!Files.isSymbolicLink(extendedDir.toPath()) && !Files.isSymbolicLink(layoutRoot.toPath()))
        Files.createDirectories(layoutRoot.toPath())
        val stageDir = Files.createTempDirectory(layoutRoot.toPath(), ".${launcherPkg}.stage-").toFile()
        try {
            val script = buildBackupLauncherLayoutScript(launcherPkg, stageDir.absolutePath, Process.myUid())
            val result = rootShellHelper.execSu(script, timeoutMs = 30_000L)
            // 失败目录可能残留链接或不完整数据库，禁止继续统计或发布。
            val fileCount = if (result.isSuccess) countLauncherFiles(stageDir) else 0
            if (fileCount == 0) {
                return ExtendedBackupResult(
                    type = ExtendedDataType.LAUNCHER_LAYOUT,
                    success = false,
                    filePath = pkgDir.absolutePath,
                    message = when {
                        result.timedOut -> "桌面布局复制超时，请稍后重试"
                        result.exitCode == 7 -> "桌面布局正在变化，请停止调整布局后重试"
                        !result.isSuccess -> "桌面布局复制失败，请检查 Root 授权（退出码 ${result.exitCode}）"
                        else -> "默认桌面的 CE 和 DE 目录中均未找到可备份的布局文件"
                    }
                )
            }
            val meta = JSONObject().apply {
                put("launcherPackage", launcherPkg)
                put("exportedAtEpochMs", System.currentTimeMillis())
                put("fileCount", fileCount)
            }
            publishLauncherLayout(stageDir, pkgDir, meta.toString(2))
            return ExtendedBackupResult(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                success = true,
                itemCount = fileCount,
                filePath = pkgDir.absolutePath,
                message = "已备份默认桌面（$launcherPkg）布局配置，共 $fileCount 个文件"
            )
        } finally {
            deleteLauncherTree(stageDir)
        }
    }

    /**
     * 在调用方 IO 协程中恢复默认桌面的 CE 和 DE 布局，并修复属主与 SELinux 上下文。
     * 在布局互斥锁内核对当前桌面、非空文件及元数据计数，读取异常由上层脱敏处理。
     * 进入 Root 事务后等待双区发布或回滚结束，避免协程取消时强杀正在切换目录的进程。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @param isCancelled 进入不可中断的事务前检查调用方的取消请求。
     * @return 仅在脚本确认发布、内容复核和清理全部完成时返回成功。
     */
    private suspend fun restoreLauncherLayout(extendedDir: File, isCancelled: () -> Boolean): ExtendedBackupResult {
        if (!rootShellHelper.isRootAvailable()) {
            return ExtendedBackupResult(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                success = false,
                message = "桌面布局恢复需要 Root 权限"
            )
        }

        val layoutRoot = File(extendedDir, "launcher_layout")
        val metaFile = File(layoutRoot, LAUNCHER_META_FILE_NAME)
        if (Files.isSymbolicLink(extendedDir.toPath()) || Files.isSymbolicLink(layoutRoot.toPath()) ||
            !Files.isRegularFile(metaFile.toPath(), LinkOption.NOFOLLOW_LINKS) || metaFile.length() !in 1L..65536L
        ) {
            return ExtendedBackupResult(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                success = false,
                filePath = metaFile.absolutePath,
                message = "未找到桌面布局备份记录，请先执行备份"
            )
        }

        val meta = try {
            JSONObject(metaFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            return ExtendedBackupResult(type = ExtendedDataType.LAUNCHER_LAYOUT, success = false, message = "桌面布局备份记录损坏")
        }
        val launcherPkg = meta.optString("launcherPackage", "").trim()
        if (!RootShellHelper.isValidPackageName(launcherPkg)) {
            return ExtendedBackupResult(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                success = false,
                filePath = metaFile.absolutePath,
                message = "桌面布局备份元数据损坏（包名无效）"
            )
        }

        // 归档来自外部目录时不能仅凭元数据决定以 Root 身份覆盖哪个应用。
        if (launcherPkg != resolveDefaultLauncherPackage()) {
            return ExtendedBackupResult(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                success = false,
                message = "当前默认桌面与备份不一致，请切换到原桌面后重试"
            )
        }
        val srcDir = File(layoutRoot, launcherPkg)
        val restoredFiles = if (Files.isDirectory(srcDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            countLauncherFiles(srcDir)
        } else {
            0
        }
        // 老归档可以没有计数；提供了计数就必须匹配，避免部分解包后清空设备布局。
        if (restoredFiles == 0 || (meta.has("fileCount") && meta.optInt("fileCount", -1) != restoredFiles)) {
            return ExtendedBackupResult(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                success = false,
                filePath = srcDir.absolutePath,
                message = "桌面布局文件缺失或数量不符，已停止恢复"
            )
        }

        val script = buildRestoreLauncherLayoutScript(launcherPkg, srcDir.absolutePath)
        val timeout = RootShellHelper.estimateRestoreTimeoutMs(listOf(srcDir))
        if (isCancelled()) {
            return ExtendedBackupResult(type = ExtendedDataType.LAUNCHER_LAYOUT, success = false, message = "已取消桌面布局恢复")
        }
        // 强杀 su 可能跳过 EXIT 回滚，等待脚本报告确定的终态再释放互斥锁。
        val result = withContext(NonCancellable) { rootShellHelper.execSu(script, timeoutMs = timeout) }
        val failure = launcherRestoreFailure(result)
        return ExtendedBackupResult(
            type = ExtendedDataType.LAUNCHER_LAYOUT,
            success = failure == null,
            itemCount = if (failure == null) restoredFiles else 0,
            filePath = srcDir.absolutePath,
            message = failure ?: "已核验并恢复桌面（$launcherPkg）布局文件，请返回桌面查看"
        )
    }

    /**
     * 在调用方 IO 协程中仅解析主用户默认桌面，拒绝选择器和本应用，避免跨用户操作或强停自身。
     *
     * @return 默认桌面应用包名，无法安全识别时返回 `null`。
     */
    private fun resolveDefaultLauncherPackage(): String? {
        // 脚本固定访问用户 0 的 CE 和 DE，不能将其他用户解析出的默认桌面套用到这两个目录。
        if (Process.myUid() / 100_000 != 0) return null
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = runCatching {
            context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull()
        val pkg = resolved?.activityInfo?.packageName?.trim()
        if (pkg.isNullOrBlank() || pkg == "android" || pkg == context.packageName) return null
        return pkg
    }

    /**
     * 解析并确保 `<backupDir>/extended/` 目录存在。
     *
     * @param backupDirPath 备份根目录路径。
     * @return 已创建的 `extended` 目录对象。
     */
    private fun resolveExtendedDir(backupDirPath: String): File {
        val baseDir = backupDirPath.trim()
            .takeIf { it.isNotEmpty() }
            ?.let { File(it) }
            ?: (context.getExternalFilesDir("CrateBackups") ?: File(context.filesDir, "CrateBackups"))
        return File(baseDir, "extended").apply { mkdirs() }
    }

    /**
     * 将内部目录/媒体操作结果转换为对外统一的 [ExtendedBackupResult]。
     *
     * @param type 对应的扩展数据类型。
     * @param extendedDir 扩展备份根目录；仅成功时填充为结果路径。
     * @return 结构化备份或恢复结果。
     */
    private fun ExtendedContentResult.toBackupResult(type: ExtendedDataType, extendedDir: File) = ExtendedBackupResult(
        type = type,
        success = success,
        itemCount = itemCount,
        filePath = if (success) extendedDir.absolutePath else "",
        message = message
    )

    /**
     * 以 `.tmp` 临时文件 + 原子重命名策略显式按 UTF-8 写入文本文件，避免中途中断产生残缺 JSON。
     *
     * @param targetFile 最终落盘文件。
     * @param content UTF-8 文本内容。
     * @throws java.io.IOException 当写入或替换目标文件失败时抛出。
     */
    private fun writeFileAtomicallyUtf8(targetFile: File, content: String) {
        ExtendedArchiveContent.writeTextAtomicallyUtf8(targetFile, content)
    }

    /**
     * 在布局互斥锁内发布目录和 UTF-8 元数据。先写好临时元数据，保留旧目录直到元数据切换成功。
     *
     * @param stageDir 本次已完成核验的暂存目录，由调用方清理。
     * @param targetDir 默认桌面包对应的正式目录，不影响其他包。
     * @param metadata 已序列化的布局元数据。
     * @return 成功时正常返回，移动失败时尝试还原旧目录并抛出异常，回滚失败保留旧副本。
     */
    private fun publishLauncherLayout(stageDir: File, targetDir: File, metadata: String) {
        val root = requireNotNull(targetDir.parentFile)
        val old = File(root, ".${targetDir.name}.bak-${UUID.randomUUID()}")
        val temporary = Files.createTempFile(root.toPath(), ".launcher-", ".tmp")
        try {
            temporary.toFile().writeText(metadata, Charsets.UTF_8)
            val existing = Files.exists(targetDir.toPath(), LinkOption.NOFOLLOW_LINKS)
            if (existing) {
                require(Files.isDirectory(targetDir.toPath(), LinkOption.NOFOLLOW_LINKS))
                movePathAtomically(targetDir, old)
            }
            try {
                movePathAtomically(stageDir, targetDir)
                Files.move(
                    temporary,
                    File(root, LAUNCHER_META_FILE_NAME).toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (failure: Exception) {
                if (!stageDir.exists()) movePathAtomically(targetDir, stageDir)
                if (existing && !targetDir.exists()) movePathAtomically(old, targetDir)
                throw failure
            }
            if (existing) deleteLauncherTree(old)
        } finally {
            temporary.toFile().delete()
        }
    }

    /**
     * 在调用方 IO 协程中清理私有暂存或旧副本，使用默认不跟随符号链接的遍历，避免越界删除。
     *
     * @param dir 本次创建并独占的临时目录。
     * @return 无返回值，已移走或权限不足时结束清理，保留原操作结果。
     */
    private fun deleteLauncherTree(dir: File) {
        if (!Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        runCatching {
            Files.walk(dir.toPath()).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    /**
     * 将文件或空目标位置执行原子移动，文件系统不支持 `ATOMIC_MOVE` 时回退至普通移动。
     *
     * @param source 源路径。
     * @param target 目标路径。
     */
    private fun movePathAtomically(source: File, target: File) {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath())
        }
    }

    /**
     * 在调用方 IO 协程内按旧 CE 路径及可选 user_de 路径统计布局，忽略无关目录，拒绝链接和特殊文件。
     *
     * @param dir 包名对应的归档或暂存根目录。
     * @return 允许恢复的常规文件总数，全部为空文件时返回零，不安全路径或读取异常阻止提交。
     */
    private fun countLauncherFiles(dir: File): Int {
        require(Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS))
        var count = 0
        var hasData = false
        for (base in listOf(dir, File(dir, "user_de"))) {
            if (Files.notExists(base.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
            require(Files.isDirectory(base.toPath(), LinkOption.NOFOLLOW_LINKS))
            for (folder in launcherFolders) {
                val path = File(base, folder).toPath()
                if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) continue
                require(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                Files.walk(path).use { paths ->
                    paths.forEach { entry ->
                        if (!Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                            require(Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS))
                            if (!hasData && Files.size(entry) > 0L) hasData = true
                            count++
                        }
                    }
                }
            }
        }
        return if (hasData) count else 0
    }

    /**
     * 联系人电话号码内部条目模型。
     *
     * @property number 电话号码字符串。
     * @property type 电话号码类型常量。
     * @property label 自定义标签。
     */
    private data class PhoneEntry(
        val number: String,
        val type: Int,
        val label: String
    )

    /**
     * 聚合单个联系人姓名与电话列表的可变构建记录。
     */
    private class MutableContactRecord(
        var displayName: String = "",
        var givenName: String = "",
        var familyName: String = "",
        val phones: MutableList<PhoneEntry> = ArrayList()
    )

    /**
     * 估算联系人条目数与导出 JSON 预计字节数。
     *
     * @param startedMs 统计起始时间戳（毫秒）。
     * @return 联系人预计统计结果。
     */
    private fun estimateContacts(startedMs: Long): ExtendedDataEstimate {
        if (!hasPermissionFor(ExtendedDataType.CONTACTS, forWrite = false)) {
            return ExtendedDataEstimate(
                type = ExtendedDataType.CONTACTS,
                available = false,
                permissionRequired = true,
                summaryText = "需授予通讯录读取权限",
                scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            )
        }
        val count = context.contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts._ID),
            null,
            null,
            null
        )?.use { it.count } ?: 0
        return ExtendedDataEstimate(
            type = ExtendedDataType.CONTACTS,
            itemCount = count,
            estimatedSizeBytes = count.toLong() * ESTIMATED_BYTES_PER_CONTACT,
            available = true,
            summaryText = "$count 位联系人",
            scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        )
    }

    /**
     * 估算短信条数与导出 JSON 预计字节数。
     *
     * @param startedMs 统计起始时间戳（毫秒）。
     * @return 短信预计统计结果。
     */
    private fun estimateSms(startedMs: Long): ExtendedDataEstimate {
        if (!hasPermissionFor(ExtendedDataType.SMS, forWrite = false)) {
            return ExtendedDataEstimate(
                type = ExtendedDataType.SMS,
                available = false,
                permissionRequired = true,
                summaryText = "需授予短信读取权限",
                scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            )
        }
        val count = context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms._ID),
            null,
            null,
            null
        )?.use { it.count } ?: 0
        return ExtendedDataEstimate(
            type = ExtendedDataType.SMS,
            itemCount = count,
            estimatedSizeBytes = count.toLong() * ESTIMATED_BYTES_PER_SMS,
            available = true,
            summaryText = "$count 条短信",
            scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        )
    }

    /**
     * 估算通话记录条数与导出 JSON 预计字节数。
     *
     * @param startedMs 统计起始时间戳（毫秒）。
     * @return 通话记录预计统计结果。
     */
    private fun estimateCallLogs(startedMs: Long): ExtendedDataEstimate {
        if (!hasPermissionFor(ExtendedDataType.CALL_LOGS, forWrite = false)) {
            return ExtendedDataEstimate(
                type = ExtendedDataType.CALL_LOGS,
                available = false,
                permissionRequired = true,
                summaryText = "需授予通话记录读取权限",
                scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            )
        }
        val count = context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls._ID),
            null,
            null,
            null
        )?.use { it.count } ?: 0
        return ExtendedDataEstimate(
            type = ExtendedDataType.CALL_LOGS,
            itemCount = count,
            estimatedSizeBytes = count.toLong() * ESTIMATED_BYTES_PER_CALL_LOG,
            available = true,
            summaryText = "$count 条通话记录",
            scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        )
    }

    /**
     * 在调用方 IO 协程中按备份同一规则选择 Wi-Fi 文件，Root 统计失败时标记不可用。
     *
     * @param rootAvailable 设备是否具备 Root 权限。
     * @param startedMs 统计起始时间戳（毫秒）。
     * @return Wi-Fi 配置预计统计结果。
     */
    private suspend fun estimateWifiConfig(rootAvailable: Boolean, startedMs: Long): ExtendedDataEstimate {
        if (!rootAvailable) {
            return ExtendedDataEstimate(
                type = ExtendedDataType.WIFI_CONFIG,
                available = false,
                summaryText = "需要 Root 权限",
                scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            )
        }
        val script = selectWifiTarget(false) + $$"""[ -f "$TARGET" ] && stat -c '%s' "$TARGET" """
        val res = rootShellHelper.execSu(script, timeoutMs = 5_000L)
        val bytes = res.stdout.trim().toLongOrNull()?.takeIf { res.isSuccess && it in 1L..WifiConfigSnapshot.MAX_BYTES } ?: 0L
        return ExtendedDataEstimate(
            type = ExtendedDataType.WIFI_CONFIG,
            itemCount = if (bytes > 0L) 1 else 0,
            estimatedSizeBytes = bytes,
            available = bytes > 0L,
            summaryText = if (bytes > 0L) "配置文件已就绪" else "未检测到 Wi-Fi 配置文件",
            scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        )
    }

    /**
     * 在调用方 IO 协程中通过 Root 统计默认桌面 CE 和 DE 布局目录，缺少权限或统计失败时标记不可用。
     *
     * @param rootAvailable 设备是否具备 Root 权限。
     * @param startedMs 统计起始时间戳（毫秒）。
     * @return 桌面布局预计统计结果。
     */
    private suspend fun estimateLauncherLayout(rootAvailable: Boolean, startedMs: Long): ExtendedDataEstimate {
        if (!rootAvailable) {
            return ExtendedDataEstimate(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                available = false,
                summaryText = "需要 Root 权限",
                scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            )
        }
        val launcherPkg = resolveDefaultLauncherPackage()
            ?: return ExtendedDataEstimate(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                available = false,
                summaryText = "未识别默认桌面",
                scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            )
        if (!RootShellHelper.isValidPackageName(launcherPkg)) {
            return ExtendedDataEstimate(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                available = false,
                summaryText = "默认桌面包名异常",
                scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            )
        }
        val script = buildEstimateLauncherLayoutScript(launcherPkg)
        val res = rootShellHelper.execSu(script, timeoutMs = 5_000L)
        val kib = res.stdout.trim().lines().firstOrNull()?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val bytes = kib * 1024L
        return ExtendedDataEstimate(
            type = ExtendedDataType.LAUNCHER_LAYOUT,
            itemCount = if (bytes > 0L) 1 else 0,
            estimatedSizeBytes = bytes,
            available = res.isSuccess && bytes > 0L,
            summaryText = if (res.isSuccess && bytes > 0L) "默认桌面配置" else "未检测到可读取的桌面布局",
            scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        )
    }

    /**
     * 估算用户通过 SAF 选择的笔记或录音来源文件夹的文件数与体积。
     *
     * @param type 目标类型（[ExtendedDataType.NOTES] 或 [ExtendedDataType.RECORDINGS]）。
     * @param startedMs 统计起始时间戳（毫秒）。
     * @return 来源文件夹预计统计结果。
     */
    private fun estimateSelectedSafFolder(type: ExtendedDataType, startedMs: Long): ExtendedDataEstimate {
        val estimate = ExtendedArchiveContent.estimateSelectedFolder(context, type)
        val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        if (!estimate.configured) {
            return ExtendedDataEstimate(
                type = type,
                available = false,
                summaryText = "未选择来源文件夹",
                scanElapsedMs = elapsed
            )
        }
        if (!estimate.readable) {
            return ExtendedDataEstimate(
                type = type,
                available = false,
                permissionRequired = true,
                summaryText = "来源文件夹读取权限已失效，请重新选择",
                scanElapsedMs = elapsed
            )
        }
        return ExtendedDataEstimate(
            type = type,
            itemCount = estimate.fileCount,
            estimatedSizeBytes = estimate.totalSizeBytes,
            available = true,
            summaryText = "${estimate.fileCount} 个文件",
            scanElapsedMs = elapsed
        )
    }

    /**
     * 通过双引擎 [MediaFolderScanner] 扫描并估算相册照片或视频的文件夹分桶、条目数与总大小。
     *
     * 当 [rootAvailable] 为 `true` 且当前尚未具备完整读取权限时，自动通过 Root 静默补齐权限，
     * 避免触发系统「媒体选择工具」弹窗。
     *
     * @param type 对应的扩展数据类型（[ExtendedDataType.PHOTOS] 或 [ExtendedDataType.VIDEOS]）。
     * @param kind 目标媒体分类。
     * @param rootAvailable 当前设备是否具备可用 Root 权限。
     * @return 包含全部文件夹分桶、扫描引擎与耗时的 [ExtendedDataEstimate]。
     */
    private suspend fun estimateMediaKind(
        type: ExtendedDataType,
        kind: MediaKind,
        rootAvailable: Boolean = false
    ): ExtendedDataEstimate {
        if (rootAvailable && !ExtendedArchiveContent.hasFullMediaReadPermission(context, kind)) {
            ensureMediaPermissionsIfRoot(rootAvailable = true)
        }
        if (!hasPermissionFor(type, forWrite = false)) {
            return ExtendedDataEstimate(
                type = type,
                available = false,
                permissionRequired = true,
                summaryText = "需授予${kind.label}访问权限"
            )
        }
        val scanResult = mediaFolderScanner.scanFolders(kind = kind)
        val unit = if (kind == MediaKind.PHOTOS) "张" else "个"
        return ExtendedDataEstimate(
            type = type,
            itemCount = scanResult.totalFileCount,
            estimatedSizeBytes = scanResult.totalSizeBytes,
            available = true,
            summaryText = "${scanResult.folders.size} 个文件夹 · ${scanResult.totalFileCount} $unit",
            mediaFolders = scanResult.folders,
            scanEngine = scanResult.engineUsed,
            scanElapsedMs = scanResult.elapsedMs,
            fallbackReason = scanResult.fallbackReason
        )
    }

    /**
     * 兼容历史 [ExtendedDataType.PHOTOS_VIDEOS] 合并项的估算入口。
     *
     * @param rootAvailable 当前设备是否具备可用 Root 权限。
     * @param startedMs 统计起始时间戳（毫秒）。
     * @return 合并后的相册预计统计结果。
     */
    private suspend fun estimateLegacyPhotosVideos(
        rootAvailable: Boolean,
        startedMs: Long
    ): ExtendedDataEstimate {
        val photos = estimateMediaKind(ExtendedDataType.PHOTOS, MediaKind.PHOTOS, rootAvailable)
        val videos = estimateMediaKind(ExtendedDataType.VIDEOS, MediaKind.VIDEOS, rootAvailable)
        return ExtendedDataEstimate(
            type = ExtendedDataType.PHOTOS_VIDEOS,
            itemCount = photos.itemCount + videos.itemCount,
            estimatedSizeBytes = photos.estimatedSizeBytes + videos.estimatedSizeBytes,
            available = photos.available || videos.available,
            permissionRequired = photos.permissionRequired && videos.permissionRequired,
            summaryText = "照片 ${photos.itemCount} 张 · 视频 ${videos.itemCount} 个",
            mediaFolders = photos.mediaFolders + videos.mediaFolders,
            scanEngine = photos.scanEngine ?: videos.scanEngine,
            scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        )
    }

    /**
     * Root 直读媒体目录映射中间结构（供生产路径与 JVM 单元测试共享）。
     *
     * @property selectedBuckets 经过文件夹过滤后的已选分桶列表。
     * @property sourcePaths 去重祖孙重叠后的宿主机源目录路径列表。
     * @property archiveEntries 与 [sourcePaths] 一一对应的归档内相对路径列表。
     * @property excludeDirs 传给原生 CLI 的目录排除路径列表。
     */
    internal data class BuiltRootDirectMediaEntries(
        val selectedBuckets: List<MediaFolderBucket>,
        val sourcePaths: List<String>,
        val archiveEntries: List<String>,
        val excludeDirs: List<String>
    )

    companion object {
        private const val TAG = "CrateBackup.Extended"
        private const val CONTACTS_FILE_NAME = "contacts.json"
        private const val SMS_FILE_NAME = "sms.json"
        private const val CALL_LOGS_FILE_NAME = "call_logs.json"
        private const val WIFI_CONFIG_FILE_NAME = "WifiConfigStore.xml"
        private const val LAUNCHER_META_FILE_NAME = "launcher_meta.json"
        /** 只有两个区域均已复核并清理完成时，Root 脚本才在标准输出中单独打印此行。 */
        private const val LAUNCHER_RESTORED = "@@LAUNCHER_RESTORED"
        private const val WIFI_APEX_PATH = "/data/misc/apexdata/com.android.wifi/WifiConfigStore.xml"
        private const val WIFI_LEGACY_PATH = "/data/misc/wifi/WifiConfigStore.xml"
        private const val WIFI_APEX_DIR = "/data/misc/apexdata/com.android.wifi"
        private const val ESTIMATED_BYTES_PER_CONTACT = 384L
        private const val ESTIMATED_BYTES_PER_SMS = 280L
        private const val ESTIMATED_BYTES_PER_CALL_LOG = 200L

        /** 跨服务实例串行执行本进程内的 Wi-Fi 备份和恢复，避免多个操作互相覆盖回滚副本。 */
        private val wifiMutex = Mutex()

        /** 防止本进程多实例并发切换桌面目录或交叉读取归档元数据。 */
        private val launcherMutex = Mutex()

        /**
         * 判断联系人或通话记录批量恢复是否可视为成功。
         *
         * 备份记录数为 0 时视为成功空操作；记录数大于 0 但全部失败时必须返回 `false`。
         *
         * @param totalRows 备份文件中的总记录数。
         * @param restoredRows 实际写入成功的记录数。
         * @return 成功状态。
         */
        internal fun isBatchRestoreSuccessful(totalRows: Int, restoredRows: Int): Boolean =
            totalRows == 0 || restoredRows > 0

        /**
         * 只在系统固定目录间选择配置，优先已有 APEX 文件，其次为已有旧版文件。
         * 源路径及所属目录均禁止符号链接，恢复时仅在两个文件均不存在时按现有目录新建。
         *
         * @param allowCreate 是否允许选择尚未创建的目标文件。
         * @return 设置 TARGET 的 Shell 片段，找不到安全路径时退出，不执行 I/O。
         */
        private fun selectWifiTarget(allowCreate: Boolean): String = buildString {
            val apex = RootShellHelper.quoteShellArg(WIFI_APEX_PATH)
            val legacy = RootShellHelper.quoteShellArg(WIFI_LEGACY_PATH)
            append("if [ -e $apex ] || [ -L $apex ]; then TARGET=$apex; ")
            append("elif [ -e $legacy ] || [ -L $legacy ]; then TARGET=$legacy; ")
            if (allowCreate) {
                append("elif [ -d ${RootShellHelper.quoteShellArg(WIFI_APEX_DIR)} ]; then TARGET=$apex; ")
                append("else TARGET=$legacy; fi; ")
            } else {
                append("else exit 2; fi; ")
            }
            append($$"""[ ! -L "$TARGET" ] && [ ! -L "${TARGET%/*}" ] || exit 6; """)
        }

        /**
         * 构建 Root 备份命令，读取前后对照源文件标识、摘要和实际复制内容。
         * 仅写调用方预先创建的私有文件，系统变动时返回 7，禁止输出内容或摘要。
         *
         * @param destPath 本次独占的私有暂存文件绝对路径。
         * @param callerUid 调用应用进程 UID。
         * @return 可交给 su 执行的命令，构建过程无 I/O，属主或权限不符时拒绝发布。
         */
        internal fun buildBackupWifiConfigScript(destPath: String, callerUid: Int): String {
            require(callerUid > 0)
            val dest = RootShellHelper.quoteShellArg(destPath)
            return $$"""
                set -e; umask 077
                $${selectWifiTarget(false)}
                SRC="$TARGET"
                DST=$$dest
                [ -f "$SRC" ] && [ -s "$SRC" ] && [ -f "$DST" ] && [ ! -L "$DST" ] || exit 2
                [ "$(stat -c '%u:%h' "$DST")" = "$$callerUid:1" ] || exit 6
                [ "$(stat -c '%s' "$SRC")" -le $${WifiConfigSnapshot.MAX_BYTES} ] || exit 6
                BEFORE=$(stat -c '%d:%i:%s:%Y:%Z' "$SRC")
                HASH=$(sha256sum < "$SRC")
                cp "$SRC" "$DST"
                [ "$BEFORE" = "$(stat -c '%d:%i:%s:%Y:%Z' "$SRC")" ] || exit 7
                [ -n "$HASH" ] && [ "$HASH" = "$(sha256sum < "$SRC")" ] || exit 7
                [ "$HASH" = "$(sha256sum < "$DST")" ] || exit 7
                $${selectWifiTarget(false)}
                [ "$TARGET" = "$SRC" ] && [ ! -e "$SRC.bak" ] && [ ! -e "$SRC.new" ] || exit 7
                (chown $$callerUid:$$callerUid "$DST" 2>/dev/null || true)
                chmod 600 "$DST"
                (restorecon -F "$DST" 2>/dev/null || true)
                [ "$(stat -c '%u:%g:%a' "$DST")" = "$$callerUid:$$callerUid:600" ] || exit 8
            """.trimIndent()
        }

        /**
         * 生成同目录暂存与原子替换命令。优先继承现有配置的 UID 和 GID，首次创建使用系统属主。
         * 用硬链接保留原文件及其安全属性，无法保留时不替换。退出时仅回滚本次写入的文件，
         * 避免覆盖系统服务并发写入的新版本，回滚失败保留原副本并返回 9。
         *
         * @param srcPath 应用已完整校验的私有快照绝对路径。
         * @return 交给单个 Root 进程执行的命令，构建过程无 I/O，权限、标签或内容核验失败均不提交。
         */
        internal fun buildRestoreWifiConfigScript(srcPath: String): String {
            val src = RootShellHelper.quoteShellArg(srcPath)
            return $$"""
                set -e; umask 077
                $${selectWifiTarget(true)}
                SRC=$$src
                [ -f "$SRC" ] && [ -s "$SRC" ] && [ ! -L "$SRC" ] || exit 6
                [ ! -e "$TARGET.bak" ] && [ ! -e "$TARGET.new" ] || exit 7
                OWNER=1000:1000; ORIGINAL=; LINKED=0; SWITCHING=0; COMMITTED=0
                if [ -e "$TARGET" ]; then
                    [ -f "$TARGET" ] || exit 6
                    OWNER=$(stat -c '%u:%g' "$TARGET")
                    ORIGINAL=$(stat -c '%d:%i:%s:%Y' "$TARGET")
                    OLD_HASH=$(sha256sum < "$TARGET")
                fi
                DST=$(mktemp "$TARGET.cb.XXXXXX")
                cleanup() {
                    STATUS=$?
                    trap - EXIT HUP INT TERM
                    set +e
                    if [ "$COMMITTED" = 0 ] && [ "$SWITCHING" = 1 ] && [ ! -e "$DST" ]; then
                        if [ "$(stat -c '%d:%i' "$TARGET")" != "$NEW_ID" ]; then
                            exit 9
                        elif [ "$LINKED" = 1 ]; then
                            mv -f "$DST.old" "$TARGET" || exit 9
                            LINKED=0
                        else
                            rm -f "$TARGET" || exit 9
                        fi
                    fi
                    if [ "$LINKED" = 1 ]; then rm -f "$DST.old" || STATUS=9; fi
                    rm -f "$DST"
                    exit "$STATUS"
                }
                trap cleanup EXIT
                trap 'exit 8' HUP INT TERM
                cp "$SRC" "$DST"
                cmp -s "$SRC" "$DST"
                if [ -n "$ORIGINAL" ]; then
                    chown "$OWNER" "$DST"
                else
                    (chown system:system "$DST" 2>/dev/null || true)
                fi
                chmod 600 "$DST"
                (restorecon "$DST" 2>/dev/null || true)
                [ "$(stat -c '%u:%g:%a' "$DST")" = "$OWNER:600" ] || exit 8
                NEW_ID=$(stat -c '%d:%i' "$DST")
                if [ -n "$ORIGINAL" ]; then
                    ln "$TARGET" "$DST.old"
                    LINKED=1
                    [ "$ORIGINAL" = "$(stat -c '%d:%i:%s:%Y' "$DST.old")" ] || exit 7
                    [ "$ORIGINAL" = "$(stat -c '%d:%i:%s:%Y' "$TARGET")" ] || exit 7
                    [ -n "$OLD_HASH" ] && [ "$OLD_HASH" = "$(sha256sum < "$TARGET")" ] || exit 7
                else
                    [ ! -e "$TARGET" ] && [ ! -L "$TARGET" ] || exit 7
                fi
                [ ! -e "$TARGET.bak" ] && [ ! -e "$TARGET.new" ] || exit 7
                SWITCHING=1
                mv -f "$DST" "$TARGET"
                [ "$(stat -c '%d:%i' "$TARGET")" = "$NEW_ID" ] || exit 9
                restorecon -F "$TARGET"
                [ "$(stat -c '%u:%g:%a' "$TARGET")" = "$OWNER:600" ] || exit 8
                cmp -s "$SRC" "$TARGET"
                [ "$(stat -c '%d:%i' "$TARGET")" = "$NEW_ID" ] || exit 9
                COMMITTED=1
            """.trimIndent()
        }

        /**
         * 统一限定主用户桌面数据范围，防止预估、备份和恢复各自遗漏目录。
         * CE 保留旧归档的相对路径，DE 使用独立子目录，两个区域的同名文件互不覆盖。
         *
         * @param launcherPkg 已校验的默认桌面包名。
         * @return 系统目录的 Shell 安全字面量与归档相对后缀，不执行 I/O，包名非法时抛出异常。
         */
        private fun launcherLocations(launcherPkg: String): List<Pair<String, String>> {
            require(RootShellHelper.isValidPackageName(launcherPkg))
            return listOf(
                RootShellHelper.quoteShellArg("/data/user/0/$launcherPkg") to "",
                RootShellHelper.quoteShellArg("/data/user_de/0/$launcherPkg") to "/user_de"
            )
        }

        /**
         * 供 Root 脚本在复制、比较和递归修改权限前验证目录。
         * 参数为已引用的绝对目录，find 不跟随链接，遍历失败或含特殊文件时返回非零退出码。
         */
        private const val launcherTreeGuard =
            $$"""check_tree() { [ -d "$1" ] && [ ! -L "$1" ] || exit 6; """ +
                $$"""BAD=$(find "$1" ! -type d ! -type f -print) || exit 6; [ -z "$BAD" ] || exit 6; }; """

        /** 仅允许数据库及偏好设置参与布局迁移，不复制桌面缓存和其他私有文件。 */
        private val launcherFolders = listOf("databases", "shared_prefs")

        /**
         * 解析一次桌面恢复的最终状态，避免把进程正常退出或已发布但清理失败误判为成功。
         * 纯函数，不执行 I/O，不把命令输出、文件名和用户数据带入错误信息。
         *
         * @param result 本次 Root 事务的退出码、超时状态及按 UTF-8 解码的输出。
         * @return 仅在退出码为零且收到独立完成标记时返回空值，否则返回对应的失败说明。
         */
        internal fun launcherRestoreFailure(result: ShellCommandResult): String? = when {
            result.timedOut -> "恢复桌面布局超时，无法确认最终状态，请检查当前桌面"
            result.isSuccess && result.stdout.lineSequence().any { it == LAUNCHER_RESTORED } -> null
            result.isSuccess -> "未收到桌面布局恢复完成确认，请检查当前桌面"
            result.exitCode == 9 -> "无法确认桌面布局已回滚，请检查当前桌面并保留恢复现场"
            result.exitCode == 10 -> "桌面布局文件已替换并核验，但未能清理临时副本，请检查当前桌面"
            result.exitCode == 11 -> "无法确认桌面进程已停止，请留在本应用内重试"
            result.exitCode == 12 -> "备份缺少与当前桌面对应的数据库，请检查桌面版本和备份是否完整"
            result.exitCode == 13 -> "替换后的桌面布局与备份不一致，已中止恢复"
            result.exitCode == 14 -> "桌面布局恢复已中止，未能清理临时副本"
            else -> "恢复桌面布局失败（退出码 ${result.exitCode}）"
        }

        /**
         * 生成只统计 CE 和 DE 中实际存在的布局目录的命令，缺少某一区域时保留另一区域的统计。
         *
         * @param launcherPkg 已校验的桌面包名。
         * @return 由调用方在 Root 进程执行并读取 KiB 总数的脚本，构建过程无 I/O。
         */
        internal fun buildEstimateLauncherLayoutScript(launcherPkg: String): String {
            val paths = launcherLocations(launcherPkg).flatMap { (base, _) ->
                launcherFolders.map { "$base/$it" }
            }
            return "du -sk ${paths.joinToString(" ")} 2>/dev/null | awk '{s+=\$1} END {print s+0}'"
        }

        /**
         * 生成从 CE、DE 导出布局的命令，随数据库复制 WAL 等伴随文件。
         * 复制后比较数据库和偏好设置，变化时重试一次，全部复制后再检查两个区域。
         *
         * @param launcherPkg 已校验的桌面包名。
         * @param stageDirPath 应用为本次备份独占的新建空目录。
         * @param callerUid 暂存文件归还的应用 UID。
         * @return 由调用方在 Root 进程执行的脚本，复制或权限设置失败时返回非零退出码。
         */
        internal fun buildBackupLauncherLayoutScript(
            launcherPkg: String,
            stageDirPath: String,
            callerUid: Int
        ): String = buildString {
            require(callerUid > 0)
            val stage = RootShellHelper.quoteShellArg(stageDirPath)
            val locations = launcherLocations(launcherPkg)
            append("set -e; umask 077; [ -d $stage ] && [ ! -L $stage ] || exit 6; ")
            append("EXISTING=\$(find $stage -mindepth 1 -print); [ -z \"\$EXISTING\" ] || exit 6; ")
            append(launcherTreeGuard)
            // 失败时只归还不含链接和特殊文件的暂存目录，避免以 Root 递归修改链接目标。
            append("cleanup() { check_tree $stage; chown -R $callerUid:$callerUid $stage 2>/dev/null || true; ")
            append("find $stage -print0 | xargs -0 -n 32 restorecon -F 2>/dev/null || true; }; trap cleanup EXIT; ")
            for ((base, suffix) in locations) {
                append("[ ! -L $base ] || exit 6; ")
                for (folder in launcherFolders) {
                    val src = "$base/$folder"
                    val dst = "$stage$suffix/$folder"
                    append("[ ! -L $src ] || exit 6; if [ -d $src ]; then mkdir -p $stage$suffix; ")
                    append("check_tree $src; cp -RP $src $dst; check_tree $dst; ")
                    append("if ! diff -qr $src $dst >/dev/null 2>&1; then ")
                    append("rm -rf $dst; check_tree $src; cp -RP $src $dst; check_tree $dst; ")
                    append("diff -qr $src $dst >/dev/null 2>&1 || exit 7; fi; fi; ")
                }
            }
            // 复制 DE 时 CE 也可能变化，整个快照发布前再次确认目录集合及内容。
            for ((base, suffix) in locations) {
                for (folder in launcherFolders) {
                    val src = "$base/$folder"
                    val dst = "$stage$suffix/$folder"
                    append("if [ -d $src ] || [ -d $dst ]; then check_tree $src; ")
                    append("diff -qr $src $dst >/dev/null 2>&1 || exit 7; fi; ")
                }
            }
            append("check_tree $stage; chmod -R u+rwX,go-rwx $stage; ")
            append("(chown -R $callerUid:$callerUid $stage || exit 8); trap - EXIT; ")
            append("find $stage -print0 | xargs -0 -n 32 restorecon -F 2>/dev/null || true")
        }

        /**
         * 生成桌面进程和数据库覆盖检查。由 Root 在停止桌面前读取主用户进程及其打开的文件，
         * 只将同区同名主库用于比对，绝不从进程输出拼接写入目标。读不到打开记录时保守核对现存库。
         * 构建脚本无 I/O，进程表不可用或停不稳返回 11，归档缺少对应主库返回 12。
         */
        private val launcherProcessGuard = $$"""
            launcher_pids() {
                ps -A -w -o UID,PID,ARGS | {
                    seen=0
                    while read -r uid pid name rest; do
                        case "$uid:$pid" in *[!0-9:]*|:*|*:) continue ;; esac
                        seen=1
                        [ "$uid" -lt 100000 ] || continue
                        case "$name" in "$PKG"|"$PKG":*) printf '%s\n' "$pid" ;; esac
                    done
                    [ "$seen" = 1 ]
                }
            }
            launcher_idle() {
                PIDS=$(launcher_pids) && [ -z "$PIDS" ]
            }
            stop_launcher() {
                for attempt in 1 2 3; do
                    am force-stop --user 0 "$PKG" >/dev/null || return 1
                    # 首次退出后系统可能立即拉起 HOME，连续两次未见主进程和子进程才开始切换。
                    if launcher_idle && sleep 0.1 && launcher_idle; then return 0; fi
                done
                return 1
            }
            check_databases() {
                PIDS=$(launcher_pids) || exit 11
                # 文件描述符随时会关闭；读取失败只丢弃该线索，不将未知路径作为数据库。
                OPEN=$(for pid in $PIDS; do readlink /proc/"$pid"/fd/* 2>/dev/null || :; done)
                CE_ACTIVE=0; DE_ACTIVE=0
                while IFS= read -r path; do
                    case "$path" in
                        "$CE/databases/"*|"/data/data/$PKG/databases/"*) archive="$SRC/databases" ;;
                        "$DE/databases/"*) archive="$SRC/user_de/databases" ;;
                        *) continue ;;
                    esac
                    name=${path#*/databases/}
                    case "$name" in ""|*/*|*" (deleted)") continue ;; esac
                    case "$name" in *-wal|*-shm|*-journal) name=${name%-*} ;; esac
                    [ -f "$archive/$name" ] && [ -s "$archive/$name" ] || exit 12
                    if [ "$archive" = "$SRC/databases" ]; then CE_ACTIVE=1; else DE_ACTIVE=1; fi
                done <<CB_OPEN
            $OPEN
            CB_OPEN
                # CE 中的辅助库可能常驻，而真正保存布局的 DE 库已关闭，两个区域须独立判断。
                if [ "$CE_ACTIVE" = 0 ]; then check_existing "$CE" "$SRC"; fi
                if [ "$DE_ACTIVE" = 0 ]; then check_existing "$DE" "$SRC/user_de"; fi
            }
            check_existing() {
                # 桌面未运行时不猜测厂商使用哪个区域。每个已有主库的区域至少要有同名库可还原。
                [ ! -L "$1" ] && [ ! -L "$1/databases" ] || exit 6
                has_db=0
                for db in "$1"/databases/*; do
                    case "$db" in *-wal|*-shm|*-journal) continue ;; esac
                    [ -f "$db" ] && [ -s "$db" ] || continue
                    has_db=1
                    if [ -f "$2/databases/${db##*/}" ] && [ -s "$2/databases/${db##*/}" ]; then return 0; fi
                done
                [ "$has_db" = 0 ] || exit 12
            }
        """.trimIndent()

        /**
         * 生成桌面目录的暂存、切换及复核函数。每个区域在包目录内独立创建 Root 私有工作目录，
         * 记录工作目录、新目录和原目录的设备号与 inode，避免误用桌面自行重建的同名目录。
         * 构建过程无 I/O，运行时任一步失败均在提交前交给退出钩子回滚。
         */
        private val launcherPublication = $$"""
            select_area() {
                BASE=$1
                WORK=$BASE/.cb_launcher_stage_$$
                STAGE=$WORK/new
                BAK=$WORK/old
            }
            same_dir() {
                [ -n "$2" ] && [ -d "$1" ] && [ ! -L "$1" ] && [ "$(stat -c '%d:%i' "$1")" = "$2" ]
            }
            missing() {
                [ ! -e "$1" ] && [ ! -L "$1" ]
            }
            prepare_area() {
                select_area "$1"
                if [ ! -d "$2/databases" ] && [ ! -d "$2/shared_prefs" ]; then return 0; fi
                [ -d "$BASE" ] && [ ! -L "$BASE" ] || exit 3
                OWNER=$(stat -c '%u:%g' "$BASE")
                [ -n "$OWNER" ] || exit 4
                mkdir -m 700 "$WORK"
                AREA_ID=$(stat -c '%d:%i' "$WORK") || { rmdir "$WORK" || exit 14; exit 4; }
                if [ "$BASE" = "$CE" ]; then CE_ID=$AREA_ID; else DE_ID=$AREA_ID; fi
                mkdir -m 700 "$STAGE" "$BAK"
                for folder in $FOLDERS; do
                    from=$2/$folder
                    [ -d "$from" ] || continue
                    files=$(find "$from" -type f -size +0c -print)
                    [ -n "$files" ] || continue
                    if [ "$folder" = databases ]; then
                        # 仅有日志和共享内存文件时不能用它们覆盖完整的数据库目录。
                        main=$(find "$from" -type f -size +0c ! -name '*-wal' ! -name '*-shm' ! -name '*-journal' -print)
                        [ -n "$main" ] || exit 12
                    fi
                    cp -RP "$from" "$STAGE/$folder"
                    check_tree "$STAGE/$folder"
                    diff -qr "$from" "$STAGE/$folder" >/dev/null 2>&1 || exit 7
                    chmod -R u+rwX,go-rwx "$STAGE/$folder"
                    chown -R "$OWNER" "$STAGE/$folder"
                    stat -c '%d:%i' "$STAGE/$folder" > "$WORK/$folder.new"
                    FOUND=1
                done
            }
            publish_area() {
                [ -n "$2" ] || return 0
                select_area "$1"
                same_dir "$WORK" "$2" || exit 6
                for folder in $FOLDERS; do
                    [ -f "$WORK/$folder.new" ] || continue
                    target=$BASE/$folder
                    new=$(cat "$WORK/$folder.new")
                    same_dir "$STAGE/$folder" "$new" || exit 7
                    check_tree "$STAGE/$folder"
                    if missing "$target"; then
                        old=absent
                    else
                        [ -d "$target" ] && [ ! -L "$target" ] || exit 6
                        old=$(stat -c '%d:%i' "$target")
                    fi
                    # 先落盘原目录身份；两次移动之间不做耗时操作，禁止嵌套到刚被桌面重建的目录。
                    printf '%s\n' "$old" > "$WORK/$folder.old"
                    SWITCHING=1
                    if [ "$old" != absent ]; then mv -nT "$target" "$BAK/$folder" || exit 7; fi
                    missing "$target" || exit 7
                    mv -nT "$STAGE/$folder" "$target" || exit 7
                    missing "$STAGE/$folder" && same_dir "$target" "$new" || exit 7
                    if [ "$old" != absent ]; then same_dir "$BAK/$folder" "$old" || exit 7; fi
                done
            }
            verify_area() {
                [ -n "$2" ] || return 0
                select_area "$1"
                same_dir "$WORK" "$2" || exit 6
                CTX=$(ls -Zd "$BASE" 2>/dev/null | awk '{print $1}') || CTX=
                for folder in $FOLDERS; do
                    [ -f "$WORK/$folder.new" ] || continue
                    target=$BASE/$folder
                    new=$(cat "$WORK/$folder.new")
                    same_dir "$target" "$new" || exit 13
                    check_tree "$target"
                    # 优先沿用应用的 MCS 标签，不支持 chcon 时必须逐批修复成功。
                    if [ -n "$CTX" ] && chcon -R "$CTX" "$target" 2>/dev/null; then
                        (find "$target" -print0 | xargs -0 -n 32 restorecon -F 2>/dev/null || true)
                    else
                        find "$target" -print0 | xargs -0 -n 32 restorecon -F 2>/dev/null || exit 8
                    fi
                    diff -qr "$3/$folder" "$target" >/dev/null 2>&1 || exit 13
                    same_dir "$target" "$new" || exit 13
                done
            }
        """.trimIndent()

        /**
         * 生成桌面恢复的退出钩子。未提交时先等待桌面停止，再按相反顺序只撤回本次发布的目录；
         * 无法确认原目录身份或进程仍活跃时保留现场。已提交时绝不回滚，单独报告清理失败。
         * 构建过程无 I/O，运行时回滚异常优先于清理异常，只有完整成功才打印确认行。
         */
        private val launcherCleanup = $$"""
            rollback_folder() {
                [ -f "$WORK/$1.old" ] || return 0
                target=$BASE/$1
                old=$(cat "$WORK/$1.old") || return 1
                new=$(cat "$WORK/$1.new") || return 1
                if [ "$old" != absent ]; then
                    # 移走原目录之前就失败时，无须再搬动它。
                    if missing "$BAK/$1" && same_dir "$target" "$old"; then return 0; fi
                    same_dir "$BAK/$1" "$old" || return 1
                fi
                if ! missing "$target"; then
                    missing "$STAGE/$1" && same_dir "$target" "$new" || return 1
                    mv -nT "$target" "$STAGE/$1" || return 1
                    same_dir "$STAGE/$1" "$new" && missing "$target" || return 1
                fi
                if [ "$old" != absent ]; then
                    mv -nT "$BAK/$1" "$target" || return 1
                    missing "$BAK/$1" && same_dir "$target" "$old" || return 1
                fi
                return 0
            }
            finish_area() {
                [ -n "$2" ] || return 0
                select_area "$1"
                if ! same_dir "$WORK" "$2"; then
                    if [ "$COMMITTED" = 0 ] && [ "$SWITCHING" = 1 ]; then ROLLBACK_FAILED=1; else DIRTY=1; fi
                    return 0
                fi
                if [ "$COMMITTED" = 0 ] && [ "$SWITCHING" = 1 ]; then
                    [ "$STOPPED" = 1 ] || return 0
                    rollback_folder shared_prefs || ROLLBACK_FAILED=1
                    rollback_folder databases || ROLLBACK_FAILED=1
                    # 即使日志缺失也不递归删除尚有旧数据的副本。
                    [ "$ROLLBACK_FAILED" = 0 ] || return 0
                    if ! rmdir "$BAK"; then
                        # 清不掉空目录只影响清理；若原目录还在备份区，就不能确认回滚成功。
                        if missing "$BAK/databases" && missing "$BAK/shared_prefs"; then
                            DIRTY=1
                        else
                            ROLLBACK_FAILED=1
                        fi
                        return 0
                    fi
                fi
                rm -rf "$WORK" && missing "$WORK" || DIRTY=1
            }
            cleanup() {
                STATUS=$?
                trap - EXIT
                trap '' HUP INT TERM
                set +e
                ROLLBACK_FAILED=0; DIRTY=0; STOPPED=1
                if [ "$COMMITTED" = 0 ] && [ "$SWITCHING" = 1 ]; then
                    stop_launcher || { STOPPED=0; ROLLBACK_FAILED=1; }
                fi
                finish_area "$DE" "$DE_ID"
                finish_area "$CE" "$CE_ID"
                if [ "$ROLLBACK_FAILED" = 1 ]; then exit 9; fi
                if [ "$DIRTY" = 1 ]; then
                    if [ "$COMMITTED" = 1 ]; then exit 10; fi
                    exit 14
                fi
                if [ "$STATUS" != 0 ]; then exit "$STATUS"; fi
                [ "$COMMITTED" = 1 ] || exit 8
                printf '%s\n' '$$LAUNCHER_RESTORED' || exit 8
                exit 0
            }
        """.trimIndent()

        /**
         * 为主用户的 CE 和 DE 构建恢复事务，兼容旧版归档根目录下的 CE 数据。
         * 在调用方的桌面互斥锁内由 Root 执行。先暂存两个区域，再检查活跃库、停止桌面并切换目录。
         *
         * @param launcherPkg 已与当前默认桌面核对的包名。
         * @param srcDirPath 本次解包出的桌面目录，归档内容不得指定系统目标路径。
         * @return 未执行的 Shell 脚本，非法包名抛出异常，运行时任何未确认的结果均按失败处理。
         */
        internal fun buildRestoreLauncherLayoutScript(launcherPkg: String, srcDirPath: String): String {
            val (ce, de) = launcherLocations(launcherPkg)
            return $$"""
                set -e; set -o pipefail; umask 077
                PKG=$${RootShellHelper.quoteShellArg(launcherPkg)}
                SRC=$${RootShellHelper.quoteShellArg(srcDirPath)}
                CE=$${ce.first}
                DE=$${de.first}
                FOLDERS='$${launcherFolders.joinToString(" ")}'
                COMMITTED=0; SWITCHING=0; FOUND=0; CE_ID=; DE_ID=
                $$launcherTreeGuard
                $$launcherProcessGuard
                $$launcherPublication
                $$launcherCleanup
                trap cleanup EXIT; trap 'exit 8' HUP INT TERM
                check_tree "$SRC"
                prepare_area "$CE" "$SRC"
                prepare_area "$DE" "$SRC/user_de"
                [ "$FOUND" = 1 ] || exit 5
                check_databases
                stop_launcher || exit 11
                publish_area "$CE" "$CE_ID"
                publish_area "$DE" "$DE_ID"
                # 重新拉起的桌面可能在同一个 inode 内改写数据库，必须再次停止后按内容复核。
                launcher_idle || stop_launcher || exit 11
                verify_area "$CE" "$CE_ID" "$SRC"
                verify_area "$DE" "$DE_ID" "$SRC/user_de"
                launcher_idle || exit 11
                COMMITTED=1
            """.trimIndent()
        }

        /**
         * 纯逻辑构建 Root 直读相册媒体的源目录、归档条目与排除目录集合，消除父子目录重复打包并严格尊重用户取消勾选的文件夹。
         *
         * @param kind 目标媒体分类（照片或视频）。
         * @param scannedBuckets 扫描得到的全部分桶列表。
         * @param storageRootPath 外部存储根目录绝对路径（如 `"/storage/emulated/0"`）。
         * @param selectedFolders 可选的显式白名单文件夹相对路径集合。
         * @param excludedFolders 用户取消勾选的文件夹相对路径集合。
         * @return 构造好的 [BuiltRootDirectMediaEntries]。
         */
        internal fun buildRootDirectMediaEntries(
            kind: MediaKind,
            scannedBuckets: List<MediaFolderBucket>,
            storageRootPath: String,
            selectedFolders: Set<String>?,
            excludedFolders: Set<String>
        ): BuiltRootDirectMediaEntries {
            val cleanStorageRoot = storageRootPath.trimEnd('/')
            val selectedBuckets = scannedBuckets.filter { bucket ->
                bucket.fileCount > 0 && ExtendedFileOperations.matchesSelectedFolders(
                    rawRelativePath = bucket.relativePath,
                    selectedFolders = selectedFolders,
                    excludedFolders = excludedFolders
                )
            }
            if (selectedBuckets.isEmpty()) {
                return BuiltRootDirectMediaEntries(
                    selectedBuckets = emptyList(),
                    sourcePaths = emptyList(),
                    archiveEntries = emptyList(),
                    excludeDirs = emptyList()
                )
            }

            val archiveBase = "extended/gallery/${kind.archiveSubDir}"
            val normalizedSelectedPairs = selectedBuckets
                .map { bucket ->
                    ExtendedFileOperations.normalizeRelativeFolderPath(bucket.relativePath) to bucket
                }
                .distinctBy { it.first }
                .sortedBy { (rel, _) -> if (rel.isEmpty()) 0 else rel.count { it == '/' } + 1 }

            val minimalRoots = ArrayList<Pair<String, MediaFolderBucket>>()
            for ((rel, bucket) in normalizedSelectedPairs) {
                val coveredByAncestor = minimalRoots.any { (ancestorRel, _) ->
                    ancestorRel.isEmpty() || rel.startsWith("$ancestorRel/")
                }
                if (!coveredByAncestor) {
                    minimalRoots.add(rel to bucket)
                }
            }

            val sourcePaths = ArrayList<String>(minimalRoots.size)
            val archiveEntries = ArrayList<String>(minimalRoots.size)
            var includesStorageRoot = false
            for ((rel, bucket) in minimalRoots) {
                val hostDir = bucket.absoluteDirPath.trim().takeIf { it.isNotEmpty() }
                    ?: if (rel.isEmpty()) cleanStorageRoot else "$cleanStorageRoot/$rel"
                val entry = if (rel.isEmpty()) archiveBase else "$archiveBase/$rel"
                if (rel.isEmpty()) includesStorageRoot = true
                sourcePaths.add(hostDir)
                archiveEntries.add(entry)
            }

            val excludeSet = LinkedHashSet<String>()
            excludeSet.add(".thumbnails")
            excludeSet.add("thumbnails")
            if (includesStorageRoot) {
                excludeSet.add("Android")
                excludeSet.add("$archiveBase/Android")
            }
            val normalizedExcluded = excludedFolders
                .map { ExtendedFileOperations.normalizeRelativeFolderPath(it) }
                .filter { it.isNotEmpty() }
            for (ex in normalizedExcluded) {
                excludeSet.add("$archiveBase/$ex")
            }
            // 若显式传入白名单，将未入选的已知分桶也加入排除列表，防止祖先目录递归顺带扫入未勾选子目录
            if (selectedFolders != null) {
                val selectedRelSet = normalizedSelectedPairs.mapTo(HashSet()) { it.first }
                for (bucket in scannedBuckets) {
                    val rel = ExtendedFileOperations.normalizeRelativeFolderPath(bucket.relativePath)
                    if (rel.isNotEmpty() && rel !in selectedRelSet) {
                        excludeSet.add("$archiveBase/$rel")
                    }
                }
            }

            return BuiltRootDirectMediaEntries(
                selectedBuckets = selectedBuckets,
                sourcePaths = sourcePaths,
                archiveEntries = archiveEntries,
                excludeDirs = excludeSet.toList()
            )
        }
    }
}
