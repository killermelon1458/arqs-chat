package us.voidpoint.arqs.chat.files

/**
 * The directories of a TIFF file or block, which lies at [base] and ends at [end]. Places in it count from
 * [base]. Everything is checked against the block, and the number of directories is limited.
 */
internal class Tiff(val b: PhotoBytes, val base: Long, val end: Long) {
    val little = b.matches(base, "II")

    class Entry(val at: Long, val tag: Int, val type: Int, val count: Long, val data: Long) {
        val bytes get() = count * (SIZES.getOrNull(type) ?: 1)
        val apart get() = bytes > 4
    }

    class Directory(val at: Long, val entries: List<Entry>, val location: Boolean) {
        operator fun get(tag: Int) = entries.firstOrNull { it.tag == tag }
    }

    fun number(at: Long, length: Int): Long {
        if (at < base || at + length > end) throw Refused()
        return b.number(at, length, little)
    }

    /** At most [most] whole numbers of an entry. */
    fun numbers(entry: Entry?, most: Int = 1 shl 16): List<Long> {
        val length = when (entry?.type) {
            BYTE -> 1
            SHORT -> 2
            LONG, IFD -> 4
            else -> return emptyList()
        }
        if (entry.count > most) throw Refused()
        return (0 until entry.count).map { number(entry.data + it * length, length) }
    }

    /** The one that comes first is the first here. Directories of a location are marked and not followed further. */
    fun directories(): List<Directory> {
        val found = ArrayList<Directory>()
        val seen = HashSet<Long>()
        val todo = ArrayDeque<Pair<Long, Boolean>>()
        var entered = 0L
        todo += number(base + 4, 4) to false
        while (todo.isNotEmpty()) {
            val (offset, location) = todo.removeFirst()
            if (offset == 0L || !seen.add(offset)) continue
            if (found.size >= MOST_DIRECTORIES) throw Refused()
            val at = base + offset
            val count = number(at, 2)
            entered += count
            if (entered > MOST_ENTRIES) throw Refused()
            val entries = (0 until count).map { index ->
                val place = at + 2 + 12 * index
                val type = number(place + 2, 2).toInt()
                val values = number(place + 4, 4)
                val inside = values * (SIZES.getOrNull(type) ?: 1) <= 4
                val data = if (inside) place + 8 else base + number(place + 8, 4)
                Entry(place, number(place, 2).toInt(), type, values, data).also {
                    if (it.data + it.bytes > end) throw Refused()
                }
            }
            val directory = Directory(at, entries, location)
            found += directory
            if (location) continue
            for (entry in entries) when (entry.tag) {
                GPS -> numbers(entry, 1).forEach { todo += it to true }
                SUB_DIRECTORIES, EXIF, INTEROPERABILITY -> numbers(entry, 64).forEach { todo += it to false }
            }
            // Some writers leave this out of the last one.
            val after = at + 2 + 12 * count
            if (after + 4 <= end) todo += number(after, 4) to false
        }
        return found
    }

    companion object {
        const val COMPRESSION = 259
        const val STRIPS = 273
        const val ORIENTATION = 274
        const val STRIP_SIZES = 279
        const val TILES = 324
        const val TILE_SIZES = 325
        const val SUB_DIRECTORIES = 330
        const val JPEG_AT = 513
        const val JPEG_SIZE = 514
        const val XMP = 700
        const val IPTC = 33723
        const val PHOTOSHOP = 34377
        const val EXIF = 34665
        const val GPS = 34853
        /** Where on the earth a picture lies that is a map or was taken from above. */
        val MAP = listOf(33922, 34264, 34735)
        const val INTEROPERABILITY = 40965
        const val DNG_VERSION = 50706
        const val ORIGINAL_RAW = 50828

        private const val BYTE = 1
        private const val SHORT = 3
        private const val LONG = 4
        private const val IFD = 13
        private const val MOST_DIRECTORIES = 200
        /** In all directories together. */
        private const val MOST_ENTRIES = 10_000
        private val SIZES = listOf(1, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8, 4)

        /** The kind with places of four bytes; the later one with eight is not read. */
        fun starts(b: PhotoBytes, at: Long) = b.matches(at, "II*\u0000") || b.matches(at, "MM\u0000*")
    }
}
