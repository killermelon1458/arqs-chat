package us.voidpoint.arqs.chat.files

import java.io.ByteArrayOutputStream

/** The parts of a JPEG's header that are needed to follow its data. Only what every phone's decoder reads as well. */
internal class JpegLayout(
    val width: Int, val height: Int,
    val components: List<Component>,
    /** Quantization tables in natural order, by number. */
    val quantization: Array<IntArray?>,
    /** Tables as they stand in the file, by class and number. */
    val dc: Array<Huffman?>, val ac: Array<Huffman?>,
    val restart: Int,
    /** Segments that say how the colours are meant. */
    val colours: List<ByteArray>,
    /** Whether the three components are red, green and blue as they are. */
    val rgb: Boolean,
    val dataAt: Long,
) {
    class Component(val id: Int, val across: Int, val down: Int, val table: Int) {
        var dc = 0
        var ac = 0
    }

    val acrossMost = components.maxOf { it.across }
    val downMost = components.maxOf { it.down }
    val unitWidth = 8 * acrossMost
    val unitHeight = 8 * downMost
    val unitsAcross = (width + unitWidth - 1) / unitWidth
    val unitsDown = (height + unitHeight - 1) / unitHeight

    companion object {
        /** Null for one that has to be read as a whole, or is packed in a way this does not follow. */
        fun read(b: PhotoBytes): JpegLayout? {
            if (!b.matches(0, "\u00ff\u00d8")) return null
            val quantization = arrayOfNulls<IntArray>(4)
            val dc = arrayOfNulls<Huffman>(4)
            val ac = arrayOfNulls<Huffman>(4)
            val colours = ArrayList<ByteArray>()
            var transform = -1
            var restart = 0
            var width = 0
            var height = 0
            var components = emptyList<Component>()
            var at = 2L
            // A file may hold any number of these, and what is kept of them is in memory.
            var tables = 0
            var coloured = 0L
            while (true) {
                if (b.u8(at) != 0xff) return null
                while (b.u8(at) == 0xff) at++
                val marker = b.u8(at++)
                val length = b.number(at, 2)
                if (length < 2 || at + length > b.size) return null
                val end = at + length
                if (end > MOST_HEADER) return null
                var from = at + 2
                when (marker) {
                    0xdb -> while (from < end) {
                        if (++tables > MOST_TABLES) return null
                        val kind = b.u8(from++)
                        val wide = kind shr 4 != 0
                        val table = IntArray(64)
                        for (i in 0 until 64) {
                            table[NATURAL[i]] = if (wide) b.number(from, 2).toInt() else b.u8(from)
                            from += if (wide) 2 else 1
                        }
                        quantization[kind and 15] = table
                    }
                    0xc4 -> while (from < end) {
                        if (++tables > MOST_TABLES) return null
                        val kind = b.u8(from++)
                        val counts = IntArray(16) { b.u8(from + it) }
                        from += 16
                        val values = b.copy(from, from + counts.sum())
                        from += values.size
                        (if (kind shr 4 == 0) dc else ac)[kind and 15] = Huffman(counts, values)
                    }
                    0xc0, 0xc1 -> {
                        if (b.u8(from) != 8) return null
                        height = b.number(from + 1, 2).toInt()
                        width = b.number(from + 3, 2).toInt()
                        components = (0 until b.u8(from + 5)).map {
                            val place = from + 6 + 3 * it
                            Component(b.u8(place), b.u8(place + 1) shr 4, b.u8(place + 1) and 15, b.u8(place + 2))
                        }
                    }
                    0xc2, 0xc3, in 0xc5..0xc7, in 0xc9..0xcf -> return null
                    0xdd -> restart = b.number(from, 2).toInt()
                    0xe2 -> if (b.matches(from, "ICC_PROFILE\u0000")) {
                        coloured += length
                        if (coloured > MOST_COLOURS) return null
                        colours += b.copy(at - 2, end)
                    }
                    0xee -> if (b.matches(from, "Adobe")) {
                        coloured += length
                        if (coloured > MOST_COLOURS) return null
                        colours += b.copy(at - 2, end)
                        transform = b.u8(from + 11)
                    }
                    0xda -> {
                        // All colours together, which is how photos are written.
                        if (width == 0 || height == 0 || b.u8(from) != components.size || components.size != 1 && components.size != 3) return null
                        components.forEachIndexed { i, component ->
                            if (b.u8(from + 1 + 2 * i) != component.id) return null
                            component.dc = b.u8(from + 2 + 2 * i) shr 4
                            component.ac = b.u8(from + 2 + 2 * i) and 15
                            if (dc[component.dc] == null || ac[component.ac] == null || quantization[component.table] == null) return null
                            if (component.across !in 1..2 || component.down !in 1..2) return null
                        }
                        if (components.size == 1) components = listOf(Component(components[0].id, 1, 1, components[0].table).also { it.dc = components[0].dc; it.ac = components[0].ac })
                        val named = components.map { it.id } == listOf('R'.code, 'G'.code, 'B'.code)
                        return JpegLayout(width, height, components, quantization, dc, ac, restart, colours, transform == 0 || named && transform < 0, end)
                    }
                }
                at = end
            }
        }

        private const val MOST_HEADER = 32L shl 20
        private const val MOST_TABLES = 100
        private const val MOST_COLOURS = 4L shl 20

        /** The place in the block of each value as the file orders them. */
        val NATURAL = intArrayOf(
            0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21, 28,
            35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63,
        )
    }
}

