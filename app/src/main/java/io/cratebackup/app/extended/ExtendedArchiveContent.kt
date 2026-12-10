package io.cratebackup.app.extended

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import io.cratebackup.app.data.ExtendedDataSourceStore
import io.cratebackup.app.domain.ExtendedDataType
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CancellationException
import org.json.JSONObject

internal data class ExtendedContentResult(
    val success: Boolean,
    val itemCount: Int,
    val message: String
)

/** Copies user-selected documents and gallery media into or out of an extended-data archive. */
internal object ExtendedArchiveContent {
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

    fun restoreSelectedFolder(
        context: Context,
        type: ExtendedDataType,
        extendedDir: File,
        shouldCancel: () -> Boolean = { false }
    ): ExtendedContentResult {
        checkCancelled(shouldCancel)
        val source = File(extendedDir, folderName(type))
        if (!source.isDirectory) return ExtendedContentResult(false, 0, "归档中没有${type.label}文件")

        return when (type) {
            ExtendedDataType.NOTES -> {
                val count = copyFilesToMediaStore(
                    context,
                    source,
                    RestoreTarget(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        "${Environment.DIRECTORY_DOWNLOADS}/CrateBackup/Notes"
                    ),
                    shouldCancel
                )
                if (count == 0) {
                    ExtendedContentResult(false, 0, "归档中没有可恢复的${type.label}文件")
                } else {
                    ExtendedContentResult(
                        true,
                        count,
                        "已恢复 $count 个${type.label}文件到 Download/CrateBackup/Notes"
                    )
                }
            }

            ExtendedDataType.RECORDINGS -> restoreRecordings(context, source, shouldCancel)
            else -> ExtendedContentResult(false, 0, "不支持恢复${type.label}文件夹")
        }
    }

