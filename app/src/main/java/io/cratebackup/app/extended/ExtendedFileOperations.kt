package io.cratebackup.app.extended

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CancellationException

internal enum class RecordingFileKind {
    AUDIO,
    ATTACHMENT
}

/** Pure file and MIME helpers shared by the extended archive importer and JVM regression tests. */
internal object ExtendedFileOperations {
    const val COPY_BUFFER_BYTES: Int = 64 * 1024

    fun safeSegment(name: String?): String {
        val cleaned = name.orEmpty()
            .replace('/', '_')
            .replace('\\', '_')
            .filterNot { it == '\u0000' }
        return cleaned.takeUnless { it.isBlank() || it == "." || it == ".." } ?: "unnamed"
    }

    fun safeSegments(path: String): List<String> = path
        .replace('\\', '/')
        .split('/')
        .filter { it.isNotBlank() && it != "." && it != ".." }
        .map(::safeSegment)

    fun uniqueDestination(file: File): File {
        if (!file.exists()) return file
        val base = file.nameWithoutExtension
        val extension = file.extension.takeIf { it.isNotBlank() }?.let { ".$it" }.orEmpty()
        var suffix = 1
        var candidate: File
        do {
            candidate = File(file.parentFile, "${base}_$suffix$extension")
            suffix++
        } while (candidate.exists())
        return candidate
    }

    fun recordingFileKind(mimeType: String?): RecordingFileKind =
        if (mimeType?.startsWith("audio/", ignoreCase = true) == true) {
            RecordingFileKind.AUDIO
        } else {
            RecordingFileKind.ATTACHMENT
        }

    /**
     * Copies one provider stream to a fresh destination file. A missing provider stream is an error,
     * and any partial target is removed on I/O failure or cancellation.
     */
    fun copyToFile(
        sourceName: String,
        target: File,
        shouldCancel: () -> Boolean = { false },
        openInput: () -> InputStream?
    ): Long {
        checkCancelled(shouldCancel)
        if (target.exists()) throw IOException("目标文件已存在：$sourceName")
        val input = openInput() ?: throw IOException("无法读取文件 $sourceName：来源未提供数据流")
        try {
            target.parentFile?.mkdirs()
            input.use { source ->
                FileOutputStream(target).use { output ->
                    return copyWithCancellation(source, output, shouldCancel)
                }
            }
        } catch (error: Throwable) {
            runCatching { target.delete() }
            throw error
        }
    }

    /** Copies in bounded chunks and checks cancellation before every read and after the final read. */
    fun copyWithCancellation(
        input: InputStream,
        output: OutputStream,
        shouldCancel: () -> Boolean = { false }
    ): Long {
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var copied = 0L
        while (true) {
            checkCancelled(shouldCancel)
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            output.write(buffer, 0, count)
            copied += count
        }
        checkCancelled(shouldCancel)
        return copied
    }

    private fun checkCancelled(shouldCancel: () -> Boolean) {
        if (shouldCancel()) throw CancellationException("Extended data copy was cancelled")
    }
}