/** One code table. */
internal class Huffman(val counts: IntArray, val values: ByteArray) {
    /** For the next [QUICK] bits: the length of the code and its value, or 0 for a longer one. */
    val quick = IntArray(1 shl QUICK)
    private val most = IntArray(18)
    private val offset = IntArray(17)
    /** Codes and lengths by value, for writing. */
    val codes = IntArray(256)
    val lengths = IntArray(256)

    init {
        if (counts.sum() > 256 || values.size < counts.sum()) throw Refused()
        var code = 0
        var index = 0
        for (length in 1..16) {
            offset[length] = index - code
            repeat(counts[length - 1]) {
                val value = values[index++].toInt() and 0xff
                if (code >= 1 shl length) throw Refused()
                codes[value] = code
                lengths[value] = length
                if (length <= QUICK) {
                    val first = code shl QUICK - length
                    for (i in first until first + (1 shl QUICK - length)) quick[i] = length shl 8 or value
                }
                code++
            }
            most[length] = if (counts[length - 1] == 0) -1 else code - 1
            code = code shl 1
        }
    }

    /** The value whose code starts these 16 [bits], with its length above it. */
    fun long(bits: Int): Int {
        for (length in 1..16) {
            val code = bits ushr 16 - length
            if (most[length] >= 0 && code <= most[length]) {
                val index = code + offset[length]
                if (index < 0 || index >= values.size) throw Refused()
                return length shl 8 or (values[index].toInt() and 0xff)
            }
        }
        throw Refused()
    }

    /** The same table with every difference of brightness or colour in it, so that any can be written. */
    fun complete(): Huffman {
        val missing = (0..11).filter { lengths[it] == 0 }
        if (missing.isEmpty()) return this
        // Longer codes at the end leave all the others as they are. The last one of all stays free, as it must.
        val counts = counts.copyOf()
        var free = 1L shl 16
        for (length in 1..16) free -= counts[length - 1].toLong() shl 16 - length
        if (free <= missing.size) throw Refused()
        counts[15] += missing.size
        return Huffman(counts, values.copyOf(this.counts.sum()) + missing.map { it.toByte() }.toByteArray())
    }

    /**
     * For passing over values without reading them: for the next [PASS] bits, how many bits the next value takes and
     * how far it goes in the block, or 0 when its code is longer. The end of a block goes [END] far.
     */
    val pass by lazy {
        IntArray(1 shl PASS) { bits ->
            val found = quick[bits ushr PASS - QUICK].let { if (it != 0) it else runCatching { long(bits shl 16 - PASS) }.getOrDefault(0) }
            if (found == 0 || found ushr 8 > PASS) 0 else step(found)
        }
    }

    /** The same for two values at once, where both are known from these bits. */
    val passTwo by lazy {
        IntArray(1 shl PASS) { bits ->
            val first = pass[bits]
            val used = first ushr 8
            if (first == 0 || used >= PASS || first and 0xff == END) first
            else {
                val second = pass[bits shl used and (1 shl PASS) - 1]
                // Its code must lie within the bits that are known.
                val code = quick[(bits shl used and (1 shl PASS) - 1) ushr PASS - QUICK]
                if (second == 0 || code == 0 || used + (code ushr 8) > PASS) first else first + second
            }
        }
    }

