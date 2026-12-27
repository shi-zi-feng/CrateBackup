package io.cratebackup.app.extended

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import io.cratebackup.app.data.ExtendedDataSourceStore
import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.GalleryManifest
import io.cratebackup.app.domain.GalleryManifestFolderEntry
import io.cratebackup.app.domain.MediaKind
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CancellationException

/**
 * 扩展数据导出阶段的流式进度回调，供非 Root 相册导出链路实时上报字节数、速率与文件进度。
 */
fun interface ExtendedExportProgressCallback {
    /**
     * 当导出进度推进时触发（已做节流，避免高频回调阻塞主线程）。
     *
     * @param bytesProcessed 当前累计已导出的字节数。
     * @param totalBytes 本次导出预计总字节数（至少为 `1L`）。
     * @param speedBytesPerSec 当前估算的导出吞吐速率（字节/秒）。
     * @param processedFiles 当前已完成导出的文件数量。
     * @param totalFiles 本次预计导出的文件总数。
     */
    fun onProgress(
        bytesProcessed: Long,
        totalBytes: Long,
        speedBytesPerSec: Long,
        processedFiles: Int,
        totalFiles: Int
    )
}

/**
 * 扩展目录或相册媒体备份/恢复的内部结果模型。
 *
 * @property success 本次操作是否成功。
 * @property itemCount 处理成功的文件条目数。
 * @property message 面向用户的中文结果说明。
 */
internal data class ExtendedContentResult(
    val success: Boolean,
    val itemCount: Int,
    val message: String
)

/**
 * 用户自定义 SAF 目录（笔记/录音）的文件数与字节数统计结果。
 *
 * @property configured 是否已选择来源文件夹。
 * @property readable 已选来源文件夹当前是否仍具备读取权限。
 * @property fileCount 统计到的常规文件总数。
 * @property totalSizeBytes 统计到的文件总字节数。
 * @property displayName 来源文件夹展示名。
 */
internal data class SelectedFolderEstimate(
    val configured: Boolean,
    val readable: Boolean,
    val fileCount: Int,
    val totalSizeBytes: Long,
    val displayName: String = ""
)

/**
 * 将用户选择的文档文件夹与相册照片/视频拷入或还原出扩展数据归档。
 *
 * 支持按「相册照片」([MediaKind.PHOTOS]) 与「相册视频」([MediaKind.VIDEOS]) 独立备份与恢复，
 * 严格遵循用户在 [ExtendedDataSourceStore] 或显式参数中指定的文件夹勾选范围，
 * 并在 `extended/gallery/gallery_manifest.json` 中记录完整文件夹路径结构（显式 UTF-8）。
 */
internal object ExtendedArchiveContent {
    private const val GALLERY_MANIFEST_FILE_NAME = "gallery_manifest.json"
    private const val MAX_SAF_ESTIMATE_FILES = 10_000
    private const val PROGRESS_EMIT_INTERVAL_NANOS = 100_000_000L

    /**
     * 备份用户通过 SAF 选择的笔记或录音来源文件夹到 `<extendedDir>/<notes|recordings>/`。
     *
     * @param context 应用上下文。
     * @param type 目标类型（[ExtendedDataType.NOTES] 或 [ExtendedDataType.RECORDINGS]）。
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @param shouldCancel 取消状态检测回调。
     * @return 结构化备份结果。
     */
    fun backupSelectedFolder(
        context: Context,
        type: ExtendedDataType,
        extendedDir: File,
        shouldCancel: () -> Boolean = { false }
    ): ExtendedContentResult {
        checkCancelled(shouldCancel)
        val sourceUri = ExtendedDataSourceStore.treeUri(context, type)
            ?: return ExtendedContentResult(false, 0, "请先为${type.label}选择来源文件夹")
        val source = DocumentFile.fromTreeUri(context, sourceUri)
            ?: return ExtendedContentResult(false, 0, "无法打开已选择的${type.label}文件夹，请重新选择")
        if (!source.canRead()) {
            return ExtendedContentResult(false, 0, "没有读取${type.label}文件夹的权限，请重新选择并授权")
        }

        val destination = File(extendedDir, folderName(type)).apply { mkdirs() }
        val count = copyDocumentChildren(context, source, destination, shouldCancel)
        checkCancelled(shouldCancel)
        if (count == 0) return ExtendedContentResult(false, 0, "所选${type.label}文件夹中没有可备份文件")
        return ExtendedContentResult(true, count, "已备份 $count 个${type.label}文件")
    }

    /**
     * 估算用户通过 SAF 选择的笔记或录音文件夹中的文件数量与总字节大小。
     *
     * 为避免超深或超大 SAF 目录阻塞统计，设置最大遍历上限 [MAX_SAF_ESTIMATE_FILES]。
     *
     * @param context 应用上下文。
     * @param type 目标类型（[ExtendedDataType.NOTES] 或 [ExtendedDataType.RECORDINGS]）。
     * @return 目录估算结果 [SelectedFolderEstimate]。
     */
    fun estimateSelectedFolder(
        context: Context,
        type: ExtendedDataType
    ): SelectedFolderEstimate {
        val displayName = ExtendedDataSourceStore.displayName(context, type).orEmpty()
        val sourceUri = ExtendedDataSourceStore.treeUri(context, type)
            ?: return SelectedFolderEstimate(
                configured = false,
                readable = false,
                fileCount = 0,
                totalSizeBytes = 0L,
                displayName = displayName
            )
        val source = runCatching { DocumentFile.fromTreeUri(context, sourceUri) }.getOrNull()
        if (source == null || !source.canRead()) {
            return SelectedFolderEstimate(
                configured = true,
                readable = false,
                fileCount = 0,
                totalSizeBytes = 0L,
                displayName = displayName
            )
        }

        var count = 0
        var totalBytes = 0L
        val stack = ArrayDeque<DocumentFile>()
        stack.addLast(source)
        while (stack.isNotEmpty() && count < MAX_SAF_ESTIMATE_FILES) {
            val current = stack.removeLast()
            val children = runCatching { current.listFiles() }.getOrDefault(emptyArray())
            for (child in children) {
                if (count >= MAX_SAF_ESTIMATE_FILES) break
                if (child.isDirectory) {
                    stack.addLast(child)
                } else if (child.isFile) {
                    count++
                    totalBytes += child.length().coerceAtLeast(0L)
                }
            }
        }
        return SelectedFolderEstimate(
            configured = true,
            readable = true,
            fileCount = count,
            totalSizeBytes = totalBytes,
            displayName = displayName.ifBlank { source.name.orEmpty() }
        )
    }

