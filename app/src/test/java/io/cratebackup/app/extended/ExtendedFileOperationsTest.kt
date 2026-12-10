package io.cratebackup.app.extended

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtendedFileOperationsTest {

    @Test
    fun nullSourceStreamFailsAndDoesNotCreateTarget() = withTempDirectory { directory ->
        val target = File(directory, "notes/export.txt")

        var thrown: IOException? = null
        try {
            ExtendedFileOperations.copyToFile(
                sourceName = "export.txt",
                target = target,
                openInput = { null }
            )
        } catch (error: IOException) {
            thrown = error
        }

        assertTrue("A missing source stream must be reported as an I/O failure", thrown != null)
        assertFalse("A missing source stream must not leave a destination file", target.exists())
    }

    @Test
    fun cancellationStopsBeforeReadingWholeSourceAndRemovesPartialDestination() = withTempDirectory { directory ->
        val totalBytes = ExtendedFileOperations.COPY_BUFFER_BYTES * 32L
        val source = CountingInputStream(totalBytes)
        val target = File(directory, "partial.bin")
        var thrown: java.util.concurrent.CancellationException? = null

        try {
            ExtendedFileOperations.copyToFile(
                sourceName = "large.bin",
                target = target,
                shouldCancel = { source.bytesRead >= ExtendedFileOperations.COPY_BUFFER_BYTES },
                openInput = { source }
            )
        } catch (error: java.util.concurrent.CancellationException) {
            thrown = error
        }

        assertTrue("Cancellation should propagate to the caller", thrown != null)
        assertTrue("Cancellation should stop input before the whole file is read", source.bytesRead < totalBytes)
        assertFalse("Cancellation should remove the partial destination", target.exists())
    }

    @Test
    fun pathSegmentsCannotRetainTraversalOrSeparators() {
        val segments = ExtendedFileOperations.safeSegments("photos/../private\\..\\secret")

        assertTrue("Traversal segments must be removed", segments.none { it == "." || it == ".." })
        assertTrue(
            "Each returned path segment must be a single safe name",
            segments.all { segment ->
                segment.isNotBlank() && '/' !in segment && '\\' !in segment
            }
        )

        val sanitized = ExtendedFileOperations.safeSegment("../outside\\folder")
        assertTrue(sanitized.isNotBlank())
        assertNotEquals("..", sanitized)
        assertFalse('/' in sanitized || '\\' in sanitized)
    }

    @Test
    fun duplicateDestinationsRemainUniqueAndKeepExtensions() = withTempDirectory { directory ->
        val original = File(directory, "voice memo.wav").apply { writeText("existing") }
        val collision = ExtendedFileOperations.uniqueDestination(original)

        assertNotEquals(original.absolutePath, collision.absolutePath)
        assertTrue("The extension should remain recognizable", collision.name.endsWith(".wav"))

        collision.writeText("second")
        val nextCollision = ExtendedFileOperations.uniqueDestination(original)
        assertNotEquals(collision.absolutePath, nextCollision.absolutePath)
        assertTrue(nextCollision.name.endsWith(".wav"))
    }

    @Test
    fun duplicateDestinationWithoutExtensionDoesNotInventOne() = withTempDirectory { directory ->
        val original = File(directory, "README").apply { writeText("existing") }
        val collision = ExtendedFileOperations.uniqueDestination(original)

        assertNotEquals(original.absolutePath, collision.absolutePath)
        assertFalse("A name without an extension should remain extensionless", collision.name.contains('.'))
    }

    @Test
    fun recordingMimeRoutesAudioSeparatelyFromAttachments() {
        assertEquals(
            RecordingFileKind.AUDIO,
            ExtendedFileOperations.recordingFileKind("Audio/MP4")
        )
        assertEquals(
            RecordingFileKind.AUDIO,
            ExtendedFileOperations.recordingFileKind("audio/ogg")
        )
        assertEquals(
            RecordingFileKind.ATTACHMENT,
            ExtendedFileOperations.recordingFileKind("image/jpeg")
        )
        assertEquals(
            RecordingFileKind.ATTACHMENT,
            ExtendedFileOperations.recordingFileKind(null)
        )
    }

    private class CountingInputStream(private val limit: Long) : InputStream() {
        var bytesRead: Long = 0
            private set

        override fun read(): Int {
            if (bytesRead >= limit) return -1
            bytesRead++
            return 0x41
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (bytesRead >= limit) return -1
            val count = minOf(length.toLong(), limit - bytesRead).toInt()
            buffer.fill(0x41, offset, offset + count)
            bytesRead += count
            return count
        }
    }

    private inline fun withTempDirectory(block: (File) -> Unit) {
        val directory = Files.createTempDirectory("extended-file-ops-test-").toFile()
        try {
            block(directory)
        } finally {
            directory.deleteRecursively()
        }
    }
}
