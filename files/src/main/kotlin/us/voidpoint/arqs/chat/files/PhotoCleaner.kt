package us.voidpoint.arqs.chat.files

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/**
 * Removes location and other metadata from a photo without re-encoding its pixels. Only what is
 * needed to show the picture is kept, so anything unknown is dropped, including data appended after
 * the image (motion-photo video, secondary images). The orientation is written back on its own.
 * Null for another format or for any damage: a caller never gets partly cleaned data.
 */
object PhotoCleaner {
    fun clean(bytes: ByteArray): ByteArray? = runCatching {
        when {
            bytes.matches(0, "\u00ff\u00d8") -> jpeg(bytes)
            bytes.matches(0, "\u0089PNG\r\n\u001a\n") -> png(bytes)
            bytes.matches(0, "RIFF") && bytes.matches(8, "WEBP") -> webp(bytes)
            bytes.matches(0, "GIF87a") || bytes.matches(0, "GIF89a") -> GifCleaner.clean(bytes)
            bytes.matches(4, "ftyp") -> HeifCleaner.clean(bytes)
            else -> null
        }
    }.getOrNull() // an index out of range is a damaged file

    private fun ByteArray.matches(at: Int, text: String) =
        size >= at + text.length && text.indices.all { this[at + it] == text[it].code.toByte() }

    private fun ByteArray.u8(at: Int) = this[at].toInt() and 0xff

    private fun ByteArray.number(at: Int, length: Int, little: Boolean): Long =
        (0 until length).fold(0L) { value, i ->
            value or (u8(at + i).toLong() shl 8 * (if (little) i else length - 1 - i))
        }

    /** The orientation tag of a TIFF block, or null when there is nothing to keep. */
    internal fun orientation(tiff: ByteArray): Int? = runCatching {
        val little = tiff.matches(0, "II")
        if (!little && !tiff.matches(0, "MM")) return null
        val directory = tiff.number(4, 4, little).toInt()
        val count = tiff.number(directory, 2, little).toInt()
        (0 until count).map { directory + 2 + 12 * it }
            .firstOrNull { tiff.number(it, 2, little) == 0x0112L }
            ?.let { tiff.number(it + 8, 2, little).toInt() }
            ?.takeIf { it in 2..8 }
    }.getOrNull()

    /** A TIFF block holding the orientation and nothing else. */
    internal fun tiff(orientation: Int) = byteArrayOf(
        0x4d, 0x4d, 0, 42, 0, 0, 0, 8, 0, 1, 1, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0, 0, 0, 0, 0,
    )