    /**
     * 在调用方的 IO 协程中恢复笔记或录音目录，通过媒体库或已授权的 Root 写入。
     *
     * @param context 应用上下文。
     * @param type 目标类型（[ExtendedDataType.NOTES] 或 [ExtendedDataType.RECORDINGS]）。
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @param rootShellHelper 仅当用户选择 Root 模式时传入的特权命令执行器。
     * @param shouldCancel 取消状态检测回调。
     * @return 结构化恢复结果，条目数量为本次实际新增的文件数。
     */
    suspend fun restoreSelectedFolder(
        context: Context,
        type: ExtendedDataType,
        extendedDir: File,
        rootShellHelper: RootShellHelper? = null,
        shouldCancel: () -> Boolean = { false }
    ): ExtendedContentResult {
        checkCancelled(shouldCancel)
        val source = File(extendedDir, folderName(type))
        if (!source.isDirectory) return ExtendedContentResult(false, 0, "归档中没有${type.label}文件")

        return when (type) {
            ExtendedDataType.NOTES -> {
                val report = copyFilesToMediaStore(
                    context,
                    source,
                    RestoreTarget(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        "${Environment.DIRECTORY_DOWNLOADS}/CrateBackup/Notes"
                    ),
                    shouldCancel
                )
                if (report.restoredCount == 0) {
                    ExtendedContentResult(false, 0, "归档中没有可恢复的${type.label}文件")
                } else {
                    ExtendedContentResult(
                        true,
                        report.restoredCount,
                        "已恢复 ${report.restoredCount} 个${type.label}文件到 Download/CrateBackup/Notes"
                    )
                }
            }

            ExtendedDataType.RECORDINGS -> restoreRecordings(context, source, rootShellHelper, shouldCancel)
            else -> ExtendedContentResult(false, 0, "不支持恢复${type.label}文件夹")
        }
    }

    /**
     * 独立备份「相册照片」([MediaKind.PHOTOS])，严格仅备份已勾选文件夹并更新 `gallery_manifest.json`。
     *
     * @param context 应用上下文。
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @param selectedFolders 可选显式白名单文件夹相对路径集合；为 `null` 时自动按 [ExtendedDataSourceStore] 排除集过滤。
     * @param shouldCancel 取消状态检测回调。
     * @param onProgress 可选流式导出进度回调（节流上报字节数与速率）。
     * @return 照片备份结果。
     */
    fun backupPhotos(
        context: Context,
        extendedDir: File,
        selectedFolders: Set<String>? = null,
        shouldCancel: () -> Boolean = { false },
        onProgress: ExtendedExportProgressCallback? = null
    ): ExtendedContentResult = backupMediaKind(
        context = context,
        kind = MediaKind.PHOTOS,
        extendedDir = extendedDir,
        selectedFolders = selectedFolders,
        shouldCancel = shouldCancel,
        onProgress = onProgress
    )

    /**
     * 独立备份「相册视频」([MediaKind.VIDEOS])，严格仅备份已勾选文件夹并更新 `gallery_manifest.json`。
     *
     * @param context 应用上下文。
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @param selectedFolders 可选显式白名单文件夹相对路径集合；为 `null` 时自动按 [ExtendedDataSourceStore] 排除集过滤。
     * @param shouldCancel 取消状态检测回调。
     * @param onProgress 可选流式导出进度回调（节流上报字节数与速率）。
     * @return 视频备份结果。
     */
    fun backupVideos(
        context: Context,
        extendedDir: File,
        selectedFolders: Set<String>? = null,
        shouldCancel: () -> Boolean = { false },
        onProgress: ExtendedExportProgressCallback? = null
    ): ExtendedContentResult = backupMediaKind(
        context = context,
        kind = MediaKind.VIDEOS,
        extendedDir = extendedDir,
        selectedFolders = selectedFolders,
        shouldCancel = shouldCancel,
        onProgress = onProgress
    )

    /**
     * 兼容历史 [ExtendedDataType.PHOTOS_VIDEOS] 合并项的相册全量备份入口。
     *
     * 分别按当前授权范围与已勾选文件夹备份照片和视频，并将双分类目录明细合并写入 `gallery_manifest.json`。
     *
     * @param context 应用上下文。
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @param shouldCancel 取消状态检测回调。
     * @param onProgress 可选流式导出进度回调（节流上报字节数与速率）。
     * @return 合并后的相册备份结果。
     */
    fun backupGallery(
        context: Context,
        extendedDir: File,
        shouldCancel: () -> Boolean = { false },
        onProgress: ExtendedExportProgressCallback? = null
    ): ExtendedContentResult {
        checkCancelled(shouldCancel)
        val canReadImages = canReadVisualMedia(context, images = true)
        val canReadVideos = canReadVisualMedia(context, images = false)
        if (!canReadImages && !canReadVideos) {
            return ExtendedContentResult(false, 0, "请先授予照片或视频访问权限")
        }

        val photoRes = if (canReadImages) {
            backupPhotos(context, extendedDir, selectedFolders = null, shouldCancel = shouldCancel, onProgress = onProgress)
        } else {
            ExtendedContentResult(false, 0, "")
        }
        val videoRes = if (canReadVideos) {
            backupVideos(context, extendedDir, selectedFolders = null, shouldCancel = shouldCancel, onProgress = onProgress)
        } else {
            ExtendedContentResult(false, 0, "")
        }
        val total = photoRes.itemCount + videoRes.itemCount
        if (total == 0 && !photoRes.success && !videoRes.success) {
            val fallbackMsg = listOf(photoRes.message, videoRes.message)
                .filter { it.isNotBlank() }
                .joinToString("；")
                .ifBlank { "当前授权或已选文件夹中没有可备份的照片或视频" }
            return ExtendedContentResult(false, 0, fallbackMsg)
        }
        val detail = buildList {
            if (canReadImages) add("照片 ${photoRes.itemCount} 张")
            if (canReadVideos) add("视频 ${videoRes.itemCount} 个")
        }.joinToString("，")
        return ExtendedContentResult(true, total, "已备份 $detail（按已选文件夹与授权范围）")
    }

    /**
     * 在调用方的 IO 协程中恢复所选相册照片，保留备份时记录的目录层级。
     *
     * @param context 应用上下文。
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @param selectedFolders 可选的待恢复文件夹相对路径白名单（为 `null` 时恢复归档内全部照片文件夹）。
     * @param shouldCancel 取消状态检测回调。
     * @param rootShellHelper Root 模式的 Rust 进程执行器；为空时使用 MediaStore 写入。
     * @return 照片恢复结果；目标路径中内容完全相同的文件会跳过并计入结果说明。
     *         扫描通知为异步尽力操作，失败不会撤销已发布文件。
     * @throws IOException 当文件创建、写入或发布失败时抛出。
     * @throws CancellationException 当复制期间检测到取消时抛出，保留已发布文件。
     */
    suspend fun restorePhotos(
        context: Context,
        extendedDir: File,
        selectedFolders: Set<String>? = null,
        rootShellHelper: RootShellHelper? = null,
        shouldCancel: () -> Boolean = { false }
    ): ExtendedContentResult {
        checkCancelled(shouldCancel)
        val photosDir = File(File(extendedDir, "gallery"), MediaKind.PHOTOS.archiveSubDir)
        if (!photosDir.isDirectory) return ExtendedContentResult(false, 0, "归档中没有相册照片")
        val targetFiles = collectRestorableMediaFiles(photosDir, selectedFolders, shouldCancel)
        if (targetFiles.isEmpty()) {
            return ExtendedContentResult(false, 0, "所选文件夹中没有可恢复的照片")
        }
        val report = publishGalleryFiles(context, photosDir, MediaKind.PHOTOS, targetFiles, rootShellHelper, shouldCancel)
        return ExtendedContentResult(
            true,
            report.restoredCount,
            buildGalleryRestoreMessage("照片", report, "张")
        )
    }

