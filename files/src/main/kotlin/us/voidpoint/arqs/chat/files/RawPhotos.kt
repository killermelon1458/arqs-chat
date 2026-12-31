package us.voidpoint.arqs.chat.files

/** The picture that the camera stored in a raw photo, and how it is to be turned. */
class RawPreview(val at: Long, val size: Long, val orientation: Int)

/**
 * Raw photos in the DNG format, which is a TIFF file. What the camera recorded is never touched: only the
 * location is overwritten, in its own block and wherever else it is known to appear, and nothing moves.
 */
object RawPhotos {
    /** Whether this is a DNG. */
    fun isRaw(source: PhotoSource): Boolean = runCatching {
        val b = PhotoBytes(source)
        Tiff.starts(b, 0) && Tiff(b, 0, b.size).directories().first()[Tiff.DNG_VERSION] != null
    }.getOrDefault(false)

    /** The largest JPEG in it, or null when it has none. */
    fun preview(source: PhotoSource): RawPreview? = runCatching {
        val b = PhotoBytes(source)
        if (!Tiff.starts(b, 0)) return null
        val tiff = Tiff(b, 0, b.size)
        val all = tiff.directories()
        val orientation = tiff.numbers(all.first()[Tiff.ORIENTATION], 1).firstOrNull()?.toInt()?.takeIf { it in 1..8 } ?: 1
        // The raw data can be packed as a JPEG of a kind that nothing shows.
        // Few are tried and only their beginning is read, as a hostile file can name the same stretch again and again.
        pictures(tiff, all).sortedByDescending { it.second }.take(MOST_PICTURES)
            .firstOrNull { (at, size) -> shown(b, at, at + minOf(size, MOST_HEADER)) }
            ?.let { (at, size) -> RawPreview(at, size, orientation) }
    }.getOrNull()

    /**
     * Whether a photo that could not be cleaned holds a location. Null when that cannot be told, which is so
     * for every format this does not know.
     */
    fun holdsLocation(source: PhotoSource): Boolean? = runCatching {
        val b = PhotoBytes(source)
        if (!Tiff.starts(b, 0)) null else locationIn(b, Tiff(b, 0, b.size), 0)
    }.getOrNull()

    internal fun clean(b: PhotoBytes): CleanedSource? {
        val out = Overwrites(b)
        val tiff = Tiff(b, 0, b.size)
        val all = tiff.directories()
        if (all.first()[Tiff.DNG_VERSION] == null) return null
        // The whole file it was made from, with a location that cannot be reached.
        if (all.any { it[Tiff.ORIGINAL_RAW] != null }) return null
        // Another one checks what is left, so that a mistake here is never taken for a cleaned photo.
        blank(tiff, all, out, 0)
        val cleaned = out.result()
        return cleaned.takeIf { holdsLocation(Cleaned(b, out)) == false }
    }

    /** The photo as [out] leaves it, to be read again. */
    private class Cleaned(private val b: PhotoBytes, private val out: Overwrites) : PhotoSource {
        override val size get() = b.size
        override fun read(at: Long, into: ByteArray, offset: Int, count: Int) {
            b.source.read(at, into, offset, count)
            out.apply(at, into, offset, count)
        }
    }

    /** Places and sizes of the JPEGs in it. */
    private fun pictures(tiff: Tiff, all: List<Tiff.Directory>): List<Pair<Long, Long>> = all.flatMap { directory ->
        val packed = tiff.numbers(directory[Tiff.COMPRESSION], 1).firstOrNull()
        val pairs = ArrayList<Pair<Long, Long>>()
        fun take(places: Int, sizes: Int) {
            // A picture for showing lies in one piece.
            val entry = directory[places]?.takeIf { it.count == 1L } ?: return
            val at = tiff.numbers(entry, 1).firstOrNull() ?: return
            val size = tiff.numbers(directory[sizes], 1).firstOrNull() ?: return
            if (tiff.base + at + size > tiff.end) throw Refused()
            if (size > 4 && tiff.b.matches(tiff.base + at, "\u00ff\u00d8")) pairs += tiff.base + at to size
        }
        take(Tiff.JPEG_AT, Tiff.JPEG_SIZE)
        if (packed == 6L || packed == 7L) {
            take(Tiff.STRIPS, Tiff.STRIP_SIZES)
            take(Tiff.TILES, Tiff.TILE_SIZES)
        }
        pairs
    }.distinct()