    fun step(found: Int): Int {
        val value = found and 0xff
        val size = value and 15
        val length = found ushr 8
        return when {
            size != 0 -> length + size shl 8 or (value ushr 4) + 1
            value == 0xf0 -> length shl 8 or 16
            else -> length shl 8 or END
        }
    }

    companion object {
        const val QUICK = 10
        const val PASS = 12
        const val END = 128
    }
}

/** Reads the packed data of a JPEG bit by bit, without the bytes that are put in after 0xff. */
internal class JpegBits(private val source: PhotoSource, ahead: Int = 1 shl 16) {
    private val window = ByteArray(ahead)
    private var from = 0L
    private var filled = 0
    private var next = 0
    private var bits = 0L
    private var count = 0
    /** Bits that were put in because the data ended. */
    private var beyond = 0
    private var ended = false

    /** Goes to a byte, and then [skip] bits into it. */
    fun seek(at: Long, skip: Int) {
        if (at < 0 || at >= source.size) throw Refused()
        if (at < from || at >= from + filled) load(at)
        next = (at - from).toInt()
        bits = 0; count = 0; beyond = 0; ended = false
        if (skip > 0) { need(skip); count -= skip }
    }

    private fun load(at: Long) {
        from = at
        filled = minOf(window.size.toLong(), source.size - at).toInt()
        if (filled > 0) source.read(at, window, 0, filled)
        next = 0
    }

    private fun byte(): Int {
        if (next == filled) {
            load(from + filled)
            if (filled == 0) return -1
        }
        return window[next++].toInt() and 0xff
    }

    /** The place of the next unread bit: a byte, and how many bits of it are read. */
    fun place(): Long {
        // Back over what is held, minding the bytes that were left out.
        var held = count - beyond
        if (held < 0) throw Refused()
        var at = from + next
        while (held > 0) {
            at--
            if (at > 0 && raw(at) == 0 && raw(at - 1) == 0xff) at--
            held -= 8
        }
        return at shl 3 or (-held).toLong()
    }

    private val single = ByteArray(1)
    private fun raw(at: Long): Int {
        if (at >= from && at < from + filled) return window[(at - from).toInt()].toInt() and 0xff
        source.read(at, single, 0, 1)
        return single[0].toInt() and 0xff
    }

    fun need(wanted: Int) {
        // Four bytes at once while there is none that stands for something else.
        if (count <= 32 && filled - next >= 4 && !ended) {
            val a = window[next].toInt(); val b = window[next + 1].toInt(); val c = window[next + 2].toInt(); val d = window[next + 3].toInt()
            if (a != -1 && b != -1 && c != -1 && d != -1) {
                val four = a and 0xff shl 24 or (b and 0xff shl 16) or (c and 0xff shl 8) or (d and 0xff)
                bits = bits shl 32 or (four.toLong() and 0xffffffffL)
                count += 32
                next += 4
                return
            }
        }
        while (count < wanted) {
            var value = 0
            if (!ended) {
                value = byte()
                if (value == 0xff) {
                    val after = byte()
                    if (after != 0) {
                        // A marker, which stays to be read.
                        ended = true
                        next -= if (after < 0) 1 else 2
                        if (next < 0) back()
                        value = 0
                    }
                } else if (value < 0) {
                    ended = true
                    value = 0
                }
            }
            if (ended) {
                beyond += 8
                // Reading goes a little past the end; the data must not.
                if (beyond > 96) throw Refused()
            }
            bits = bits shl 8 or value.toLong()
            count += 8
        }
    }

    /** Passes over the rest of a block from place [from] on. */
    fun passRest(table: Huffman, from: Int) {
        val one = table.pass
        val two = table.passTwo
        var k = from
        while (k < 64) {
            if (count < 32) need(32)
            val ahead = (bits ushr count - Huffman.PASS).toInt() and (1 shl Huffman.PASS) - 1
            // Near its end a second value may belong to the next block.
            var found = if (k < 48) two[ahead] else one[ahead]
            if (found == 0) found = table.step(table.long((bits ushr count - 16).toInt() and 0xffff))
            count -= found ushr 8
            k += found and 0xff
        }
        if (k in 65 until Huffman.END) throw Refused()
    }

    private fun back() {
        val at = from + next
        load(at)
    }

    fun peek16(): Int {
        if (count < 16) need(32)
        return (bits ushr count - 16).toInt() and 0xffff
    }

