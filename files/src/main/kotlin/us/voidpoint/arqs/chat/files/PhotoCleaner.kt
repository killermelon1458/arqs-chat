package us.voidpoint.arqs.chat.files

import java.util.zip.CRC32

/**
 * Removes location and other metadata from a photo without re-encoding its pixels. Only what is
 * needed to show the picture is kept, so anything unknown is dropped, including data appended after
 * the image (motion-photo video, secondary images). The orientation is written back on its own. A raw
 * photo is the exception: it keeps everything but its location, see [RawPhotos].
 * Null for another format or for any damage: a caller never gets partly cleaned data.
 */
object PhotoCleaner {
    fun clean(bytes: ByteArray): ByteArray? = clean(PhotoSource.of(bytes))?.let { runCatching { it.toByteArray() }.getOrNull() }

    /** Reads what it needs to know now, and the rest when the result is written. */
    fun clean(source: PhotoSource): CleanedSource? = runCatching {
        val b = PhotoBytes(source)
        when {
            b.matches(0, "\u00ff\u00d8") -> jpeg(b)
            b.matches(0, "\u0089PNG\r\n\u001a\n") -> png(b)
            b.matches(0, "RIFF") && b.matches(8, "WEBP") -> webp(b)
            b.matches(0, "GIF87a") || b.matches(0, "GIF89a") -> GifCleaner.clean(b)
            b.matches(4, "ftyp") -> HeifCleaner.clean(b)
            Tiff.starts(b, 0) -> RawPhotos.clean(b)
            else -> null
        }
    }.getOrNull() // a place outside the file means that it is damaged

    private fun ByteArray.matches(at: Int, text: String) =
        size >= at + text.length && text.indices.all { this[at + it] == text[it].code.toByte() }

    private fun ByteArray.number(at: Int, length: Int, little: Boolean): Long =
        (0 until length).fold(0L) { value, i ->
            value or ((this[at + i].toLong() and 0xff) shl 8 * (if (little) i else length - 1 - i))
        }

    /** The orientation tag of a TIFF block, or null when there is nothing to keep. */
    internal fun orientation(tiff: ByteArray): Int? = runCatching {
        val little = tiff.matches(0, "II")
        if (!little && !tiff.matches(0, "MM")) return null
        val directory = tiff.number(4, 4, little).toInt()
        val count = tiff.number(directory, 2, little).toInt()
        (0 until count).asSequence().map { directory + 2 + 12 * it }
            .firstOrNull { tiff.number(it, 2, little) == 0x0112L }
            ?.let { tiff.number(it + 8, 2, little).toInt() }
            ?.takeIf { it in 2..8 }
    }.getOrNull()

    /** A TIFF block holding the orientation and nothing else. */
    internal fun tiff(orientation: Int) = byteArrayOf(
        0x4d, 0x4d, 0, 42, 0, 0, 0, 8, 0, 1, 1, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0, 0, 0, 0, 0,
    )

