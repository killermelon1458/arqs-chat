package us.voidpoint.arqs.chat.files

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AvatarFrameTest {
    private val revision = 7L
    private val content = ByteArray(1000) { (it * 31 + 17).toByte() }
    private val sha256 = sha256Hex(content)
    private val encoded = FileFrame.encodeAvatar(AvatarFrame(revision, content))

    @Test
    fun roundTrip() {
        val decoded = FileFrame.decodeAvatar(encoded)!!
        assertEquals(revision, decoded.revision)
        assertArrayEquals(content, decoded.content)
    }

    @Test
    fun emptyContentRoundTrip() {
        val decoded = FileFrame.decodeAvatar(FileFrame.encodeAvatar(AvatarFrame(1, ByteArray(0))))!!
        assertEquals(1L, decoded.revision)
        assertTrue(decoded.content.isEmpty())
    }

    @Test
    fun fileFrameIsRejectedByAvatarDecoder() {
        val file = SingleFile(UUID.randomUUID(), "photo.png", "image/png", Instant.now(), content)
        assertNull(FileFrame.decodeAvatar(FileFrame.encode(file)))
    }

    @Test
    fun avatarFrameIsRejectedByFileDecoder() {
        assertNull(FileFrame.decode(encoded))
    }

    @Test
    fun tamperedContentIsRejected() {
        val changed = encoded.copyOf().also { it[encoded.size - 1] = (it[encoded.size - 1] + 1).toByte() }
        assertNull(FileFrame.decodeAvatar(changed))
    }

    @Test
    fun wrongSizeFieldIsRejected() {
        assertNull(FileFrame.decodeAvatar(frame("{\"revision\":\"$revision\",\"size\":\"999\",\"sha256\":\"$sha256\",\"purpose\":\"avatar\"}")))
    }

    @Test
    fun revisionZeroIsRejected() {
        assertNull(FileFrame.decodeAvatar(frame("{\"revision\":\"0\",\"size\":\"1000\",\"sha256\":\"$sha256\",\"purpose\":\"avatar\"}")))
    }

    @Test
    fun revisionLeadingZeroIsRejected() {
        assertNull(FileFrame.decodeAvatar(frame("{\"revision\":\"01\",\"size\":\"1000\",\"sha256\":\"$sha256\",\"purpose\":\"avatar\"}")))
    }

    @Test
    fun negativeRevisionIsRejected() {
        assertNull(FileFrame.decodeAvatar(frame("{\"revision\":\"-1\",\"size\":\"1000\",\"sha256\":\"$sha256\",\"purpose\":\"avatar\"}")))
    }

    @Test
    fun extraFieldIsRejected() {
        assertNull(FileFrame.decodeAvatar(frame("{\"revision\":\"$revision\",\"size\":\"1000\",\"sha256\":\"$sha256\",\"purpose\":\"avatar\",\"extra\":\"x\"}")))
    }

    @Test
    fun truncatedFrameIsRejected() {
        assertNull(FileFrame.decodeAvatar(encoded.copyOf(encoded.size - 1)))
        assertNull(FileFrame.decodeAvatar(encoded.copyOf(7)))
    }

    private fun frame(metadata: String): ByteArray {
        val bytes = metadata.toByteArray(UTF_8)
        val payload = ByteArray(FileLimits.FRAME_HEADER_BYTES + bytes.size + content.size)
        byteArrayOf(0, 'A'.code.toByte(), 'C'.code.toByte(), 'F'.code.toByte(), 1, 2).copyInto(payload)
        payload[6] = (bytes.size ushr 8).toByte()
        payload[7] = bytes.size.toByte()
        bytes.copyInto(payload, FileLimits.FRAME_HEADER_BYTES)
        content.copyInto(payload, FileLimits.FRAME_HEADER_BYTES + bytes.size)
        return payload
    }
}