    fun drop(used: Int) { count -= used }

    fun code(table: Huffman): Int {
        val ahead = peek16()
        var found = table.quick[ahead ushr 16 - Huffman.QUICK]
        if (found == 0) found = table.long(ahead)
        count -= found ushr 8
        return found and 0xff
    }

    /** The number that these many bits stand for. */
    fun number(size: Int): Int {
        if (size == 0) return 0
        if (count < size) need(32)
        count -= size
        val value = (bits ushr count).toInt() and (1 shl size) - 1
        return if (value < 1 shl size - 1) value - (1 shl size) + 1 else value
    }

    fun skip(size: Int) {
        if (count < size) need(32)
        count -= size
    }

    /** So many bits as they are; none for zero. */
    fun take(size: Int): Int {
        if (count < size) need(32)
        count -= size
        return (bits ushr count).toInt() and (1 shl size) - 1
    }

    /** Leaves the rest of the byte and passes the restart marker that has to be here. */
    fun restart(number: Int) {
        if (count - beyond >= 8) throw Refused()
        if (!ended) need(count / 8 * 8 + 8)
        if (!ended) throw Refused()
        if (byte() != 0xff) throw Refused()
        var marker = byte()
        while (marker == 0xff) marker = byte()
        if (marker != 0xd0 + number) throw Refused()
        bits = 0; count = 0; beyond = 0; ended = false
    }

    /** Whether the data was used up beyond its end, which a whole file never does. */
    fun overrun() = count < beyond
}

/** Writes the packed data of a JPEG. */
internal class JpegBitsOut(private val out: ByteArrayOutputStream) {
    /** Written on at once, as the stream takes a lock for each call. */
    private val held = ByteArray(4096)
    private var filled = 0

    private var bits = 0L
    private var count = 0

    fun put(value: Int, size: Int) {
        if (size == 0) return
        bits = bits shl size or (value.toLong() and (1L shl size) - 1)
        count += size
        while (count >= 8) {
            count -= 8
            val byte = (bits ushr count).toInt() and 0xff
            held[filled++] = byte.toByte()
            if (byte == 0xff) held[filled++] = 0
            if (filled > held.size - 2) flush()
        }
    }

    fun end() {
        if (count > 0) put((1 shl 8 - count) - 1, 8 - count)
        flush()
    }

    private fun flush() {
        out.write(held, 0, filled)
        filled = 0
    }
}

/**
 * A JPEG too large to be unpacked as a whole. It is walked through once, which notes where every [TILE]th column
 * of every row of units starts. With that, any tile can be cut out of the file as a small JPEG of its own, without
 * a loss: its data is copied as it is, only the first values of each row are written anew.
 */
class LargeJpeg private constructor(private val source: PhotoSource, private val layout: JpegLayout) {
    val width get() = layout.width
    val height get() = layout.height

    /** The rows of units, each of which has one entry in the index. */
    val rows get() = layout.unitsDown
    /** Pixels of one row of units, at a quarter of the size. */
    val quarterRows get() = layout.unitHeight / 4
    val quarterWidth get() = (width + 3) / 4
    val quarterHeight get() = (height + 3) / 4

    private val step = TILE / layout.unitWidth
    private val columns = (layout.unitsAcross + step - 1) / step
    /** Bytes of the index for one row of units. */
    val entryBytes get() = columns * ENTRY
    val tilesAcross get() = columns
    val tilesDown get() = (height + TILE - 1) / TILE

    /** Rows of units in one tile of the file, and in one tile of what [walk] gives. */
    val tileRows get() = TILE / layout.unitHeight
    val quarterTileRows get() = 4 * tileRows

    /** The colour profile, as segments that belong into any JPEG with colours of this one. None for a gray one. */
    val profile: List<ByteArray> get() =
        if (layout.components.size == 1) emptyList() else layout.colours.filter { it[1] == 0xe2.toByte() }

    /**
     * Goes through all of it. [onRow] gets the index entry of each row of units and its pixels at a quarter of the
     * size, [quarterStride] in a row; both are used again for the next one. Throws when the file is damaged.
     */
    fun walk(onRow: (row: Int, entry: ByteArray, quarter: IntArray) -> Unit) = walk(0, rows, layout.dataAt, onRow)