    private fun jpeg(b: ByteArray): ByteArray? {
        val body = ByteArrayOutputStream(b.size)
        var jfif = 0
        var turned: Int? = null
        var at = 2
        while (true) {
            if (b.u8(at) != 0xff) return null
            while (b.u8(at) == 0xff) at++
            val marker = b.u8(at++)
            if (marker == 0xd9) break
            if (marker == 0x01 || marker in 0xd0..0xd7) continue
            if (marker == 0x00 || marker == 0xd8) return null
            val length = b.number(at, 2, false).toInt()
            if (length < 2 || at + length > b.size) return null
            val data = at + 2
            val keep = when (marker) {
                0xe0 -> b.matches(data, "JFIF\u0000")
                0xe2 -> b.matches(data, "ICC_PROFILE\u0000")
                0xee -> b.matches(data, "Adobe")
                in 0xe0..0xef, 0xfe -> false
                else -> true
            }
            if (marker == 0xe1 && b.matches(data, "Exif\u0000\u0000")) {
                orientation(b.copyOfRange(data + 6, at + length))?.let { turned = it }
            }
            if (keep) {
                body.write(0xff)
                body.write(marker)
                body.write(b, at, length)
                if (marker == 0xe0 && jfif == 0) jfif = body.size()
            }
            at += length
            if (marker == 0xda) {
                // Entropy-coded data runs to the next marker other than a stuffed byte or a restart.
                val start = at
                while (!(b.u8(at) == 0xff && b.u8(at + 1) != 0x00 && b.u8(at + 1) !in 0xd0..0xd7)) at++
                body.write(b, start, at - start)
            }
        }
        val kept = body.toByteArray()
        val out = ByteArrayOutputStream(kept.size + 40)
        out.write(0xff)
        out.write(0xd8)
        out.write(kept, 0, jfif)
        turned?.let {
            val block = tiff(it)
            out.write(byteArrayOf(0xff.toByte(), 0xe1.toByte(), 0, (block.size + 8).toByte()))
            out.write("Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1))
            out.write(block)
        }
        out.write(kept, jfif, kept.size - jfif)
        out.write(0xff)
        out.write(0xd9)
        return out.toByteArray()
    }

    private val PNG_KEPT = setOf(
        "IHDR", "PLTE", "IDAT", "IEND", "tRNS", "gAMA", "cHRM", "sRGB", "iCCP", "sBIT", "bKGD", "pHYs",
        "acTL", "fcTL", "fdAT",
    )

    private fun png(b: ByteArray): ByteArray? {
        class Chunk(val type: String, val at: Int, val size: Int)
        val chunks = ArrayList<Chunk>()
        var turned: Int? = null
        var at = 8
        do {
            val length = b.number(at, 4, false)
            if (length < 0 || length > b.size - at - 12) return null
            val type = String(b, at + 4, 4, Charsets.ISO_8859_1)
            if (type == "eXIf") turned = orientation(b.copyOfRange(at + 8, at + 8 + length.toInt()))
            if (type in PNG_KEPT) chunks.add(Chunk(type, at, length.toInt() + 12))
            at += length.toInt() + 12
        } while (type != "IEND")
        val out = ByteArrayOutputStream(b.size)
        out.write(b, 0, 8)
        var written = false
        for (chunk in chunks) {
            val rotation = turned
            if (rotation != null && !written && chunk.type == "IDAT") {
                written = true
                val block = "eXIf".toByteArray() + tiff(rotation)
                val crc = CRC32().apply { update(block) }.value
                out.write(byteArrayOf(0, 0, 0, (block.size - 4).toByte()))
                out.write(block)
                out.write(ByteArray(4) { (crc shr 24 - 8 * it).toByte() })
            }
            out.write(b, chunk.at, chunk.size)
        }
        return out.toByteArray()
    }

    private val WEBP_KEPT = setOf("VP8 ", "VP8L", "VP8X", "ALPH", "ANIM", "ANMF", "ICCP")

    private fun webp(b: ByteArray): ByteArray? {
        val end = b.number(4, 4, true) + 8
        if (end > b.size || end < 20) return null
        val body = ByteArrayOutputStream(b.size)
        var turned: Int? = null
        var flagsAt = -1
        var at = 12
        while (at < end) {
            val size = b.number(at + 4, 4, true)
            if (size > end - at - 8) return null
            val id = String(b, at, 4, Charsets.ISO_8859_1)
            val padded = size.toInt() + (size.toInt() and 1)
            if (id == "EXIF") {
                // Some writers repeat the JPEG prefix inside the chunk.
                val skip = if (b.matches(at + 8, "Exif\u0000\u0000")) 6 else 0
                turned = orientation(b.copyOfRange(at + 8 + skip, at + 8 + size.toInt()))
            }
            if (id in WEBP_KEPT) {
                if (id == "VP8X") flagsAt = body.size() + 8
                body.write(b, at, 8 + size.toInt())
                if (size.toInt() and 1 == 1) body.write(0)
            }
            at += 8 + padded
        }
        val kept = body.toByteArray()
        val extra = ByteArrayOutputStream()
        if (flagsAt >= 0) {
            var flags = kept[flagsAt].toInt() and 0x0c.inv()
            turned?.let {
                flags = flags or 0x08
                val block = tiff(it)
                extra.write("EXIF".toByteArray())
                extra.write(byteArrayOf(block.size.toByte(), 0, 0, 0))
                extra.write(block)
            }
            kept[flagsAt] = flags.toByte()
        }
        val total = 4 + kept.size + extra.size()
        val out = ByteArrayOutputStream(total + 8)
        out.write("RIFF".toByteArray())
        out.write(ByteArray(4) { (total shr 8 * it).toByte() })
        out.write("WEBP".toByteArray())
        out.write(kept)
        extra.writeTo(out)
        return out.toByteArray()
    }
}