    private fun restoreRecordings(
        context: Context,
        source: File,
        shouldCancel: () -> Boolean
    ): ExtendedContentResult {
        val audioFiles = ArrayList<File>()
        val attachmentFiles = ArrayList<File>()
        source.walkTopDown().forEach { file ->
            checkCancelled(shouldCancel)
            if (file.isFile) {
                when (ExtendedFileOperations.recordingFileKind(mimeTypeFor(file.name))) {
                    RecordingFileKind.AUDIO -> audioFiles.add(file)
                    RecordingFileKind.ATTACHMENT -> attachmentFiles.add(file)
                }
            }
        }
        val totalAudio = if (audioFiles.isNotEmpty()) {
            copyFilesToMediaStore(
                context,
                source,
                RestoreTarget(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    "${Environment.DIRECTORY_MUSIC}/CrateBackup/Recordings"
                ),
                shouldCancel,
                explicitFiles = audioFiles
            )
        } else 0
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
            )
        } else 0
        val total = totalAudio + totalAttachments
        if (total == 0) return ExtendedContentResult(false, 0, "归档中没有可恢复的录音或附件")

        val destinations = buildList {
            if (totalAudio > 0) add("音频 $totalAudio 个（Music/CrateBackup/Recordings）")
            if (totalAttachments > 0) {
                add("其他附件 $totalAttachments 个（Download/CrateBackup/RecordingAttachments）")
            }
        }.joinToString("，")
        return ExtendedContentResult(true, total, "已恢复 $destinations")
    }

    fun backupGallery(
        context: Context,
        extendedDir: File,
        shouldCancel: () -> Boolean = { false }
    ): ExtendedContentResult {
        checkCancelled(shouldCancel)
        val canReadImages = canReadVisualMedia(context, images = true)
        val canReadVideos = canReadVisualMedia(context, images = false)
        if (!canReadImages && !canReadVideos) {
            return ExtendedContentResult(false, 0, "请先授予照片或视频访问权限")
        }

        val galleryDir = File(extendedDir, "gallery").apply { mkdirs() }
        val imageCount = if (canReadImages) {
            copyMediaCollection(
                context,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                File(galleryDir, "photos"),
                shouldCancel
            )
        } else 0
        val videoCount = if (canReadVideos) {
            copyMediaCollection(
                context,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                File(galleryDir, "videos"),
                shouldCancel
            )
        } else 0
        checkCancelled(shouldCancel)

        File(galleryDir, "gallery_manifest.json").writeText(
            JSONObject()
                .put("imageCount", imageCount)
                .put("videoCount", videoCount)
                .put("authorizedImages", canReadImages)
                .put("authorizedVideos", canReadVideos)
                .put("exportedAtEpochMs", System.currentTimeMillis())
                .toString(2),
            Charsets.UTF_8
        )
        val total = imageCount + videoCount
        val detail = buildList {
            if (canReadImages) add("照片 $imageCount 张")
            if (canReadVideos) add("视频 $videoCount 个")
        }.joinToString("，")
        return ExtendedContentResult(true, total, "已备份 $detail（按当前授权范围）")
    }

    fun hasVisualReadPermission(context: Context): Boolean =
        canReadVisualMedia(context, images = true) || canReadVisualMedia(context, images = false)

    fun restoreGallery(
        context: Context,
        extendedDir: File,
        shouldCancel: () -> Boolean = { false }
    ): ExtendedContentResult {
        checkCancelled(shouldCancel)
        val galleryDir = File(extendedDir, "gallery")
        if (!galleryDir.isDirectory) return ExtendedContentResult(false, 0, "归档中没有照片或视频")

        val photos = File(galleryDir, "photos")
        val videos = File(galleryDir, "videos")
        val imageCount = if (photos.isDirectory) {
            copyFilesToMediaStore(
                context,
                photos,
                RestoreTarget(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    "${Environment.DIRECTORY_PICTURES}/CrateBackup/Restored"
                ),
                shouldCancel
            )
        } else 0
        val videoCount = if (videos.isDirectory) {
            copyFilesToMediaStore(
                context,
                videos,
                RestoreTarget(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    "${Environment.DIRECTORY_MOVIES}/CrateBackup/Restored"
                ),
                shouldCancel
            )
        } else 0
        val total = imageCount + videoCount
        if (total == 0) return ExtendedContentResult(false, 0, "归档中没有可恢复的照片或视频")
        return ExtendedContentResult(true, total, "已恢复照片 $imageCount 张、视频 $videoCount 个")
    }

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
                count += ExtendedFileOperations.copyToFile(
                    sourceName = childName,
                    target = target,
                    shouldCancel = shouldCancel,
                    openInput = { context.contentResolver.openInputStream(child.uri) }
                ).let { 1 }
            }
        }
        return count
    }

    private fun copyMediaCollection(
        context: Context,
        collection: Uri,
        destination: File,
        shouldCancel: () -> Boolean
    ): Int {
        destination.mkdirs()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH
        )
        var count = 0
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
            while (cursor.moveToNext()) {
                checkCancelled(shouldCancel)
                val id = cursor.getLong(idColumn)
                val name = ExtendedFileOperations.safeSegment(cursor.getString(nameColumn))
                val relativePath = if (pathColumn >= 0 && !cursor.isNull(pathColumn)) {
                    cursor.getString(pathColumn)
                } else ""
                val parent = ExtendedFileOperations.safeSegments(relativePath).fold(destination) { current, segment ->
                    File(current, segment)
                }
                val target = ExtendedFileOperations.uniqueDestination(File(parent, name))
                val mediaUri = Uri.withAppendedPath(collection, id.toString())
                ExtendedFileOperations.copyToFile(
                    sourceName = name,
                    target = target,
                    shouldCancel = shouldCancel,
                    openInput = { context.contentResolver.openInputStream(mediaUri) }
                )
                count++
            }
        } ?: throw IOException("无法读取媒体库")
        return count
    }

    private fun copyFilesToMediaStore(
        context: Context,
        sourceDirectory: File,
        target: RestoreTarget,
        shouldCancel: () -> Boolean,
        explicitFiles: List<File>? = null
    ): Int {
        val files = explicitFiles ?: sourceDirectory.walkTopDown().filter { it.isFile }.toList()
        var count = 0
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
            val relativePath = listOf(target.relativePath, relativeParent)
                .filter { it.isNotBlank() }
                .joinToString("/") + "/"
            val mimeType = mimeTypeFor(file.name)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, ExtendedFileOperations.safeSegment(file.name))
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val outputUri = context.contentResolver.insert(target.collection, values)
                ?: throw IOException("无法在公共存储中创建 ${file.name}")
            try {
                context.contentResolver.openOutputStream(outputUri, "w")?.use { output ->
                    file.inputStream().use { input ->
                        ExtendedFileOperations.copyWithCancellation(input, output, shouldCancel)
                    }
                } ?: throw IOException("无法写入 ${file.name}")
                checkCancelled(shouldCancel)
                val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                val updatedRows = context.contentResolver.update(outputUri, published, null, null)
                if (updatedRows <= 0) {
                    throw IOException("无法发布恢复文件 ${file.name}（媒体库未更新）")
                }
                count++
            } catch (error: Throwable) {
                runCatching { context.contentResolver.delete(outputUri, null, null) }
                throw error
            }
        }
        return count
    }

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

    private fun hasPermission(context: Context, permission: String) =
        androidx.core.content.ContextCompat.checkSelfPermission(context, permission) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun mimeTypeFor(fileName: String): String {
        val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    }

    private fun folderName(type: ExtendedDataType): String = when (type) {
        ExtendedDataType.NOTES -> "notes"
        ExtendedDataType.RECORDINGS -> "recordings"
        else -> error("No selected folder for $type")
    }

    private fun checkCancelled(shouldCancel: () -> Boolean) {
        if (shouldCancel()) throw CancellationException("扩展数据备份或恢复已取消")
    }

    private data class RestoreTarget(val collection: Uri, val relativePath: String)
}