    /**
     * The places in the file where each [every]th row of units starts, when these rows can be read without what is
     * before them. Then parts of the picture can be walked through side by side. Null when they cannot.
     * [part] and [parts] split the work: each looks for the starts in its share, and [join] puts them together.
     */
    fun marks(part: Int, parts: Int, going: () -> Unit = {}): LongArray? {
        val restart = layout.restart
        if (restart == 0 || layout.unitsAcross % restart != 0) return null
        val length = source.size - layout.dataAt
        val from = layout.dataAt + length * part / parts
        val to = layout.dataAt + length * (part + 1) / parts
        val perRow = layout.unitsAcross / restart
        val all = layout.unitsDown.toLong() * perRow
        // Their places are kept in memory. With more of them it is read from start to end.
        if (all > MOST_MARKS || all > length) return null
        var found = LongArray((all / parts * 5 / 4 + 16).toInt())
        var count = 0
        val window = ByteArray(1 shl 17)
        var at = from
        while (at < to) {
            // One byte more, for a mark across the edge.
            val size = minOf(window.size.toLong(), source.size - at).toInt()
            if (size < 2) break
            source.read(at, window, 0, size)
            val last = minOf((size - 1).toLong(), to - at).toInt()
            var i = 0
            while (i < last) {
                if (window[i] == MARK) {
                    val next = window[i + 1].toInt() and 0xff
                    if (next in 0xd0..0xd7) {
                        if (count == found.size) found = found.copyOf(count * 2)
                        found[count++] = at + i + 2
                    }
                }
                i++
            }
            at += last
            going()
            if (count > all) return null
        }
        return found.copyOf(count)
    }

    /** Where each row of units starts, from all parts of [marks]; null when there are not as many as there must be. */
    fun join(marks: List<LongArray?>): LongArray? {
        if (marks.any { it == null }) return null
        val all = LongArray(1 + marks.sumOf { it!!.size })
        all[0] = layout.dataAt
        var at = 1
        for (part in marks) { part!!.copyInto(all, at); at += part.size }
        val perRow = layout.unitsAcross / layout.restart
        if (all.size < rows * perRow) return null
        return LongArray(rows) { all[it * perRow] }
    }

    /** Goes through the rows [first] until [end], the first of which starts at [start] and needs nothing before it. */
    fun walk(first: Int, end: Int, start: Long, onRow: (row: Int, entry: ByteArray, quarter: IntArray) -> Unit) {
        val bits = JpegBits(source)
        bits.seek(start, 0)
        val parts = layout.components
        val predicted = IntArray(3)
        val entry = ByteArray(entryBytes)
        val planes = parts.map { IntArray(layout.unitsAcross * it.across * 2 * it.down * 2) }
        val quarter = IntArray(quarterStride * quarterRows)
        var left = layout.restart
        var number = if (layout.restart == 0) 0 else (first.toLong() * layout.unitsAcross / layout.restart and 7).toInt()
        for (row in first until end) {
            for (unit in 0 until layout.unitsAcross) {
                if (layout.restart > 0 && left == 0) {
                    bits.restart(number)
                    number = number + 1 and 7
                    left = layout.restart
                    predicted.fill(0)
                }
                left--
                if (unit % step == 0) note(entry, unit / step * ENTRY, bits.place(), predicted)
                for (index in parts.indices) {
                    val part = parts[index]
                    val table = layout.quantization[part.table]!!
                    val dc = layout.dc[part.dc]!!
                    val ac = layout.ac[part.ac]!!
                    val plane = planes[index]
                    val stride = layout.unitsAcross * part.across * 2
                    for (down in 0 until part.down) for (across in 0 until part.across) {
                        val size = bits.code(dc)
                        if (size > 11) throw Refused()
                        predicted[index] += bits.number(size)
                        // Of the rest only what tells the quarters of the block apart.
                        var first = 0
                        var second = 0
                        var fourth = 0
                        var k = 1
                        while (k <= 4) {
                            val value = bits.code(ac)
                            val length = value and 15
                            if (length == 0) {
                                k += if (value == 0xf0) 16 else 64
                                continue
                            }
                            k += value ushr 4
                            when (k) {
                                1 -> first = bits.number(length)
                                2 -> second = bits.number(length)
                                4 -> fourth = bits.number(length)
                                else -> bits.skip(length)
                            }
                            k++
                        }
                        if (k < 64) bits.passRest(ac, k)
                        val middle = predicted[index] * table[0] * 512 + ROUND
                        val side = first * table[1] * 464
                        val height = second * table[8] * 464
                        val both = fourth * table[9] * 420
                        val at = down * 2 * stride + (unit * part.across + across) * 2
                        plane[at] = middle + side + height + both shr 12
                        plane[at + 1] = middle - side + height - both shr 12
                        plane[at + stride] = middle + side - height - both shr 12
                        plane[at + stride + 1] = middle - side - height + both shr 12
                    }
                }
            }
            if (bits.overrun()) throw Refused()
            paint(planes, quarter)
            onRow(row, entry, quarter)
        }
    }