    private class Segment(val marker: Int, val from: Long, val to: Long)

    /** The segments before each picture, of all JPEGs that follow each other in this stretch. Of raw data, those before it. */
    private fun segments(b: PhotoBytes, from: Long, to: Long): List<Segment> {
        val found = ArrayList<Segment>()
        val raw = !shown(b, from, to)
        var at = from
        while (at + 4 <= to && b.matches(at, "\u00ff\u00d8")) {
            at += 2
            while (true) {
                if (at + 2 > to || b.u8(at) != 0xff) throw Refused()
                while (b.u8(at) == 0xff) at++
                val marker = b.u8(at++)
                if (marker == 0xd9) break
                if (marker == 0x01 || marker in 0xd0..0xd7) continue
                if (raw && (marker == 0xda || marker in 0xc0..0xcf && marker != 0xc4)) return found
                val length = b.number(at, 2)
                if (length < 2 || at + length > to || found.size > MOST_SEGMENTS) throw Refused()
                found += Segment(marker, at + 2, at + length)
                at += length
                if (marker == 0xda) at = b.marker(at)
            }
            // Some fill the space up to the next one.
            while (at < to && b.u8(at) == 0 && at < from + MOST_FILL) at++
        }
        return found
    }

    /** Whether Android can show it: eight bits, and not the lossless kind that holds raw data. */
    private fun shown(b: PhotoBytes, from: Long, to: Long): Boolean {
        var at = from + 2
        while (at + 4 < to) {
            if (b.u8(at) != 0xff) return false
            while (at < to && b.u8(at) == 0xff) at++
            val marker = b.u8(at++)
            if (marker in 0xc0..0xc2) return b.u8(at + 2) == 8
            if (marker in 0xc3..0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc || marker == 0xda) return false
            at += b.number(at, 2)
        }
        return false
    }

    private fun blank(tiff: Tiff, all: List<Tiff.Directory>, out: Overwrites, depth: Int) {
        if (depth > 3) throw Refused()
        val b = tiff.b
        for (directory in all) {
            if (directory.location) blankLocation(tiff, directory, out)
            directory[Tiff.XMP]?.let { blankText(b, it.data, it.data + it.bytes, out) }
            // Of use to nothing that shows the photo, and a place where names of places are kept.
            for (tag in listOf(Tiff.IPTC, Tiff.PHOTOSHOP)) directory[tag]?.let { out.zero(it.data, it.data + it.bytes) }
        }
        for ((at, size) in pictures(tiff, all)) for (segment in segments(b, at, at + size)) {
            if (segment.marker == 0xe1 && b.matches(segment.from, EXIF)) {
                val inner = Tiff(b, segment.from + 6, segment.to)
                blank(inner, inner.directories(), out, depth + 1)
            } else if (segment.marker == 0xe1) {
                val text = b.copy(segment.from, segment.to).indexOf(0.toByte()) + 1
                blankText(b, segment.from + text, segment.to, out)
            } else if (segment.marker == 0xed || segment.marker == 0xfe) {
                out.zero(segment.from, segment.to)
            }
        }
    }

    /** Leaves a block that says nothing but the version of its format. */
    private fun blankLocation(tiff: Tiff, directory: Tiff.Directory, out: Overwrites) {
        for (entry in directory.entries) if (entry.apart) out.zero(entry.data, entry.data + entry.bytes)
        if (directory.entries.isEmpty()) return
        val end = minOf(directory.at + 2 + 12 * directory.entries.size + 4, tiff.end)
        val block = ByteArray((end - directory.at).toInt())
        val ordered = { value: Int -> listOf(value and 0xff, value shr 8).let { if (tiff.little) it else it.reversed() } }
        val start = ordered(1) + ordered(0) + ordered(1) + (if (tiff.little) listOf(4, 0, 0, 0) else listOf(0, 0, 0, 4)) + listOf(2, 3, 0, 0)
        start.forEachIndexed { index, value -> block[index] = value.toByte() }
        out.write(directory.at, block)
    }

