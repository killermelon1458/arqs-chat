package us.voidpoint.arqs.chat.files

import java.io.ByteArrayOutputStream
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test

/** Files that somebody made to keep a phone busy or to fill its memory, as they are read when a chat is opened. */
class HostilePhotosTest {
    private fun be(value: Long, size: Int) = ByteArray(size) { (value shr 8 * (size - 1 - it)).toByte() }
    private fun le(value: Long, size: Int) = ByteArray(size) { (value shr 8 * it).toByte() }
    /** Says that it has 65,535 entries. */
    private val directory = "MM".toByteArray() + be(42, 2) + be(8, 4) + byteArrayOf(-1, -1)
    private val oriented = PhotoCleaner.tiff(6)

    private fun <T> quickly(what: String, run: () -> T): T {
        val start = System.nanoTime()
        val result = run()
        val took = Duration.ofNanos(System.nanoTime() - start)
        assertTrue("$what took $took", took < Duration.ofSeconds(2))
        return result
    }

    private fun png(vararg chunks: Pair<String, ByteArray>, fill: Int = 0): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 13, 10, 26, 10))
        fun put(type: String, data: ByteArray) = out.write(be(data.size.toLong(), 4) + type.toByteArray() + data + ByteArray(4))
        chunks.forEach { (type, data) -> put(type, data) }
        while (out.size() < fill) put("eXIf", directory)
        return out.toByteArray()
    }

    private fun jpeg(vararg blocks: ByteArray, fill: Int = 0): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(-1, 0xd8.toByte()))
        fun put(data: ByteArray) = "Exif\u0000\u0000".toByteArray().let { out.write(byteArrayOf(-1, 0xe1.toByte()) + be(it.size + data.size + 2L, 2) + it + data) }
        blocks.forEach(::put)
        while (out.size() < fill) put(directory)
        return out.toByteArray() + byteArrayOf(-1, 0xda.toByte())
    }

    @Test fun veryManyBlocksOfMetadataTakeNoLonger() {
        assertEquals(1, quickly("a PNG") { PhotoHeader.orientation(PhotoSource.of(png(fill = 4 shl 20))) })
        assertEquals(1, quickly("a JPEG") { PhotoHeader.orientation(PhotoSource.of(jpeg(fill = 4 shl 20))) })
        assertEquals(6, PhotoHeader.orientation(PhotoSource.of(png("eXIf" to oriented))))
        assertEquals(6, PhotoHeader.orientation(PhotoSource.of(jpeg(oriented))))
        assertEquals("after its end", 1, PhotoHeader.orientation(PhotoSource.of(png("IEND" to ByteArray(0), "eXIf" to oriented))))
    }

    @Test fun whatLiesBetweenTwoSegmentsIsSkipped() {
        val size = byteArrayOf(-1, 0xc0.toByte(), 0, 11, 8, 0, 20, 0, 30, 1, 1, 0x11, 0)
        for (stray in listOf(byteArrayOf(), byteArrayOf(0, 0), byteArrayOf(1, -1, 0, 5))) {
            val header = PhotoHeader.jpeg(PhotoSource.of(byteArrayOf(-1, 0xd8.toByte()) + stray + size + ByteArray(20)))
            assertEquals(stray.contentToString(), 30 to 20, header?.let { it.width to it.height })
        }
    }

    /** All its directories name the same long stretch, with sizes that differ a little. */
    private fun raw(size: Int, directories: Int, fill: ByteArray): ByteArray {
        val out = ByteArray(size)
        fun put(at: Int, bytes: ByteArray) { bytes.copyInto(out, at) }
        put(0, "II".toByteArray() + le(42, 2) + le(8, 4))
        val each = 2 + 12 * 8 + 4
        val picture = 8 + each * directories
        repeat(directories) { number ->
            val at = 8 + each * number
            val length = size - picture - 3L * number
            put(at, le(8, 2))
            listOf(
                259 to 7L, 273 to picture.toLong(), 279 to length, 324 to picture.toLong(), 325 to length - 1,
                513 to picture.toLong(), 514 to length - 2, 50706 to 1L,
            ).forEachIndexed { index, (tag, value) -> put(at + 2 + 12 * index, le(tag.toLong(), 2) + le(4, 2) + le(1, 4) + le(value, 4)) }
            put(at + each - 4, le(if (number == directories - 1) 0 else at + each.toLong(), 4))
        }
        put(picture, byteArrayOf(-1, 0xd8.toByte()))
        var at = picture + 2
        while (at + fill.size <= size) { put(at, fill); at += fill.size }
        return out
    }

    @Test fun aRawPhotoIsNotReadAgainAndAgain() {
        for (fill in listOf(byteArrayOf(-1, 0xfe.toByte(), 0, 2), byteArrayOf(-1))) {
            val photo = PhotoSource.of(raw(16 shl 20, 200, fill))
            assertTrue(quickly("the first look") { RawPhotos.isRaw(photo) })
            assertNull(quickly("its picture") { RawPhotos.preview(photo) })
        }
    }

    /** Never in memory: a beginning, and then one segment again and again. */
    private class Endless(private val head: ByteArray, private val segment: (Int) -> Byte, private val length: Int) : PhotoSource {
        override val size = 900L shl 20
        override fun read(at: Long, into: ByteArray, offset: Int, count: Int) {
            for (i in 0 until count) (at + i).let { into[offset + i] = if (it < head.size) head[it.toInt()] else segment(((it - head.size) % length).toInt()) }
        }
    }

    @Test fun anEndlessHeaderIsNotCollected() {
        val head = byteArrayOf(-1, 0xd8.toByte(), -1, 0xc0.toByte(), 0, 11, 8, -1, -1, -1, -1, 1, 1, 0x11, 0)
        val profile = byteArrayOf(-1, 0xe2.toByte(), -1, -1) + "ICC_PROFILE\u0000".toByteArray()
        val table = byteArrayOf(-1, 0xc4.toByte(), 0, 19) + ByteArray(17)
        val none = byteArrayOf(-1, 0xfe.toByte(), -1, -1)
        for ((what, start, length) in listOf(Triple("profiles", profile, 65537), Triple("tables", table, 21), Triple("remarks", none, 65537))) {
            assertNull(what, quickly(what) { LargeJpeg.open(Endless(head, { start.getOrElse(it) { 0 } }, length)) })
        }
    }

    @Test fun aMapSaysWhereItIs() {
        fun map(tag: Int) = "II".toByteArray() + le(42, 2) + le(8, 4) + le(1, 2) + le(tag.toLong(), 2) + le(4, 2) + le(1, 4) + le(5, 4) + le(0, 4)
        assertEquals(false, RawPhotos.holdsLocation(PhotoSource.of(map(256))))
        for (tag in listOf(33922, 34264, 34735)) assertEquals(true, RawPhotos.holdsLocation(PhotoSource.of(map(tag))))
    }
}