    /** Pixels in a row of what [walk] gives, of which [quarterWidth] belong to the picture. */
    val quarterStride get() = layout.unitsAcross * layout.unitWidth / 4

    private fun note(entry: ByteArray, at: Int, place: Long, predicted: IntArray) {
        for (i in 0 until 8) entry[at + i] = (place ushr 56 - 8 * i).toByte()
        for (i in 0 until 3) {
            entry[at + 8 + 2 * i] = (predicted[i] shr 8).toByte()
            entry[at + 9 + 2 * i] = predicted[i].toByte()
        }
    }

    private fun paint(planes: List<IntArray>, into: IntArray) {
        val stride = quarterStride
        val parts = layout.components
        for (y in 0 until quarterRows) for (x in 0 until stride) {
            fun value(index: Int): Int {
                val part = parts[index]
                val ax = x * part.across / layout.acrossMost
                val ay = y * part.down / layout.downMost
                return planes[index][ay * layout.unitsAcross * part.across * 2 + ax]
            }
            val a = value(0)
            into[y * stride + x] = if (planes.size == 1) {
                clamp(a).let { 0xff shl 24 or (it shl 16) or (it shl 8) or it }
            } else {
                val b = value(1)
                val c = value(2)
                if (layout.rgb) 0xff shl 24 or (clamp(a) shl 16) or (clamp(b) shl 8) or clamp(c)
                else {
                    val blue = b - 128
                    val red = c - 128
                    0xff shl 24 or (clamp(a + (91881 * red + 32768 shr 16)) shl 16) or
                        (clamp(a - (22554 * blue + 46802 * red + 32768 shr 16)) shl 8) or clamp(a + (116130 * blue + 32768 shr 16))
                }
            }
        }
    }

    private fun clamp(value: Int) = if (value < 0) 0 else if (value > 255) 255 else value

    private val header by lazy { tables() }