    private fun jpeg(b: PhotoBytes): CleanedSource? {
        val out = PieceList()
        out.add(byteArrayOf(0xff.toByte(), 0xd8.toByte()))
        var first = 1
        var turned: Int? = null
        var at = 2L
        while (true) {
            if (b.u8(at) != 0xff) return null
            while (b.u8(at) == 0xff) at++
            val marker = b.u8(at++)
            if (marker == 0xd9) break
            if (marker == 0x01 || marker in 0xd0..0xd7) continue
            if (marker == 0x00 || marker == 0xd8) return null
            val length = b.number(at, 2)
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
                orientation(b.copy(data + 6, at + length))?.let { turned = it }
            }
            if (keep) {
                if (marker == 0xe0 && first == 1) {
                    // A piece of its own, as the orientation goes right after it.
                    out.add(b.copy(at - 2, at + length))
                    first = out.length
                } else out.copy(at - 2, at + length)
            }
            at += length
            if (marker == 0xda) {
                // Entropy-coded data runs to the next marker other than a stuffed byte or a restart.
                val end = b.marker(at)
                out.copy(at, end)
                at = end
            }
        }
        turned?.let {
            val block = tiff(it)
            out.add(
                byteArrayOf(0xff.toByte(), 0xe1.toByte(), 0, (block.size + 8).toByte()) +
                    "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + block,
                first,
            )
        }
        out.add(byteArrayOf(0xff.toByte(), 0xd9.toByte()))
        return CleanedSource(b.source, out.pieces)
    }

    private val PNG_KEPT = setOf(
        "IHDR", "PLTE", "IDAT", "IEND", "tRNS", "gAMA", "cHRM", "sRGB", "iCCP", "sBIT", "bKGD", "pHYs",
        "acTL", "fcTL", "fdAT",
    )

    private fun png(b: PhotoBytes): CleanedSource? {
        val out = PieceList()
        out.add(b.copy(0, 8))
        var picture = -1
        var turned: Int? = null
        var at = 8L
        do {
            val length = b.number(at, 4)
            if (length > b.size - at - 12) return null
            val type = b.text(at + 4, 4)
            val end = at + 12 + length
            if (type == "eXIf") turned = orientation(b.copy(at + 8, at + 8 + length))
            if (type in PNG_KEPT) {
                if (type == "IDAT" && picture < 0) {
                    picture = out.length
                    // Never joined to what is before it, as the orientation goes between.
                    out.add(b.copy(at, at + 8))
                    out.copy(at + 8, end)
                } else out.copy(at, end)
            }
            at = end
        } while (type != "IEND")
        val rotation = turned
        if (rotation != null && picture >= 0) {
            val block = "eXIf".toByteArray() + tiff(rotation)
            val crc = CRC32().apply { update(block) }.value
            out.add(
                byteArrayOf(0, 0, 0, (block.size - 4).toByte()) + block + ByteArray(4) { (crc shr 24 - 8 * it).toByte() },
                picture,
            )
        }
        return CleanedSource(b.source, out.pieces)
    }

    private val WEBP_KEPT = setOf("VP8 ", "VP8L", "VP8X", "ALPH", "ANIM", "ANMF", "ICCP")

    private fun webp(b: PhotoBytes): CleanedSource? {
        val end = b.number(4, 4, true) + 8
        if (end > b.size || end < 20) return null
        val out = PieceList()
        var turned: Int? = null
        var flags: ByteArray? = null
        var at = 12L
        while (at < end) {
            val size = b.number(at + 4, 4, true)
            if (size > end - at - 8) return null
            val id = b.text(at, 4)
            if (id == "EXIF") {
                // Some writers repeat the JPEG prefix inside the chunk.
                val skip = if (b.matches(at + 8, "Exif\u0000\u0000")) 6 else 0
                turned = orientation(b.copy(at + 8 + skip, at + 8 + size))
            }
            if (id in WEBP_KEPT) {
                if (id == "VP8X") {
                    // Changed below, when it is known what is left.
                    val header = b.copy(at, at + 8 + size)
                    if (header.size < 9) return null
                    flags = header
                    out.add(header)
                } else out.copy(at, at + 8 + size)
                if (size and 1 == 1L) out.add(ByteArray(1))
            }
            at += 8 + size + (size and 1)
        }
        flags?.let { header ->
            var kept = header[8].toInt() and 0x0c.inv()
            turned?.let {
                kept = kept or 0x08
                val block = tiff(it)
                out.add("EXIF".toByteArray() + byteArrayOf(block.size.toByte(), 0, 0, 0) + block)
            }
            header[8] = kept.toByte()
        }
        val total = 4 + out.pieces.sumOf { it.size }
        out.add("RIFF".toByteArray() + ByteArray(4) { (total shr 8 * it).toByte() } + "WEBP".toByteArray(), 0)
        return CleanedSource(b.source, out.pieces)
    }
}
