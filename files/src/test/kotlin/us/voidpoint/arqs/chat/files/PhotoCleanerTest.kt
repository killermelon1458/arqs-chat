package us.voidpoint.arqs.chat.files

import org.junit.Assert.*
import org.junit.Test

class PhotoCleanerTest {
    @Test
    fun jpegCleans() {
        // minimal valid-ish JPEG with APP1 exif orientation 6, COM, trailing
        val soi = byteArrayOf(0xFF.toByte(),0xD8.toByte())
        val app0 = byteArrayOf(0xFF.toByte(),0xE0.toByte(),0,2,0) // JFIF? keep only if JFIF; make non-jfif dropped. Use JFIF
        // Build JFIF app0 properly
        val jfif = "JFIF\u0000".toByteArray(Charsets.ISO_8859_1)
        val app0Full = byteArrayOf(0xFF.toByte(),0xE0.toByte()) + byteArrayOf(0,(2+jfif.size).toByte()) + jfif
        // exif app1 with orientation 6
        val tiff = buildTiff(6)
        val exifPayload = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + tiff
        val app1 = byteArrayOf(0xFF.toByte(),0xE1.toByte()) + byteArrayOf(((exifPayload.size+2)/256).toByte(), ((exifPayload.size+2)%256).toByte()) + exifPayload
        val com = byteArrayOf(0xFF.toByte(),0xFE.toByte(),0,5) + "GPS".toByteArray()
        val sos = byteArrayOf(0xFF.toByte(),0xDA.toByte(),0,2,0) // minimal SOS len 2 (invalid but structure)
        val eoi = byteArrayOf(0xFF.toByte(),0xD9.toByte())
        val img = "IMAGEDATA".toByteArray()
        val data = soi + app0Full + app1 + com + sos + img + eoi + "TRAIL".toByteArray()
        val cleaned = PhotoCleaner.clean(data)
        assertNotNull(cleaned)
        val s = String(cleaned!!, Charsets.ISO_8859_1)
        assertFalse(s.contains("GPS"))
        assertFalse(s.contains("TRAIL"))
        assertTrue(s.contains("IMAGEDATA"))
        // orientation kept: exif app1 with 0x0112
        assertTrue(s.contains("Exif"))
        // The orientation segment is exactly the one-tag block, right after JFIF.
        val kept = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + buildTiff(6)
        val segment = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), 0, (kept.size + 2).toByte()) + kept
        assertArrayEquals(soi + app0Full + segment + sos + img + eoi, cleaned)
        assertArrayEquals(cleaned, PhotoCleaner.clean(cleaned))
        // Cut anywhere before the end marker: refused, never partly cleaned.
        for (length in 0 until data.size - "TRAIL".length) assertNull("$length", PhotoCleaner.clean(data.copyOf(length)))
    }

    @Test
    fun pngCleans() {
        val sig = byteArrayOf(0x89.toByte(),0x50,0x4E,0x47,0x0D,0x0A,0x1A,0x0A)
        fun chunk(name: String, data: ByteArray): ByteArray {
            val len = data.size
            val out = ArrayList<Byte>()
            out.add((len shr 24).toByte()); out.add((len shr 16).toByte()); out.add((len shr 8).toByte()); out.add(len.toByte())
            for (c in name.toByteArray()) out.add(c)
            for (b in data) out.add(b)
            val crcInput = name.toByteArray() + data
            var crc = 0xFFFFFFFF.toInt()
            for (byte in crcInput) {
                var c = crc xor (byte.toInt() and 0xFF)
                for (k in 0..7) c = if ((c and 1)==1) (c ushr 1) xor 0xEDB88320.toInt() else c ushr 1
                crc = c
            }
            crc = crc xor 0xFFFFFFFF.toInt()
            out.add((crc shr 24).toByte()); out.add((crc shr 16).toByte()); out.add((crc shr 8).toByte()); out.add(crc.toByte())
            return out.toByteArray()
        }
        val ihdr = ByteArray(13)
        val idat = "IMAGEDATA".toByteArray()
        val exifData = buildTiff(6)
        val eXIf = chunk("eXIf", exifData)
        val iend = chunk("IEND", ByteArray(0))
        val data = sig + chunk("IHDR", ihdr) + eXIf + chunk("IDAT", idat) + iend + "TRAIL".toByteArray()
        // add unknown chunk with GPS
        val gpsChunk = chunk("GPS ", "GPS".toByteArray())
        val data2 = sig + chunk("IHDR", ihdr) + gpsChunk + eXIf + chunk("IDAT", idat) + iend + "TRAIL".toByteArray()
        val cleaned = PhotoCleaner.clean(data2)!!
        val s = String(cleaned, Charsets.ISO_8859_1)
        assertFalse(s.contains("GPS"))
        assertFalse(s.contains("TRAIL"))
        assertTrue(s.contains("IMAGEDATA"))
        assertTrue(s.indexOf("eXIf") in 0 until s.indexOf("IDAT"))
        for (length in 0 until data2.size - "TRAIL".length) assertNull("$length", PhotoCleaner.clean(data2.copyOf(length)))
        val again = PhotoCleaner.clean(cleaned)
        assertArrayEquals(cleaned, again)
    }

    @Test
    fun webpCleans() {
        // minimal RIFF WebP with VP8X, EXIF orientation 6, XMP, trailing
        val tiff = buildTiff(6)
        // build EXIF chunk
        fun webpChunk(id: String, data: ByteArray): ByteArray {
            val pad = if (data.size % 2 == 1) 1 else 0
            val out = ArrayList<Byte>()
            for (c in id.toByteArray()) out.add(c)
            val s = data.size
            out.add((s and 0xFF).toByte()); out.add(((s shr 8) and 0xFF).toByte()); out.add(((s shr 16) and 0xFF).toByte()); out.add(((s shr 24) and 0xFF).toByte())
            for (b in data) out.add(b)
            if (pad == 1) out.add(0)
            return out.toByteArray()
        }
        val vp8x = ByteArray(10)
        vp8x[0] = (0x08 or 0x04).toByte() // exif+xmp flags
        val chunks = webpChunk("VP8X", vp8x) + webpChunk("VP8 ", "IMAGEDATA".toByteArray()) + webpChunk("EXIF", tiff) + webpChunk("XMP ", "XMPDATA".toByteArray())
        val riffSize = 4 + chunks.size
        val data = "RIFF".toByteArray() + byteArrayOf((riffSize and 0xFF).toByte(), ((riffSize shr 8) and 0xFF).toByte(), ((riffSize shr 16) and 0xFF).toByte(), ((riffSize shr 24) and 0xFF).toByte()) + "WEBP".toByteArray() + chunks + "TRAIL".toByteArray()
        val cleaned = PhotoCleaner.clean(data)!!
        val s = String(cleaned, Charsets.ISO_8859_1)
        assertFalse(s.contains("XMPDATA"))
        assertFalse(s.contains("TRAIL"))
        assertTrue(s.contains("IMAGEDATA"))
        // flag 0x08 kept, 0x04 cleared
        assertEquals(0x08, cleaned[20].toInt())
        for (length in 0 until data.size - "TRAIL".length) assertNull("$length", PhotoCleaner.clean(data.copyOf(length)))
        // second clean no-op
        val again = PhotoCleaner.clean(cleaned)
        assertArrayEquals(cleaned, again)
    }

    @Test
    fun truncatedAndUnknownReturnNull() {
        assertNull(PhotoCleaner.clean(byteArrayOf(1,2,3)))
        assertNull(PhotoCleaner.clean("hello".toByteArray()))
        // truncated jpeg
        assertNull(PhotoCleaner.clean(byteArrayOf(0xFF.toByte(),0xD8.toByte(),0xFF.toByte(),0xD9.toByte()).copyOf(3)))
    }

    private fun buildTiff(orientation: Int): ByteArray {
        val tiff = ArrayList<Byte>()
        tiff.add(0x4D); tiff.add(0x4D); tiff.add(0x00); tiff.add(0x2A)
        tiff.add(0x00); tiff.add(0x00); tiff.add(0x00); tiff.add(0x08)
        tiff.add(0x00); tiff.add(0x01)
        tiff.add(0x01); tiff.add(0x12)
        tiff.add(0x00); tiff.add(0x03)
        tiff.add(0x00); tiff.add(0x00); tiff.add(0x00); tiff.add(0x01)
        tiff.add(0x00); tiff.add(orientation.toByte())
        tiff.add(0x00); tiff.add(0x00)
        tiff.add(0x00); tiff.add(0x00); tiff.add(0x00); tiff.add(0x00)
        return tiff.toByteArray()
    }
}