    private fun tables(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0xff.toByte(), 0xd8.toByte()))
        layout.colours.forEach(out::write)
        layout.quantization.forEachIndexed { number, table ->
            if (table != null) out.segment(0xdb, byteArrayOf((16 or number).toByte()) + ByteArray(128) {
                (table[JpegLayout.NATURAL[it / 2]] ushr if (it % 2 == 0) 8 else 0).toByte()
            })
        }
        for ((kind, all) in listOf(0 to layout.dc.map { it?.complete() }, 16 to layout.ac.toList())) all.forEachIndexed { number, table ->
            if (table != null) out.segment(
                0xc4, byteArrayOf((kind or number).toByte()) + ByteArray(16) { table.counts[it].toByte() } + table.values.copyOf(table.counts.sum()),
            )
        }
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.segment(marker: Int, data: ByteArray) {
        write(byteArrayOf(0xff.toByte(), marker.toByte(), (data.size + 2 shr 8).toByte(), (data.size + 2).toByte()))
        write(data)
    }

    /**
     * The tile in this column and row, as a JPEG of up to [TILE] pixels a side. [entries] reads the index of one
     * row of units, as [walk] gave it. May be called by several threads at once.
     */
    fun tile(column: Int, row: Int, entries: (row: Int) -> ByteArray): ByteArray {
        val high = TILE / layout.unitHeight
        val units = minOf(step, layout.unitsAcross - column * step)
        val from = row * high
        val to = minOf(from + high, rows)
        if (column < 0 || row < 0 || units <= 0 || from >= to) throw Refused()
        val out = ByteArrayOutputStream(1 shl 17)
        out.write(header)
        val wide = minOf(TILE, width - column * TILE)
        val tall = minOf(TILE, height - row * TILE)
        val parts = layout.components
        out.segment(0xc1, byteArrayOf(8, (tall shr 8).toByte(), tall.toByte(), (wide shr 8).toByte(), wide.toByte(), parts.size.toByte()) +
            parts.flatMap { listOf(it.id.toByte(), (it.across shl 4 or it.down).toByte(), it.table.toByte()) }.toByteArray())
        out.segment(0xdd, byteArrayOf((units shr 8).toByte(), units.toByte()))
        out.segment(0xda, byteArrayOf(parts.size.toByte()) +
            parts.flatMap { listOf(it.id.toByte(), (it.dc shl 4 or it.ac).toByte()) }.toByteArray() + byteArrayOf(0, 63, 0))
        // Little is needed of each row, and the next one is far away.
        val bits = JpegBits(source, 1 shl 12)
        val dcs = parts.map { layout.dc[it.dc]!! }
        val written = parts.map { layout.dc[it.dc]!!.complete() }
        val predicted = IntArray(3)
        val last = IntArray(3)
        for (line in from until to) {
            val entry = entries(line)
            val at = column * ENTRY
            var place = 0L
            for (i in 0 until 8) place = place shl 8 or (entry[at + i].toLong() and 0xff)
            bits.seek(place ushr 3, (place and 7).toInt())
            val copy = JpegBitsOut(out)
            for (i in 0 until 3) predicted[i] = (entry[at + 8 + 2 * i].toInt() shl 8) or (entry[at + 9 + 2 * i].toInt() and 0xff)
            last.fill(0)
            var fresh = true
            for (unit in 0 until units) {
                if (layout.restart > 0 && (unit > 0) && (line.toLong() * layout.unitsAcross + column * step + unit) % layout.restart == 0L) {
                    // The file starts anew here, the tile does not: the next difference is to what came before in the tile.
                    bits.restart(((line.toLong() * layout.unitsAcross + column * step + unit) / layout.restart - 1 and 7).toInt())
                    predicted.fill(0)
                    fresh = true
                }
                for (index in parts.indices) {
                    val part = parts[index]
                    val ac = layout.ac[part.ac]!!
                    for (block in 0 until part.across * part.down) {
                        val size = bits.code(dcs[index])
                        if (size > 11) throw Refused()
                        val change = bits.number(size)
                        predicted[index] += change
                        if (fresh && block == 0) difference(copy, written[index], predicted[index] - last[index])
                        else {
                            copy.put(dcs[index].codes[size], dcs[index].lengths[size])
                            copy.put(if (change < 0) change + (1 shl size) - 1 else change, size)
                        }
                        last[index] = predicted[index]
                        copyRest(bits, copy, ac)
                    }
                }
                fresh = false
            }
            copy.end()
            if (bits.overrun()) throw Refused()
            if (line < to - 1) out.write(byteArrayOf(0xff.toByte(), (0xd0 + (line - from and 7)).toByte()))
        }
        out.write(byteArrayOf(0xff.toByte(), 0xd9.toByte()))
        return out.toByteArray()
    }

    /** The rest of a block as it is, two values at once where that can be told from the next bits. */
    private fun copyRest(bits: JpegBits, copy: JpegBitsOut, ac: Huffman) {
        val one = ac.pass
        val two = ac.passTwo
        var k = 1
        while (k < 64) {
            val ahead = bits.peek16()
            var found = if (k < 48) two[ahead ushr 16 - Huffman.PASS] else one[ahead ushr 16 - Huffman.PASS]
            if (found == 0) found = ac.step(ac.long(ahead))
            val used = found ushr 8
            copy.put(bits.take(used), used)
            k += found and 0xff
        }
        if (k in 65 until Huffman.END) throw Refused()
    }

    private fun difference(copy: JpegBitsOut, table: Huffman, value: Int) {
        val size = 32 - Integer.numberOfLeadingZeros(Math.abs(value))
        if (size > 11) throw Refused()
        copy.put(table.codes[size], table.lengths[size])
        copy.put(if (value < 0) value + (1 shl size) - 1 else value, size)
    }

    companion object {
        /** Pixels on a side of a tile, in the file and in what is made of it. */
        const val TILE = 512
        private const val ENTRY = 14
        private const val MOST_MARKS = 2_000_000L
        private const val MARK = 0xff.toByte()
        private const val ROUND = (128 shl 12) + 2048

        /** Null when it is no JPEG, or one that has to be unpacked as a whole, or one packed in a rare way. */
        fun open(source: PhotoSource): LargeJpeg? = runCatching {
            JpegLayout.read(PhotoBytes(source))?.let { LargeJpeg(source, it) }
        }.getOrNull()
    }
}