    /**
     * 在调用方的 IO 协程中恢复所选相册视频，保留备份时记录的目录层级。
     *
     * @param context 应用上下文。
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @param selectedFolders 可选的待恢复文件夹相对路径白名单（为 `null` 时恢复归档内全部视频文件夹）。
     * @param shouldCancel 取消状态检测回调。
     * @param rootShellHelper Root 模式的 Rust 进程执行器；为空时使用 MediaStore 写入。
     * @return 视频恢复结果；目标路径中内容完全相同的文件会跳过并计入结果说明。
     *         扫描通知为异步尽力操作，失败不会撤销已发布文件。
     * @throws IOException 当文件创建、写入或发布失败时抛出。
     * @throws CancellationException 当复制期间检测到取消时抛出，保留已发布文件。
     */
    suspend fun restoreVideos(
        context: Context,
        extendedDir: File,
        selectedFolders: Set<String>? = null,
        rootShellHelper: RootShellHelper? = null,
        shouldCancel: () -> Boolean = { false }
    ): ExtendedContentResult {
        checkCancelled(shouldCancel)
        val videosDir = File(File(extendedDir, "gallery"), MediaKind.VIDEOS.archiveSubDir)
        if (!videosDir.isDirectory) return ExtendedContentResult(false, 0, "归档中没有相册视频")
        val targetFiles = collectRestorableMediaFiles(videosDir, selectedFolders, shouldCancel)
        if (targetFiles.isEmpty()) {
            return ExtendedContentResult(false, 0, "所选文件夹中没有可恢复的视频")
        }
        val report = publishGalleryFiles(context, videosDir, MediaKind.VIDEOS, targetFiles, rootShellHelper, shouldCancel)
        return ExtendedContentResult(
            true,
            report.restoredCount,
            buildGalleryRestoreMessage("视频", report, "个")
        )
    }

    /**
     * 在调用方的 IO 协程中恢复历史 [ExtendedDataType.PHOTOS_VIDEOS] 合并归档，分别按原目录发布照片和视频。
     *
     * @param context 应用上下文。
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @param rootShellHelper Root 模式的 Rust 进程执行器；为空时使用 MediaStore 写入。
     * @param shouldCancel 取消状态检测回调。
     * @return 恢复结果，照片与视频分别保留原目录并跳过目标目录中内容完全相同的文件；
     *         若归档媒体都已存在，仍返回成功且实际新增数为 0。扫描通知失败不会撤销已发布文件。
     * @throws IOException 当文件创建、写入或发布失败时抛出。
     * @throws CancellationException 当复制期间检测到取消时抛出，保留已发布文件。
     */
    suspend fun restoreGallery(
        context: Context,
        extendedDir: File,
        rootShellHelper: RootShellHelper? = null,
        shouldCancel: () -> Boolean = { false }
    ): ExtendedContentResult {
        checkCancelled(shouldCancel)
        val galleryDir = File(extendedDir, "gallery")
        if (!galleryDir.isDirectory) return ExtendedContentResult(false, 0, "归档中没有照片或视频")

        val photoResult = restorePhotos(context, extendedDir, rootShellHelper = rootShellHelper, shouldCancel = shouldCancel)
        val videoResult = restoreVideos(context, extendedDir, rootShellHelper = rootShellHelper, shouldCancel = shouldCancel)
        val total = photoResult.itemCount + videoResult.itemCount
        if (!photoResult.success && !videoResult.success) {
            return ExtendedContentResult(false, 0, "归档中没有可恢复的照片或视频")
        }
        val details = listOfNotNull(
            photoResult.takeIf { it.success }?.message,
            videoResult.takeIf { it.success }?.message
        ).joinToString("，")
        return ExtendedContentResult(true, total, details)
    }

    /**
     * 在调用方的 IO 协程中将单类相册文件写入共享存储，发布后请求系统异步扫描。
     *
     * @param context 应用上下文。
     * @param sourceDirectory 解包后的媒体源目录。
     * @param kind 媒体分类，用于选择对应的 Rust 源目录或 MediaStore 集合。
     * @param files 已按恢复选项筛选出的文件列表。
     * @param rootShellHelper Root 特权执行器；为空时通过公共媒体库发布文件。
     * @param shouldCancel 取消状态检测回调。
     * @return 已发布与相同内容跳过的文件数；取消和 I/O 异常由调用方处理。
     */
    private suspend fun publishGalleryFiles(
        context: Context,
        sourceDirectory: File,
        kind: MediaKind,
        files: List<File>,
        rootShellHelper: RootShellHelper?,
        shouldCancel: () -> Boolean
    ): MediaRestoreReport {
        if (rootShellHelper != null) {
            return RootMediaRestore.restore(context, rootShellHelper, sourceDirectory, kind, files, shouldCancel)
        }
        val target = when (kind) {
            MediaKind.PHOTOS -> RestoreTarget(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                Environment.DIRECTORY_PICTURES,
                restoreToBackupFolders = true,
                scanAfterPublish = true,
                skipIdenticalMedia = true
            )
            MediaKind.VIDEOS -> RestoreTarget(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                Environment.DIRECTORY_MOVIES,
                restoreToBackupFolders = true,
                scanAfterPublish = true,
                skipIdenticalMedia = true
            )
        }
        return copyFilesToMediaStore(context, sourceDirectory, target, shouldCancel, explicitFiles = files)
    }

