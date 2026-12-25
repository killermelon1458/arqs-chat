package us.voidpoint.arqs.chat.files

import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileFrameTest {
    private val file = SingleFile(
        UUID.randomUUID(), "a \"quoted\" name.bin", "application/octet-stream", Instant.ofEpochMilli(5),
        ByteArray(1000) { it.toByte() },
    )

    @Test
    fun roundTrip() {
        val decoded = FileFrame.decode(FileFrame.encode(file))!!
        assertEquals(file.transferId, decoded.transferId)
        assertEquals(file.name, decoded.name)
        assertEquals(file.createdAt, decoded.createdAt)
        assertArrayEquals(file.content, decoded.content)
    }

    @Test
    fun anythingNotExactlyAsEncodedIsRejected() {
        val frame = FileFrame.encode(file)
        assertNull(FileFrame.decode(frame.copyOf(frame.size - 1)))
        assertNull(FileFrame.decode(frame.copyOf(frame.size + 1)))
        assertNull(FileFrame.decode(frame.copyOf(7)))
        for (index in listOf(0, 4, 5, 6, 7, 8, frame.size - 1)) {
            val changed = frame.copyOf().also { it[index] = (it[index] + 1).toByte() }
            assertNull("byte $index", FileFrame.decode(changed))
        }
    }

    @Test
    fun metadataBoundCoversTheEncodedFrame() {
        val frame = FileFrame.encode(file)
        val metadata = frame.size - FileLimits.FRAME_HEADER_BYTES - file.content.size
        assertTrue(metadata <= FileFrame.maxMetadataBytes(file.name, file.mediaType))
    }

    @Test
    fun hostileNamesNeverFormPathsOrHideTheirExtension() {
        assertEquals("passwd", FileNames.sanitize("../../etc/passwd"))
        assertEquals("evil.exe", FileNames.sanitize("C:\\dir\\evil.exe"))
        assertEquals("file", FileNames.sanitize(".."))
        assertEquals("file", FileNames.sanitize("\u0000\n"))
        assertEquals("photogpj.exe", FileNames.sanitize("photo\u202egpj.exe"))
        assertEquals("hidden", FileNames.sanitize("  ..hidden.. "))
        val long = FileNames.sanitize("é".repeat(400) + ".pdf")
        assertTrue(long.toByteArray().size <= 255)
        assertTrue(long.endsWith(".pdf"))
        assertTrue("shortened in the middle", "\u2026" in long && long.startsWith("é"))
        assertEquals(long, FileNames.sanitize(long))
        val huge = FileNames.sanitize("a".repeat(1_000_000) + ".averyveryverylongextension")
        assertTrue(huge.toByteArray().size <= 255 && huge.endsWith(".averyveryverylongextension"))
        val emoji = FileNames.sanitize("\uD83D\uDE00".repeat(200))
        assertTrue(emoji.toByteArray().size <= 255)
        assertFalse(emoji.last().isHighSurrogate())
        assertEquals("application/octet-stream", FileNames.mediaType("text/html; charset=x"))
        assertEquals("image/png", FileNames.mediaType("IMAGE/PNG"))
    }
}
