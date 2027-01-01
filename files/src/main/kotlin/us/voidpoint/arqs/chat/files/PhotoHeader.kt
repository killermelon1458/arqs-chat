package us.voidpoint.arqs.chat.files

/** What a JPEG says about itself before its picture data. */
class JpegHeader(
    val width: Int, val height: Int,
    /** Such a file has to be unpacked as a whole before anything of it can be shown. */
    val progressive: Boolean,
    /** Memory that unpacking a progressive one takes. */
    val unpacked: Long,
)

object PhotoHeader {
    /** Null for another format or a damaged file. */
    fun jpeg(source: PhotoSource): JpegHeader? = runCatching {
        val b = PhotoBytes(source)
        var found: JpegHeader? = null
        segments(b) { marker, at, _ ->
            if (marker in 0xc0..0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc) {
                val height = b.number(at + 1, 2).toInt()
                val width = b.number(at + 3, 2).toInt()
                val parts = (0 until b.u8(at + 5)).map { b.u8(at + 7 + 3 * it).let { value -> (value shr 4) to (value and 15) } }
                val most = parts.maxOf { it.first } * parts.maxOf { it.second }
                // Two bytes for each value of each colour, the coarser ones having fewer.
                val unpacked = 2L * width * height * parts.sumOf { it.first * it.second } / most
                found = JpegHeader(width, height, marker != 0xc0 && marker != 0xc1, unpacked)
            }
            found == null
        }
        found
    }.getOrNull()

    /** How a JPEG, PNG or WebP is to be turned, as its metadata says; 1 when it says nothing. */
    fun orientation(source: PhotoSource): Int = runCatching {
        val b = PhotoBytes(source)
        var found: Int? = null
        // The first one counts, whatever it says, so that a file with very many of them takes no longer.
        fun take(from: Long, to: Long) {
            val start = if (b.matches(from, EXIF)) from + EXIF.length else from
            found = PhotoCleaner.orientation(b.copy(start, minOf(to, start + MOST_BLOCK))) ?: 1
        }
        when {
            b.matches(0, "\u00ff\u00d8") -> segments(b) { marker, at, end ->
                if (marker == 0xe1 && b.matches(at, EXIF)) take(at, end)
                found == null
            }
            b.matches(1, "PNG") -> {
                var at = 8L
                while (at + 12 <= b.size && found == null) {
                    val end = at + 8 + b.number(at, 4)
                    if (b.matches(at + 4, "IEND")) break
                    if (b.matches(at + 4, "eXIf")) take(at + 8, end)
                    at = end + 4
                }
            }
            b.matches(8, "WEBP") -> {
                var at = 12L
                while (at + 8 <= b.size && found == null) {
                    val size = b.number(at + 4, 4, true)
                    if (b.matches(at, "EXIF")) take(at + 8, at + 8 + size)
                    at += 8 + size + (size and 1)
                }
            }
        }
        found
    }.getOrNull() ?: 1

    /** Whether a PNG comes in seven passes, so that it has to be unpacked as a whole. */
    fun interlaced(source: PhotoSource): Boolean = runCatching { PhotoBytes(source).u8(28) != 0 }.getOrDefault(true)

    /** Calls [each] for the segments up to the picture data, until it says that it has enough. */
    private inline fun segments(b: PhotoBytes, each: (marker: Int, from: Long, to: Long) -> Boolean) {
        var at = 2L
        while (true) {
            // Android skips what lies between two segments, too.
            while (b.u8(at) != 0xff) at++
            while (b.u8(at) == 0xff) at++
            val marker = b.u8(at++)
            if (marker == 0x00) continue
            if (marker == 0xda || marker == 0xd9) return
            if (marker == 0x01 || marker in 0xd0..0xd7) continue
            val length = b.number(at, 2)
            if (length < 2 || !each(marker, at + 2, at + length)) return
            at += length
        }
    }

    /** The orientation stands at the beginning. */
    private const val MOST_BLOCK = 1L shl 20
    private const val EXIF = "Exif\u0000\u0000"
}