    /**
     * 读取归档中 `extended/gallery/gallery_manifest.json` 清单文件（显式 UTF-8）。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return 解析成功的 [GalleryManifest]，不存在或损坏时返回 `null`。
     */
    fun readGalleryManifest(extendedDir: File): GalleryManifest? {
        val manifestFile = File(File(extendedDir, "gallery"), GALLERY_MANIFEST_FILE_NAME)
        if (!manifestFile.exists() || !manifestFile.isFile) return null
        return runCatching {
            GalleryManifest.fromJsonString(manifestFile.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    /**
     * 检查当前进程是否具备读取任意视觉媒体（照片或视频）的权限。
     *
     * @param context 应用上下文。
     * @return 允许读取照片或视频任一项时返回 `true`。
     */
    fun hasVisualReadPermission(context: Context): Boolean =
        canReadVisualMedia(context, images = true) || canReadVisualMedia(context, images = false)

    /**
     * 检查当前进程是否具备读取指定媒体分类（照片或视频）的权限（含 Android 14+ 部分授权）。
     *
     * @param context 应用上下文。
     * @param kind 目标媒体分类。
     * @return 已授权返回 `true`。
     */
    fun canReadMediaKind(context: Context, kind: MediaKind): Boolean = when (kind) {
        MediaKind.PHOTOS -> canReadVisualMedia(context, images = true)
        MediaKind.VIDEOS -> canReadVisualMedia(context, images = false)
    }

    /**
     * 检查当前进程是否已具备指定媒体分类的**完整**读取权限（不含仅部分选定照片授权），
     * 用于 Root 模式下判断是否需要通过 `pm grant` + `appops` 将权限静默补齐为完整读取权限。
     *
     * @param context 应用上下文。
     * @param kind 目标媒体分类。
     * @return 已具备完整分类读取权限返回 `true`。
     */
    fun hasFullMediaReadPermission(context: Context, kind: MediaKind): Boolean {
        return if (android.os.Build.VERSION.SDK_INT >= 33) {
            val permission = when (kind) {
                MediaKind.PHOTOS -> android.Manifest.permission.READ_MEDIA_IMAGES
                MediaKind.VIDEOS -> android.Manifest.permission.READ_MEDIA_VIDEO
            }
            hasPermission(context, permission)
        } else {
            hasPermission(context, android.Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    /**
     * 按单个媒体分类（照片或视频）执行文件夹过滤备份，并将分文件夹统计合并写入 `gallery_manifest.json`。
     *
     * @param context 应用上下文。
     * @param kind 媒体分类。
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @param selectedFolders 可选的显式勾选文件夹白名单；为 `null` 时使用 [ExtendedDataSourceStore.excludedMediaFolders]。
     * @param shouldCancel 取消状态检测回调。
     * @param onProgress 可选流式导出进度回调（节流上报字节数与速率）。
     * @return 单分类备份结果。
     */
    private fun backupMediaKind(
        context: Context,
        kind: MediaKind,
        extendedDir: File,
        selectedFolders: Set<String>?,
        shouldCancel: () -> Boolean,
        onProgress: ExtendedExportProgressCallback? = null
    ): ExtendedContentResult {
        checkCancelled(shouldCancel)
        if (!canReadMediaKind(context, kind)) {
            return ExtendedContentResult(false, 0, "请先授予${kind.label}访问权限")
        }

        if (selectedFolders != null && selectedFolders.isEmpty()) {
            return ExtendedContentResult(false, 0, "未勾选任何${kind.label}文件夹")
        }
        val excludedFolders = if (selectedFolders == null) {
            ExtendedDataSourceStore.excludedMediaFolders(context, kind)
        } else {
            emptySet()
        }

        val galleryDir = File(extendedDir, "gallery").apply { mkdirs() }
        val targetSubDir = File(galleryDir, kind.archiveSubDir).apply { mkdirs() }
        val collection = when (kind) {
            MediaKind.PHOTOS -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            MediaKind.VIDEOS -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

        val copyReport = copyMediaCollectionFiltered(
            context = context,
            collection = collection,
            kind = kind,
            destination = targetSubDir,
            selectedFolders = selectedFolders,
            excludedFolders = excludedFolders,
            shouldCancel = shouldCancel,
            onProgress = onProgress
        )
        checkCancelled(shouldCancel)

        if (copyReport.totalFiles == 0) {
            return ExtendedContentResult(
                success = false,
                itemCount = 0,
                message = "已勾选的${kind.label}文件夹中没有可备份文件"
            )
        }

        val selectedFolderPaths = copyReport.folders.map { it.relativePath }.sorted()
        val incomingManifest = when (kind) {
            MediaKind.PHOTOS -> GalleryManifest(
                imageCount = copyReport.totalFiles,
                imageTotalBytes = copyReport.totalBytes,
                authorizedImages = true,
                selectedPhotoFolders = selectedFolderPaths,
                folders = copyReport.folders,
                exportedAtEpochMs = System.currentTimeMillis()
            )

            MediaKind.VIDEOS -> GalleryManifest(
                videoCount = copyReport.totalFiles,
                videoTotalBytes = copyReport.totalBytes,
                authorizedVideos = true,
                selectedVideoFolders = selectedFolderPaths,
                folders = copyReport.folders,
                exportedAtEpochMs = System.currentTimeMillis()
            )
        }

        val manifestFile = File(galleryDir, GALLERY_MANIFEST_FILE_NAME)
        val existingManifest = readGalleryManifest(extendedDir)
        val mergedManifest = existingManifest?.mergeKind(kind, incomingManifest) ?: incomingManifest
        writeTextAtomicallyUtf8(manifestFile, mergedManifest.toJsonString())

        val unit = if (kind == MediaKind.PHOTOS) "张" else "个"
        return ExtendedContentResult(
            success = true,
            itemCount = copyReport.totalFiles,
            message = "已备份 ${copyReport.folders.size} 个文件夹共 ${copyReport.totalFiles} $unit${kind.label}"
        )
    }

    /**
     * 按文件夹过滤条件从 MediaStore 流式复制照片或视频至目标目录，汇总分文件夹明细并节流上报实时导出进度。
     *
     * 先在毫秒级预扫描游标收集符合过滤条件的条目与总字节数，再逐文件流式复制并在每 100ms 间隔
     * 通过 [onProgress] 汇报已导出字节数、总字节数与实时速率，彻底消除导出阶段界面停留在 `0 B / 1 B` 的问题。
     *
     * @param context 应用上下文。
     * @param collection MediaStore 集合 URI。
     * @param kind 目标媒体分类。
     * @param destination 目标归档子目录。
     * @param selectedFolders 可选显式文件夹白名单。
     * @param excludedFolders 排除文件夹集合。
     * @param shouldCancel 取消状态检测回调。
     * @param onProgress 可选流式导出进度回调。
     * @return 复制完成后的统计报告。
     */
    private fun copyMediaCollectionFiltered(
        context: Context,
        collection: Uri,
        kind: MediaKind,
        destination: File,
        selectedFolders: Set<String>?,
        excludedFolders: Set<String>,
        shouldCancel: () -> Boolean,
        onProgress: ExtendedExportProgressCallback? = null
    ): MediaCopyReport {
        destination.mkdirs()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE
        )
        val pendingTasks = ArrayList<MediaCopyTask>(128)
        var plannedTotalBytes = 0L

        context.contentResolver.query(
            collection,
            projection,
            null,
            null,
            "${MediaStore.MediaColumns.DATE_ADDED} ASC"
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val pathColumn = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            val bucketColumn = cursor.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
            val sizeColumn = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)

            while (cursor.moveToNext()) {
                checkCancelled(shouldCancel)
                val rawRelPath = if (pathColumn >= 0 && !cursor.isNull(pathColumn)) {
                    cursor.getString(pathColumn)
                } else {
                    ""
                }
                val bucketName = if (bucketColumn >= 0 && !cursor.isNull(bucketColumn)) {
                    cursor.getString(bucketColumn)
                } else {
                    null
                }
                val normalizedFolder = ExtendedFileOperations.normalizeRelativeFolderPath(rawRelPath)
                if (!ExtendedFileOperations.matchesSelectedFolders(normalizedFolder, selectedFolders, excludedFolders)) {
                    continue
                }

                val id = cursor.getLong(idColumn)
                val name = ExtendedFileOperations.safeSegment(cursor.getString(nameColumn))
                val sizeBytes = if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) {
                    cursor.getLong(sizeColumn).coerceAtLeast(0L)
                } else {
                    0L
                }
                plannedTotalBytes += sizeBytes
                pendingTasks.add(
                    MediaCopyTask(
                        id = id,
                        name = name,
                        normalizedFolder = normalizedFolder,
                        bucketName = bucketName
                    )
                )
            }
        } ?: throw IOException("无法读取媒体库")

        val totalFilesPlanned = pendingTasks.size
        val effectiveTotalBytes = plannedTotalBytes.coerceAtLeast(1L)
        var totalFiles = 0
        var totalBytes = 0L
        val folderStats = LinkedHashMap<String, MutableManifestFolderStats>()

        val startedNanos = System.nanoTime()
        var lastEmitNanos = 0L

        fun emitProgress(force: Boolean) {
            val callback = onProgress ?: return
            val nowNanos = System.nanoTime()
            if (!force && lastEmitNanos != 0L && (nowNanos - lastEmitNanos) < PROGRESS_EMIT_INTERVAL_NANOS) {
                return
            }
            lastEmitNanos = nowNanos
            val elapsedNanos = (nowNanos - startedNanos).coerceAtLeast(1_000_000L)
            val speed = computeTransferSpeedBytesPerSec(totalBytes, elapsedNanos)
            val dynamicTotal = effectiveTotalBytes.coerceAtLeast(totalBytes).coerceAtLeast(1L)
            callback.onProgress(
                bytesProcessed = totalBytes,
                totalBytes = dynamicTotal,
                speedBytesPerSec = speed,
                processedFiles = totalFiles,
                totalFiles = totalFilesPlanned
            )
        }

        if (totalFilesPlanned > 0) {
            emitProgress(force = true)
        }

        for (task in pendingTasks) {
            checkCancelled(shouldCancel)
            val parent = ExtendedFileOperations.safeSegments(task.normalizedFolder).fold(destination) { current, segment ->
                File(current, segment)
            }
            val target = ExtendedFileOperations.uniqueDestination(File(parent, task.name))
            val mediaUri = Uri.withAppendedPath(collection, task.id.toString())
            val copiedBytes = ExtendedFileOperations.copyToFile(
                sourceName = task.name,
                target = target,
                shouldCancel = shouldCancel,
                onBytesCopied = { delta ->
                    totalBytes += delta
                    emitProgress(force = false)
                },
                openInput = { context.contentResolver.openInputStream(mediaUri) }
            )

            totalFiles++
            val stat = folderStats.getOrPut(task.normalizedFolder) {
                MutableManifestFolderStats(
                    relativePath = task.normalizedFolder,
                    displayName = ExtendedFileOperations.extractFolderDisplayName(task.normalizedFolder, task.bucketName)
                )
            }
            stat.fileCount++
            stat.totalSizeBytes += copiedBytes
            emitProgress(force = false)
        }

        if (totalFilesPlanned > 0) {
            emitProgress(force = true)
        }

        val entries = folderStats.values
            .map {
                GalleryManifestFolderEntry(
                    relativePath = it.relativePath,
                    displayName = it.displayName,
                    kind = kind,
                    fileCount = it.fileCount,
                    totalSizeBytes = it.totalSizeBytes
                )
            }
            .sortedByDescending { it.totalSizeBytes }
        return MediaCopyReport(
            totalFiles = totalFiles,
            totalBytes = totalBytes,
            folders = entries
        )
    }

    /**
     * 在调用方的 IO 线程收集符合文件夹白名单的普通文件，遍历时跳过符号链接并检查取消。
     *
     * @param mediaRootDir 归档内的 `photos/` 或 `videos/` 根目录。
     * @param selectedFolders 可选的文件夹相对路径白名单（为 `null` 时返回全部文件）。
     * @param shouldCancel 取消状态检测回调。
     * @return 符合过滤条件的文件列表。
     */
    internal fun collectRestorableMediaFiles(
        mediaRootDir: File,
        selectedFolders: Set<String>?,
        shouldCancel: () -> Boolean = { false }
    ): List<File> {
        val result = ArrayList<File>()
        mediaRootDir.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }.forEach { file ->
            checkCancelled(shouldCancel)
            if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return@forEach
            val relativeParent = file.parentFile?.let { parent ->
                mediaRootDir.toPath()
                    .relativize(parent.toPath())
                    .toString()
                    .replace(File.separatorChar, '/')
                    .takeUnless { it == "." }
            }.orEmpty()
            if (ExtendedFileOperations.matchesSelectedFolders(relativeParent, selectedFolders)) {
                result.add(file)
            }
        }
        return result
    }

    /**
     * 将归档中照片或视频文件的父目录转换为 MediaStore `RELATIVE_PATH`。
     * 若文件位于归档根目录，则使用媒体集合对应的公共目录作为回退路径；空路径会抛出异常以阻止意外写入存储根目录。
     * 本函数只计算路径，不执行文件 I/O，适合在调用方线程同步使用。
     *
     * @param outputParent 经过安全路径段过滤的备份相对父目录。
     * @param fallbackPath 归档根目录文件应使用的公共目录。
     * @return 以斜杠结尾的 MediaStore 相对目录。
     * @throws IOException 当归档目录与回退目录均为空时抛出。
     */
    internal fun resolveBackupFolderRelativePath(outputParent: String, fallbackPath: String): String {
        val directory = outputParent.ifBlank { fallbackPath }.trim('/')
        if (directory.isBlank()) throw IOException("备份目录清单缺少可用的恢复目录")
        return "$directory/"
    }

    /**
     * 在调用方的 IO 线程上按目标品牌恢复录音，将非音频附件单独写入 Download。
     * OPPO 录音在核验字节后由 MediaStore 移入原生录音目录，再申请媒体扫描。
     * vivo 录音直接归入录音目录，避免沿用源手机的子目录结构。
     * 小米在 Root 模式下将音频写入录音机的外部应用目录，并在发布前核对原始字节。
     *
     * @param context 应用上下文。
     * @param source 归档内录音源目录。
     * @param rootShellHelper Root 模式的特权执行器，空值时使用公共目录。
     * @param shouldCancel 取消状态检测回调。
     * @return 录音与附件的实际恢复数量和目录。
     * @throws IOException 当录音无法完整写入或发布时抛出。
     * @throws CancellationException 当调用方取消恢复时抛出。
     */
    private suspend fun restoreRecordings(
        context: Context,
        source: File,
        rootShellHelper: RootShellHelper?,
        shouldCancel: () -> Boolean
    ): ExtendedContentResult {
        val audioRelativePath = RecordingRestoreDestinationResolver.resolveRelativePath(
            Build.MANUFACTURER,
            Build.BRAND,
            useRoot = rootShellHelper != null
        )
        val audioFiles = ArrayList<File>()
        val attachmentFiles = ArrayList<File>()
        // Root 进程仅接收普通文件，避免跟随本地备份目录中的符号链接。
        source.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }.forEach { file ->
            checkCancelled(shouldCancel)
            if (Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                when (ExtendedFileOperations.recordingFileKind(mimeTypeFor(file.name))) {
                    RecordingFileKind.AUDIO -> audioFiles.add(file)
                    RecordingFileKind.ATTACHMENT -> attachmentFiles.add(file)
                }
            }
        }
        if (audioFiles.any { it.length() == 0L }) {
            throw IOException("归档包含空录音，无法恢复播放")
        }
        val totalAudio = when {
            audioFiles.isEmpty() -> 0
            rootShellHelper != null && audioRelativePath == RecordingRestoreDestinationResolver.XIAOMI_RELATIVE_PATH ->
                XiaomiRecordingRestore.restore(rootShellHelper, audioFiles, shouldCancel)
            else -> copyFilesToMediaStore(
                context,
                source,
                RestoreTarget(
                    MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    audioRelativePath.trimEnd('/'),
                    verifyRecordingBytes = true,
                    moveRecordingOnPublish = audioRelativePath == RecordingRestoreDestinationResolver.OPPO_RELATIVE_PATH,
                    flattenDirectories = audioRelativePath == RecordingRestoreDestinationResolver.VIVO_RELATIVE_PATH
                ),
                shouldCancel,
                explicitFiles = audioFiles
            ).restoredCount
        }
        val totalAttachments = if (attachmentFiles.isNotEmpty()) {
            copyFilesToMediaStore(
                context,
                source,
                RestoreTarget(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${Environment.DIRECTORY_DOWNLOADS}/CrateBackup/RecordingAttachments"
                ),
                shouldCancel,
                explicitFiles = attachmentFiles
            ).restoredCount
        } else 0
        val total = totalAudio + totalAttachments
        if (total == 0) return ExtendedContentResult(false, 0, "归档中没有可恢复的录音或附件")

        val destinations = buildList {
            if (totalAudio > 0) {
                val displayedPath = if (audioRelativePath == RecordingRestoreDestinationResolver.XIAOMI_RELATIVE_PATH) {
                    "/storage/emulated/0/$audioRelativePath"
                } else {
                    audioRelativePath
                }
                add("音频 $totalAudio 个（$displayedPath）")
            }
            if (totalAttachments > 0) {
                add("其他附件 $totalAttachments 个（Download/CrateBackup/RecordingAttachments）")
            }
        }.joinToString("，")
        return ExtendedContentResult(true, total, "已恢复 $destinations")
    }

    /**
     * 递归复制 SAF 文档目录中的所有子文件到目标本地目录，并在提供者报告非零长度时校验已读取字节数。
     * 文件内容通过 IO 流按原始字节写入，发生取消或读写异常时由底层复制函数清理未完成文件。
     *
     * @param context 应用上下文。
     * @param source SAF 源目录节点。
     * @param destination 本地目标目录。
     * @param shouldCancel 取消状态检测回调。
     * @return 成功复制且通过可用长度校验的文件总数。
     * @throws IOException 当 SAF 流不可读或已读取字节数与提供者报告长度不匹配时抛出。
     * @throws CancellationException 当复制过程被取消时抛出。
     */
    private fun copyDocumentChildren(
        context: Context,
        source: DocumentFile,
        destination: File,
        shouldCancel: () -> Boolean
    ): Int {
        checkCancelled(shouldCancel)
        var count = 0
        for (child in source.listFiles()) {
            checkCancelled(shouldCancel)
            val childName = ExtendedFileOperations.safeSegment(child.name)
            val target = ExtendedFileOperations.uniqueDestination(File(destination, childName))
            if (child.isDirectory) {
                target.mkdirs()
                count += copyDocumentChildren(context, child, target, shouldCancel)
            } else if (child.isFile) {
                val expectedBytes = child.length()
                val copiedBytes = ExtendedFileOperations.copyToFile(
                    sourceName = childName,
                    target = target,
                    shouldCancel = shouldCancel,
                    openInput = { context.contentResolver.openInputStream(child.uri) }
                )
                if (expectedBytes > 0L && copiedBytes != expectedBytes) {
                    target.delete()
                    throw IOException("备份文件字节数校验失败")
                }
                count++
            }
        }
        return count
    }

    /**
     * 将本地目录中的文件写入 Android 公共 MediaStore 集合。照片和视频沿用备份目录清单中的相对路径，其他类型按目标目录规则处理。
     * 在调用方的 IO 线程上复制原始字节，录音发布前回读核对摘要；发布后的媒体扫描异步触发且失败不回滚文件。
     * 遇到取消或读写错误时删除尚未完成的媒体条目。
     *
     * @param context 应用上下文。
     * @param sourceDirectory 源本地根目录。
     * @param target 公共媒体库目标描述。
     * @param shouldCancel 取消状态检测回调。
     * @param explicitFiles 可选的显式文件列表（为空时自动遍历 [sourceDirectory] 全部文件）。
     * @return 成功发布数量及照片、视频中按完整字节比较后跳过的重复数量。
     * @throws IOException 当 MediaStore 创建、写入、发布失败或复制字节数不一致时抛出。
     * @throws CancellationException 当复制过程被取消时抛出。
     */
    private fun copyFilesToMediaStore(
        context: Context,
        sourceDirectory: File,
        target: RestoreTarget,
        shouldCancel: () -> Boolean,
        explicitFiles: List<File>? = null
    ): MediaRestoreReport {
        val files = explicitFiles ?: sourceDirectory.walkTopDown()
            .onEnter { !Files.isSymbolicLink(it.toPath()) }
            .filter { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
            .toList()
        val duplicateIndex = if (target.skipIdenticalMedia) {
            MediaStoreDuplicateIndex(context, target.collection, shouldCancel)
        } else {
            null
        }
        var count = 0
        var skippedDuplicates = 0
        for (file in files) {
            checkCancelled(shouldCancel)
            val relativeParent = file.parentFile?.let { parent ->
                sourceDirectory.toPath()
                    .relativize(parent.toPath())
                    .toString()
                    .replace(File.separatorChar, '/')
                    .takeUnless { it == "." }
                    ?.let(ExtendedFileOperations::safeSegments)
                    ?.joinToString("/")
            }.orEmpty()
            val outputParent = when {
                target.moveRecordingOnPublish -> RecordingRestoreDestinationResolver.oppoCategory(relativeParent)
                target.flattenDirectories -> ""
                else -> relativeParent
            }
            val relativeSuffix = if (outputParent.isEmpty()) "/" else "/$outputParent/"
            val relativePath = if (target.restoreToBackupFolders) {
                resolveBackupFolderRelativePath(outputParent, target.relativePath)
            } else {
                target.relativePath + relativeSuffix
            }
            val displayName = ExtendedFileOperations.safeSegment(file.name)
            val contentDigest = duplicateIndex?.digest(file)
            if (contentDigest != null && duplicateIndex.contains(relativePath, file.length(), contentDigest)) {
                skippedDuplicates++
                continue
            }
            val mimeType = mimeTypeFor(file.name)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                // OPPO 录音机可能依赖文件移入事件，因此先在同一存储卷写入暂存目录。
                val initialPath = if (target.moveRecordingOnPublish) {
                    RecordingRestoreDestinationResolver.GENERIC_RELATIVE_PATH.trimEnd('/') + relativeSuffix
                } else {
                    relativePath
                }
                put(MediaStore.MediaColumns.RELATIVE_PATH, initialPath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val outputUri = context.contentResolver.insert(target.collection, values)
                ?: throw IOException("无法在公共存储中创建恢复文件")
            try {
                val expectedBytes = file.length()
                val sourceDigest = if (target.verifyRecordingBytes) MessageDigest.getInstance("SHA-256") else null
                val copiedBytes = context.contentResolver.openOutputStream(outputUri, "wt")?.use { output ->
                    file.inputStream().use { input ->
                        val source = if (sourceDigest == null) input else DigestInputStream(input, sourceDigest)
                        ExtendedFileOperations.copyWithCancellation(source, output, shouldCancel)
                    }
                } ?: throw IOException("无法写入恢复文件")
                if (copiedBytes != expectedBytes) {
                    throw IOException("恢复文件字节数校验失败")
                }
                if (sourceDigest != null) {
                    val restoredDigest = context.contentResolver.openInputStream(outputUri)?.use { input ->
                        recordingDigest(input, shouldCancel)
                    }
                    if (restoredDigest == null || !restoredDigest.contentEquals(sourceDigest.digest())) {
                        throw IOException("恢复录音内容校验失败")
                    }
                }
                checkCancelled(shouldCancel)
                val published = ContentValues().apply {
                    if (target.moveRecordingOnPublish) put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                val updatedRows = context.contentResolver.update(outputUri, published, null, null)
                if (updatedRows <= 0) {
                    throw IOException("无法发布恢复文件（媒体库未更新）")
                }
                count++
                if (contentDigest != null) {
                    duplicateIndex.register(relativePath, expectedBytes, contentDigest)
                }
            } catch (error: Throwable) {
                runCatching { context.contentResolver.delete(outputUri, null, null) }
                throw error
            }
            if (target.moveRecordingOnPublish || target.scanAfterPublish) {
                scanPublishedMedia(context, outputUri, mimeType)
            }
        }
        return MediaRestoreReport(count, skippedDuplicates)
    }

    /**
     * 在一次相册恢复中按目标文件夹和大小缓存现有媒体摘要，避免重复读取同一批照片或视频。
     *
     * MediaStore 查询与流式摘要计算均由调用方的 IO 协程执行。现有条目摘要按大小惰性构建，
     * 新发布文件会同步加入内存集合，确保同一归档中的重复条目也只发布一次。
     *
     * @param context 用于查询 MediaStore 内容 URI 的应用上下文。
     * @param collection 照片或视频对应的 MediaStore 集合 URI。
     * @param shouldCancel 流式读取前检查的协作式取消回调。
     */
    private class MediaStoreDuplicateIndex(
        private val context: Context,
        private val collection: Uri,
        private val shouldCancel: () -> Boolean
    ) {
        /** 按目标相对目录缓存候选媒体 ID 和已计算的内容摘要。 */
        private val folders = HashMap<String, FolderIndex>()

        /**
         * 计算归档文件的 SHA-256 内容键。
         *
         * @param file 待恢复媒体文件。
         * @return 可用于摘要集合比较的 Base64 内容键。
         * @throws IOException 当源文件无法读取时传播。
         * @throws CancellationException 当摘要计算期间任务取消时传播。
         */
        fun digest(file: File): String = file.inputStream().use { input ->
            MediaRestoreSupport.digestKey(MediaRestoreSupport.sha256(input, shouldCancel))
        }

        /**
         * 检查当前目录中是否已有相同字节的媒体，并为该文件大小惰性建立摘要集合。
         *
         * @param relativePath 本次恢复的目标相对目录。
         * @param size 待恢复文件字节数。
         * @param contentDigest 待恢复文件的 SHA-256 内容键。
         * @return 该目录中存在同摘要媒体时返回 `true`。
         * @throws IOException 当 MediaStore 目录查询失败时抛出。
         * @throws CancellationException 当读取现有媒体期间任务取消时传播。
         */
        fun contains(relativePath: String, size: Long, contentDigest: String): Boolean {
            val folder = folders.getOrPut(relativePath) { queryFolder(relativePath) }
            val knownDigests = folder.digestsBySize.getOrPut(size) {
                folder.candidatesBySize[size].orEmpty().mapNotNullTo(LinkedHashSet()) { uri ->
                    checkCancelled(shouldCancel)
                    val input = try {
                        context.contentResolver.openInputStream(uri)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: IOException) {
                        null
                    } catch (_: SecurityException) {
                        null
                    } ?: return@mapNotNullTo null
                    try {
                        input.use { existing ->
                            MediaRestoreSupport.digestKey(MediaRestoreSupport.sha256(existing, shouldCancel))
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: IOException) {
                        null
                    } catch (_: SecurityException) {
                        null
                    }
                }
            }
            return contentDigest in knownDigests
        }

        /**
         * 将刚发布的文件摘要写入同目录大小索引，覆盖 MediaStore 索引更新稍有延迟的时间窗。
         *
         * @param relativePath 文件已发布的目标相对目录。
         * @param size 文件已验证的字节数。
         * @param contentDigest 文件已计算的 SHA-256 内容键。
         */
        fun register(relativePath: String, size: Long, contentDigest: String) {
            val folder = folders.getOrPut(relativePath) { queryFolder(relativePath) }
            folder.digestsBySize.getOrPut(size) { LinkedHashSet() }.add(contentDigest)
        }

        /**
         * 查询目标文件夹内全部媒体 ID 和长度，供后续按长度过滤并惰性计算摘要。
         *
         * @param relativePath 规范的 MediaStore 目标文件夹相对路径。
         * @return 仅保存正长度候选 URI 的文件夹索引。
         * @throws IOException 当 MediaStore 未返回查询游标时抛出。
         */
        private fun queryFolder(relativePath: String): FolderIndex {
            val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE)
            val cursor = context.contentResolver.query(
                collection,
                projection,
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
                arrayOf(relativePath),
                null
            ) ?: throw IOException("无法查询目标媒体文件夹")
            val candidatesBySize = HashMap<Long, MutableList<Uri>>()
            cursor.use {
                val idColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val sizeColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                while (it.moveToNext()) {
                    checkCancelled(shouldCancel)
                    val size = it.getLong(sizeColumn)
                    if (size >= 0L) {
                        val uri = android.content.ContentUris.withAppendedId(collection, it.getLong(idColumn))
                        candidatesBySize.getOrPut(size) { ArrayList() }.add(uri)
                    }
                }
            }
            return FolderIndex(candidatesBySize, HashMap())
        }

        /**
         * 保存目录现有媒体候选和按大小惰性构建的 SHA-256 集合。
         *
         * @property candidatesBySize MediaStore URI 按文件字节数分组的候选集合。
         * @property digestsBySize 已经读取并计算完成的摘要集合。
         */
        private data class FolderIndex(
            val candidatesBySize: Map<Long, List<Uri>>,
            val digestsBySize: MutableMap<Long, MutableSet<String>>
        )
    }

    /**
     * 生成照片或视频实际恢复与相同内容跳过数量的中文结果说明。
     *
     * @param label 面向用户的媒体名称。
     * @param report 本类媒体的新增和去重统计。
     * @param unit 数量单位。
     * @return 始终包含实际新增数，并在有跳过项时附加其数量。
     */
    private fun buildGalleryRestoreMessage(label: String, report: MediaRestoreReport, unit: String): String = buildString {
        append("已恢复相册$label ${report.restoredCount} $unit")
        if (report.skippedDuplicateCount > 0) {
            append("，跳过相同内容 ${report.skippedDuplicateCount} $unit")
        }
    }

    /**
     * 在调用方的 IO 线程上分块读取已写入的录音，计算内容摘要用于发布前核验。
     *
     * @param input 待读取的录音流，由调用方关闭。
     * @param shouldCancel 取消状态检测回调。
     * @return 录音字节的 SHA-256 摘要。
     * @throws IOException 当读取失败时抛出。
     * @throws CancellationException 当校验被取消时抛出。
     */
    private fun recordingDigest(input: InputStream, shouldCancel: () -> Boolean): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(ExtendedFileOperations.COPY_BUFFER_BYTES)
        while (true) {
            checkCancelled(shouldCancel)
            val read = input.read(buffer)
            if (read < 0) return digest.digest()
            digest.update(buffer, 0, read)
        }
    }

    /**
     * 在调用方的 IO 线程上查询已发布媒体的实际路径，然后异步请求系统扫描。
     * 厂商媒体库可能在重命名时调整文件名，必须使用查询结果。查询或扫描申请失败时保留已验证的文件。
     *
     * @param context 应用上下文，用于查询媒体条目并申请扫描。
     * @param uri 已发布的媒体条目 URI。
     * @param mimeType 已写入媒体库的媒体 MIME 类型。
     * @return 无返回值；扫描请求失败时不影响已发布媒体。
     */
    @Suppress("DEPRECATION")
    private fun scanPublishedMedia(context: Context, uri: Uri, mimeType: String) {
        runCatching {
            val path = context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATA),
                null,
                null,
                null
            )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            if (!path.isNullOrBlank()) {
                MediaScannerConnection.scanFile(context.applicationContext, arrayOf(path), arrayOf(mimeType), null)
            }
        }
    }

    /**
     * 检查当前进程是否具备读取照片或视频的运行时权限（兼容 Android 10–15+）。
     *
     * @param context 应用上下文。
     * @param images `true` 检测照片读取权限，`false` 检测视频读取权限。
     * @return 已授权返回 `true`。
     */
    private fun canReadVisualMedia(context: Context, images: Boolean): Boolean {
        val permission = if (images) {
            android.Manifest.permission.READ_MEDIA_IMAGES
        } else {
            android.Manifest.permission.READ_MEDIA_VIDEO
        }
        if (hasPermission(context, permission)) return true
        if (android.os.Build.VERSION.SDK_INT >= 34 && hasPermission(
                context,
                android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
        ) return true
        return android.os.Build.VERSION.SDK_INT <= 32 && hasPermission(
            context,
            android.Manifest.permission.READ_EXTERNAL_STORAGE
        )
    }

    /**
     * 检查单个 Android 权限是否已授予。
     *
     * @param context 应用上下文。
     * @param permission 权限常量名。
     * @return 已授予返回 `true`。
     */
    private fun hasPermission(context: Context, permission: String) =
        androidx.core.content.ContextCompat.checkSelfPermission(context, permission) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    /**
     * 按文件扩展名推断标准 MIME 类型。
     *
     * @param fileName 文件名。
     * @return MIME 字符串，无法识别时回退为 `application/octet-stream`。
     */
    private fun mimeTypeFor(fileName: String): String {
        val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    }

    /**
     * 返回笔记或录音类型在归档 `extended/` 下的子目录名。
     *
     * @param type 扩展数据类型。
     * @return 目录名（`"notes"` 或 `"recordings"`）。
     */
    private fun folderName(type: ExtendedDataType): String = when (type) {
        ExtendedDataType.NOTES -> "notes"
        ExtendedDataType.RECORDINGS -> "recordings"
        else -> error("类型 $type 不对应用户自定义文件夹")
    }

    /**
     * 使用浮点秒数计算吞吐速率（字节/秒），避免 `totalBytes > 9.22 GB` 时 `Long` 乘法溢出。
     *
     * @param totalBytes 已累计处理的字节数。
     * @param elapsedNanos 已经过的时间（纳秒）。
     * @return 非负速率值；字节数或耗时非正时返回 `0L`。
     */
    internal fun computeTransferSpeedBytesPerSec(totalBytes: Long, elapsedNanos: Long): Long {
        if (totalBytes <= 0L || elapsedNanos <= 0L) return 0L
        return (totalBytes / (elapsedNanos / 1_000_000_000.0)).toLong().coerceAtLeast(0L)
    }

    /**
     * 以 `.tmp` 临时文件 + 原子替换策略显式按 UTF-8 写入文本，避免中断或重命名失败破坏既有文件。
     *
     * @param targetFile 最终落盘目标文件。
     * @param content 待写入的 UTF-8 文本内容。
     * @throws IOException 当写入或替换目标文件失败时抛出，并尽力清理临时文件。
     */
    internal fun writeTextAtomicallyUtf8(targetFile: File, content: String) {
        targetFile.parentFile?.mkdirs()
        val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        try {
            tmpFile.writeText(content, Charsets.UTF_8)
            try {
                Files.move(
                    tmpFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmpFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } catch (failure: Exception) {
            runCatching { tmpFile.delete() }
            throw failure
        }
    }

    /**
     * 检查取消状态并在已取消时抛出 [CancellationException]。
     *
     * @param shouldCancel 取消回调。
     */
    private fun checkCancelled(shouldCancel: () -> Boolean) {
        if (shouldCancel()) throw CancellationException("扩展数据备份或恢复已取消")
    }

    /**
     * 公共媒体库恢复目标描述。
     *
     * @property collection 目标 MediaStore 集合 URI。
     * @property relativePath 目标公共目录相对路径前缀，按备份目录恢复时作为归档根目录文件的回退位置。
     * @property verifyRecordingBytes 是否在发布前回读并校验录音字节。
     * @property moveRecordingOnPublish 是否将暂存录音移入目标目录并立即请求扫描。
     * @property flattenDirectories 是否将文件直接写入目标目录根层，由 MediaStore 分配同名文件的唯一文件名。
     * @property restoreToBackupFolders 是否直接使用归档中的相对目录，适用于照片和视频。
     * @property scanAfterPublish 是否在发布完成后异步请求系统扫描，扫描失败不影响已恢复文件。
     * @property skipIdenticalMedia 是否在目标相对路径发现内容完全一致的照片或视频时跳过。
     */
    private data class RestoreTarget(
        val collection: Uri,
        val relativePath: String,
        val verifyRecordingBytes: Boolean = false,
        val moveRecordingOnPublish: Boolean = false,
        val flattenDirectories: Boolean = false,
        val restoreToBackupFolders: Boolean = false,
        val scanAfterPublish: Boolean = false,
        val skipIdenticalMedia: Boolean = false
    )

    /**
     * 单次媒体分类过滤复制的汇总结果。
     *
     * @property totalFiles 实际复制的文件总数。
     * @property totalBytes 实际复制的字节总数。
     * @property folders 分文件夹明细列表。
     */
    private data class MediaCopyReport(
        val totalFiles: Int,
        val totalBytes: Long,
        val folders: List<GalleryManifestFolderEntry>
    )

    /**
     * 预扫描阶段收集的单个待复制媒体条目描述。
     *
     * @property id MediaStore 条目 ID。
     * @property name 已安全清理的目标文件名。
     * @property normalizedFolder 规范化后的相对文件夹路径。
     * @property bucketName MediaStore 原始桶名称（用于文件夹名兜底）。
     */
    private data class MediaCopyTask(
        val id: Long,
        val name: String,
        val normalizedFolder: String,
        val bucketName: String?
    )

    /**
     * 文件夹清单统计可变累加器。
     */
    private class MutableManifestFolderStats(
        val relativePath: String,
        val displayName: String,
        var fileCount: Int = 0,
        var totalSizeBytes: Long = 0L
    )
}
