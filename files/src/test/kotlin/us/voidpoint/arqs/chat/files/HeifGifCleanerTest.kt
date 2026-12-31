package us.voidpoint.arqs.chat.files

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class HeifGifCleanerTest {
    private fun join(vararg parts: ByteArray) = parts.fold(ByteArray(0)) { a, b -> a + b }
    private fun n(value: Int, size: Int) = ByteArray(size) { (value shr 8 * (size - 1 - it)).toByte() }
    private fun t(text: String) = text.toByteArray(Charsets.ISO_8859_1)
    private fun box(type: String, vararg body: ByteArray) = join(*body).let { join(n(it.size + 8, 4), t(type), it) }
    private fun full(type: String, version: Int, vararg body: ByteArray) = box(type, n(version shl 24, 4), *body)

    private val pixels = t("coded-picture-bytes")
    private val exif = join(n(0, 4), PhotoCleaner.tiff(6), t("GPS 51.5N 0.1W"))
    private val xmp = t("<x:xmpmeta>GPSLatitude</x:xmpmeta>")

    /** A HEIC with a picture, an Exif item and an XMP item, a user description and a vendor video. */
    private fun heic(method: Int = 0, pictureType: String = "hvc1"): ByteArray {
        val items = listOf(pictureType to pixels, "Exif" to exif, "mime" to xmp)
        fun meta(start: Int): ByteArray {
            var at = start
            val locations = items.mapIndexed { i, (_, data) ->
                join(n(i + 1, 2), n(method, 2), n(0, 2), n(1, 2), n(at, 4), n(data.size, 4)).also { at += data.size }
            }
            return full(
                "meta", 0,
                full("hdlr", 0, n(0, 4), t("pict"), ByteArray(12), t("vendor name\u0000")),
                full("iinf", 0, n(items.size, 2), *items.mapIndexed { i, (type, _) ->
                    full("infe", 2, n(i + 1, 2), n(0, 2), t(type), t("IMG_HOME.heic\u0000"))
                }.toTypedArray()),
                full("iloc", 1, n(0x4400, 2), n(items.size, 2), *locations.toTypedArray()),
                box("iprp", box("ipco", box("irot", n(1, 1)), box("udes", t("my house")))),
                box("uuid", t("secret-uuid-data")),
            )
        }
        val ftyp = box("ftyp", t("heic"), n(0, 4), t("mif1"))
        val data = ftyp.size + meta(0).size + 8
        return join(
            ftyp, meta(data), box("mdat", join(pixels, exif, xmp, t("unreferenced GPS"))),
            box("mpvd", t("motion video")), t("trailer"),
        )
    }

    private fun ByteArray.has(text: String) = String(this, Charsets.ISO_8859_1).contains(text)

    @Test fun heicKeepsThePictureAndOrientationAndNothingElse() {
        val source = heic()
        val cleaned = PhotoCleaner.clean(source)!!
        assertEquals("same length up to the last box", source.size - "trailer".length, cleaned.size)
        assertEquals("the picture does not move", String(source, Charsets.ISO_8859_1).indexOf("coded-"),
            String(cleaned, Charsets.ISO_8859_1).indexOf("coded-picture-bytes"))
        for (gone in listOf("GPS", "xmpmeta", "IMG_HOME", "my house", "secret", "vendor", "motion", "trailer")) {
            assertFalse(gone, cleaned.has(gone))
        }
        val block = join(n(0, 4), PhotoCleaner.tiff(6))
        assertArrayEquals(block + ByteArray(exif.size - block.size), cleaned.copyOfRange(
            String(cleaned, Charsets.ISO_8859_1).indexOf("MM\u0000*") - 4,
            String(cleaned, Charsets.ISO_8859_1).indexOf("MM\u0000*") - 4 + exif.size,
        ))
        assertEquals(true, cleaned.has("irot"))
        assertArrayEquals("cleaning again changes nothing", cleaned, PhotoCleaner.clean(cleaned))
    }

    @Test fun heicThatCannotBeAccountedForIsRefused() {
        assertNull("item construction from items", PhotoCleaner.clean(heic(method = 2)))
        assertNull("a JPEG item", PhotoCleaner.clean(heic(pictureType = "jpeg")))
        assertNull("a sequence", PhotoCleaner.clean(heic() .let { it.copyOf(it.size - 7) + box("moov") }))
        assertNull("cut short", PhotoCleaner.clean(heic().copyOf(60)))
    }

    @Test fun gifKeepsFramesAndTheLoopOnly() {
        val head = join(t("GIF89a"), byteArrayOf(1, 0, 1, 0, 0x80.toByte(), 0, 0), ByteArray(6))
        val loop = join(byteArrayOf(0x21, 0xff.toByte(), 11), t("NETSCAPE2.0"), byteArrayOf(3, 1, 0, 0, 0))
        val control = byteArrayOf(0x21, 0xf9.toByte(), 4, 0, 10, 0, 0, 0)
        val frame = byteArrayOf(0x2c, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x44, 1, 0)
        val comment = join(byteArrayOf(0x21, 0xfe.toByte(), 3), t("GPS"), byteArrayOf(0))
        val app = join(byteArrayOf(0x21, 0xff.toByte(), 11), t("XMP DataXMP"), byteArrayOf(3), t("GPS"), byteArrayOf(0))
        val source = join(head, loop, comment, app, control, frame, control, frame, byteArrayOf(0x3b), t("GPS after"))
        assertArrayEquals(
            join(head, loop, control, frame, control, frame, byteArrayOf(0x3b)), PhotoCleaner.clean(source),
        )
        assertNull("no trailer", PhotoCleaner.clean(join(head, frame)))
    }
}