    /** Overwrites with spaces what a text in XMP says about the place, or all of it when it is not plain. */
    private fun blankText(b: PhotoBytes, from: Long, to: Long, out: Overwrites) {
        val bytes = b.copy(from, to)
        val text = String(bytes, Charsets.ISO_8859_1)
        if (!PLACE.containsMatchIn(text) && 0.toChar() !in text) return
        val blanked = StringBuilder(text)
        fun clear(range: IntRange) = range.forEach { blanked.setCharAt(it, ' ') }
        for (match in ATTRIBUTE.findAll(text)) clear((match.groups[2] ?: match.groups[3])!!.range)
        for (match in ELEMENT.findAll(text)) clear(match.range)
        if (saysPlace(blanked.toString())) clear(blanked.indices)
        out.write(from, blanked.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun saysPlace(text: String): Boolean = 0.toChar() in text.trimEnd(0.toChar(), ' ') ||
        PLACE.findAll(text).any { match ->
            // Only a name with nothing after it is left behind.
            !Regex("""\A[\w.-]*\s*=\s*(?:"\s*"|'\s*')""").containsMatchIn(text.substring(match.range.last + 1).take(MOST_VALUE))
        }

    private fun locationIn(b: PhotoBytes, tiff: Tiff, depth: Int): Boolean? {
        if (depth > 3) return null
        val all = tiff.directories()
        if (all.any { it[Tiff.ORIGINAL_RAW] != null }) return null
        for (directory in all) {
            if (Tiff.MAP.any { directory[it] != null }) return true
            if (directory.location && directory.entries.any { it.tag != 0 }) return true
            directory[Tiff.XMP]?.let { if (saysPlace(b.text(it.data, it.bytes.toInt()))) return true }
            for (tag in listOf(Tiff.IPTC, Tiff.PHOTOSHOP)) directory[tag]?.let { entry ->
                if (b.copy(entry.data, entry.data + entry.bytes).any { it != 0.toByte() }) return null
            }
        }
        for ((at, size) in pictures(tiff, all)) for (segment in segments(b, at, at + size)) {
            if (segment.marker == 0xed && b.copy(segment.from, segment.to).any { it != 0.toByte() }) return null
            if (segment.marker != 0xe1) continue
            if (b.matches(segment.from, EXIF)) {
                val inner = locationIn(b, Tiff(b, segment.from + 6, segment.to), depth + 1)
                if (inner != false) return inner
            } else if (saysPlace(b.text(segment.from, (segment.to - segment.from).toInt()).substringAfter(0.toChar()))) return true
        }
        return false
    }

    private const val EXIF = "Exif\u0000\u0000"
    private const val MOST_SEGMENTS = 10_000
    private const val MOST_PICTURES = 16
    private const val MOST_HEADER = 1L shl 20
    private const val MOST_FILL = 1L shl 30
    private const val MOST_VALUE = 4096

    /** Names under which XMP keeps where a photo was taken, or where what it shows is. */
    private const val NAMES =
        """(?:gps\w*|\w*latitude|\w*longitude|city|state|provincestate|province|country\w*|location\w*|sublocation|worldregion|geo\w*)"""
    private val PLACE = Regex("""(?i)(?<=:)$NAMES(?=[\s=>/])""")
    private val ATTRIBUTE = Regex("""(?i)[\w.-]+:($NAMES)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
    private val ELEMENT = Regex("""(?is)<([\w.-]+:$NAMES)(?:\s[^>]*)?(?:/>|>.*?</\1\s*>)""")
}
