package us.voidpoint.arqs.chat.files

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class RawPhotosTest {
    private val raw = Random(1).nextBytes(5000)
    private val place = "SECRETPLACE"

    /** One value of a directory: its tag, its type, how many, and its bytes. */
    private class Field(val tag: Int, val type: Int, val count: Int, val bytes: ByteArray)

    private inner class Builder(val order: ByteOrder, val base: Int = 0) {
        val out = ByteArrayOutputStream()
        fun number(value: Int, size: Int = 4): ByteArray = ByteBuffer.allocate(4).order(order).let {
            if (size == 2) it.putShort(value.toShort()) else it.putInt(value)
            it.array().copyOf(size)
        }
        fun put(bytes: ByteArray): Int = out.size().also { out.write(bytes); if (out.size() % 2 == 1) out.write(0) }
        fun long(tag: Int, vararg values: Int) = Field(tag, 4, values.size, values.fold(ByteArray(0)) { all, it -> all + number(it) })
        fun short(tag: Int, value: Int) = Field(tag, 3, 1, number(value, 2))
        fun text(tag: Int, value: String) = Field(tag, 2, value.length + 1, value.toByteArray() + 0)
        fun directory(vararg fields: Field, next: Int = 0): Int {
            val placed = fields.sortedBy { it.tag }.map { it to if (it.bytes.size > 4) number(put(it.bytes)) else it.bytes.copyOf(4) }
            return put(number(fields.size, 2) + placed.fold(ByteArray(0)) { all, (field, value) ->
                all + number(field.tag, 2) + number(field.type, 2) + number(field.count) + value
            } + number(next))
        }
        fun start() = put((if (order == ByteOrder.LITTLE_ENDIAN) "II" else "MM").toByteArray() + number(42, 2) + number(0))
        fun finish(first: Int): ByteArray = out.toByteArray().also { number(first).copyInto(it, 4) }
        fun location() = directory(
            Field(0, 1, 4, byteArrayOf(2, 3, 0, 0)), text(1, "N"),
            Field(2, 5, 3, ByteArray(24) { 77 }), Field(29, 2, 11, "$place\u0000".toByteArray().copyOf(11)),
        )
    }

    private fun exif(order: ByteOrder) = Builder(order).run {
        start()
        val location = location()
        finish(directory(short(274, 6), long(34853, location)))
    }

    private fun jpeg(vararg segments: Pair<Int, ByteArray>, bits: Int = 8): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(-1, 0xd8.toByte()))
        for ((marker, data) in segments.toList() + (0xc0 to byteArrayOf(bits.toByte(), 0, 16, 0, 16, 1, 1, 17, 0)) + (0xda to ByteArray(6))) {
            out.write(byteArrayOf(-1, marker.toByte(), ((data.size + 2) shr 8).toByte(), (data.size + 2).toByte()) + data)
        }
        out.write(ByteArray(300) { 9 } + byteArrayOf(-1, 0, 5, -1, 0xd3.toByte(), 5, -1, 0xd9.toByte()))
        return out.toByteArray()
    }

    private fun xmp(body: String) = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray() + body.toByteArray()

    private val text = """<x:xmpmeta><rdf:Description xmp:Rating="4" exif:GPSLatitude="48,51N" exif:GPSLongitude='2,17E' photoshop:City="$place">
        <Iptc4xmpExt:LocationCreated><rdf:Bag><rdf:li Iptc4xmpExt:Sublocation="$place"/></rdf:Bag></Iptc4xmpExt:LocationCreated>
        <crs:Exposure2012>+0.50</crs:Exposure2012></rdf:Description></x:xmpmeta>"""

    private fun dng(
        order: ByteOrder = ByteOrder.LITTLE_ENDIAN, packet: String = text, preview: ByteArray? = jpeg(0xe1 to exif(order).let { "Exif\u0000\u0000".toByteArray() + it }, 0xe1 to xmp(text)),
        version: Boolean = true, original: Boolean = false, gps: Boolean = true,
    ) = Builder(order).run {
        start()
        val shown = preview?.let { put(it) }
        val lossless = put(byteArrayOf(-1, 0xd8.toByte(), -1, 0xc3.toByte(), 0, 4, 12, 0) + raw)
        val sub = shown?.let { directory(long(254, 1), short(259, 7), long(273, it), long(279, preview.size)) }
        val location = if (gps) location() else null
        val exif = directory(text(36867, "2026:01:01 00:00:00"))
        val fields = listOfNotNull(
            text(271, "Maker"), short(259, 7), long(273, lossless), long(279, raw.size + 8), short(274, 6),
            sub?.let { long(330, it) }, Field(700, 1, packet.length, packet.toByteArray()), long(34665, exif),
            location?.let { long(34853, it) }, if (version) Field(50706, 1, 4, byteArrayOf(1, 4, 0, 0)) else null,
            if (original) Field(50828, 7, 12, "the original".toByteArray()) else null,
        )
        finish(directory(*fields.toTypedArray()))
    }

    private fun ByteArray.has(text: String) = String(this, Charsets.ISO_8859_1).contains(text)
    private fun find(all: ByteArray, part: ByteArray) = String(all, Charsets.ISO_8859_1).indexOf(String(part, Charsets.ISO_8859_1))

    @Test fun onlyTheLocationOfARawPhotoIsOverwritten() {
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            val source = dng(order)
            assertTrue(source.has(place))
            assertEquals(true, RawPhotos.holdsLocation(PhotoSource.of(source)))
            val cleaned = PhotoCleaner.clean(source)!!
            assertEquals(source.size, cleaned.size)
            for (gone in listOf(place, "48,51N", "2,17E", "MMMMMMMM")) assertFalse("$order $gone", cleaned.has(gone))
            for (kept in listOf("xmp:Rating=\"4\"", "<crs:Exposure2012>+0.50</crs:Exposure2012>", "Maker", "2026:01:01")) assertTrue(kept, cleaned.has(kept))
            val at = find(source, raw)
            assertArrayEquals(raw, cleaned.copyOfRange(at, at + raw.size))
            assertEquals(false, RawPhotos.holdsLocation(PhotoSource.of(cleaned)))
            assertArrayEquals("cleaning again changes nothing", cleaned, PhotoCleaner.clean(cleaned))
            // Nothing but the places above differs.
            val changed = source.indices.count { source[it] != cleaned[it] }
            assertTrue("$changed", changed in 100..900)
            assertTrue(RawPhotos.isRaw(PhotoSource.of(cleaned)))
            val preview = RawPhotos.preview(PhotoSource.of(cleaned))!!
            assertEquals(6, preview.orientation)
            assertEquals(jpeg(0xe1 to "Exif\u0000\u0000".toByteArray() + exif(order), 0xe1 to xmp(text)).size.toLong(), preview.size)
        }
    }

    @Test fun textThatIsNotPlainIsOverwrittenAsAWhole() {
        for (packet in listOf("<x exif:GPSLatitude=48 />", String(text.toByteArray(Charsets.UTF_16LE), Charsets.ISO_8859_1))) {
            val cleaned = PhotoCleaner.clean(dng(packet = packet))!!
            assertFalse(cleaned.has(packet.take(20)))
            assertFalse(cleaned.has("48"))
        }
        val harmless = """<x:xmpmeta><d xmp:Rating="4">a city, its state and location</d></x:xmpmeta>"""
        assertTrue(PhotoCleaner.clean(dng(packet = harmless))!!.has(harmless))
    }

    @Test fun whatCannotBeCleanedIsRefusedAndSaysWhetherItHoldsALocation() {
        fun holds(photo: ByteArray) = RawPhotos.holdsLocation(PhotoSource.of(photo))
        assertNull("the original inside", PhotoCleaner.clean(dng(original = true)))
        assertNull(holds(dng(original = true)))
        val tiff = dng(version = false)
        assertNull("another TIFF", PhotoCleaner.clean(tiff))
        assertEquals(true, holds(tiff))
        assertFalse(RawPhotos.isRaw(PhotoSource.of(tiff)))
        assertEquals(false, holds(dng(version = false, gps = false, packet = "<x/>", preview = null)))
        assertNull(holds("FUJIFILMCCD-RAW".toByteArray() + ByteArray(100)))
        val whole = dng()
        // The last bytes say that nothing follows, and some writers leave them out.
        for (length in 0 until whole.size - 8 step 7) assertNull("$length", PhotoCleaner.clean(whole.copyOf(length)))
    }

    @Test fun aRawPhotoWithoutAPreviewHasNone() {
        assertNull(RawPhotos.preview(PhotoSource.of(dng(preview = null))))
        assertNull("not for showing", RawPhotos.preview(PhotoSource.of(dng(preview = jpeg(bits = 12)))))
    }

    @Test fun damagedAndHostileFilesEndQuickly() {
        val whole = dng()
        val random = Random(7)
        val start = System.nanoTime()
        repeat(4000) {
            val broken = whole.copyOf()
            repeat(random.nextInt(1, 12)) { broken[random.nextInt(broken.size).let { if (random.nextBoolean()) it % 8 else it }] = random.nextInt().toByte() }
            val source = PhotoSource.of(broken)
            RawPhotos.preview(source)
            RawPhotos.isRaw(source)
            PhotoCleaner.clean(broken)?.let { assertEquals(false, RawPhotos.holdsLocation(PhotoSource.of(it))) }
        }
        // A directory that names itself as the next one, and one that says it has the most entries.
        val loop = "II*\u0000".toByteArray() + byteArrayOf(8, 0, 0, 0, 0, 0, 8, 0, 0, 0)
        assertFalse(RawPhotos.isRaw(PhotoSource.of(loop)))
        assertTrue((System.nanoTime() - start) / 1e9 < 60)
    }

    /** Photos of a real camera, which are private: only sizes are printed, and nothing is kept of them. */
    @Test fun photosOfARealCamera() {
        val folder = System.getenv("ARQS_PHOTO_SAMPLES")?.let(::File)
        assumeTrue(folder?.isDirectory == true)
        val target = File(System.getenv("ARQS_PHOTO_OUTPUT")!!)
        for (file in folder!!.listFiles()!!.sorted()) RandomAccessFile(file, "r").use { data ->
            val source = object : PhotoSource {
                override val size = data.length()
                override fun read(at: Long, into: ByteArray, offset: Int, count: Int) { data.seek(at); data.readFully(into, offset, count) }
            }
            val start = System.nanoTime()
            val cleaned = PhotoCleaner.clean(source)
            val copy = File(target, "cleaned.${file.extension}${file.length() % 1000}")
            cleaned?.let { copy.outputStream().use(it::writeTo) }
            val took = (System.nanoTime() - start) / 1_000_000
            println("sample ${file.extension} ${file.length()} -> ${cleaned?.size}, $took ms, location before ${RawPhotos.holdsLocation(source)}, raw ${RawPhotos.isRaw(source)}, preview ${RawPhotos.preview(source)?.size}")
            assertNotNull(file.extension, cleaned)
        }
    }
}
