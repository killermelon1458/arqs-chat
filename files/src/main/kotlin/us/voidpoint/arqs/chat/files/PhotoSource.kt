package us.voidpoint.arqs.chat.files

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.OutputStream
import java.util.TreeMap

/** A photo that can be read at any place, so that it never has to be in memory as a whole. */
interface PhotoSource {
    val size: Long

    /** Fills [count] bytes of [into] from [offset], or throws. */
    fun read(at: Long, into: ByteArray, offset: Int, count: Int)

    companion object {
        fun of(bytes: ByteArray): PhotoSource = object : PhotoSource {
            override val size get() = bytes.size.toLong()
            override fun read(at: Long, into: ByteArray, offset: Int, count: Int) {
                bytes.copyInto(into, offset, at.toInt(), at.toInt() + count)
            }
        }

        /** A part of another one, such as the picture inside a raw photo. */
        fun part(of: PhotoSource, from: Long, count: Long): PhotoSource = object : PhotoSource {
            override val size = count
            override fun read(at: Long, into: ByteArray, offset: Int, count: Int) {
                if (at < 0 || at + count > size) throw EOFException()
                of.read(from + at, into, offset, count)
            }
        }
    }
}

/** The file is damaged, or built in a way that is not known well enough to clean it. */
internal class Refused : RuntimeException()

/** Reads single values through a window that moves along. */
internal class PhotoBytes(val source: PhotoSource) {
    val size = source.size
    private val window = ByteArray(WINDOW)
    private var from = 0L
    private var to = 0L

    private fun move(at: Long) {
        if (at < 0 || at >= size) throw Refused()
        // Reaches back a little, as headers are read in small steps both ways.
        from = maxOf(0, at - BACK)
        val count = minOf(WINDOW.toLong(), size - from).toInt()
        to = from
        source.read(from, window, 0, count)
        to = from + count
    }

    fun u8(at: Long): Int {
        if (at < from || at >= to) move(at)
        return window[(at - from).toInt()].toInt() and 0xff
    }

    fun number(at: Long, length: Int, little: Boolean = false): Long {
        var value = 0L
        for (i in 0 until length) value = value or (u8(at + i).toLong() shl 8 * (if (little) i else length - 1 - i))
        return value
    }

    fun matches(at: Long, text: String) =
        at >= 0 && size - at >= text.length && text.indices.all { u8(at + it) == text[it].code }

    fun text(at: Long, length: Int) = String(copy(at, at + length), Charsets.ISO_8859_1)

    /** For headers only; nothing large is ever taken. */
    fun copy(start: Long, end: Long): ByteArray {
        if (start < 0 || end < start || end > size || end - start > MOST) throw Refused()
        return ByteArray((end - start).toInt()).also { source.read(start, it, 0, it.size) }
    }

    /** The next 0xff from [at] on that starts a marker and is neither a stuffed byte nor a restart. */
    fun marker(at: Long): Long {
        var now = at
        while (true) {
            if (now < from || now >= to) move(now)
            var i = (now - from).toInt()
            val end = (to - from).toInt()
            while (i < end && window[i] != FF) i++
            now = from + i
            if (i == end) continue
            val next = u8(now + 1)
            if (next != 0 && next !in 0xd0..0xd7) return now
            now += 2
        }
    }

    private companion object {
        const val WINDOW = 1 shl 16
        const val BACK = 64
        const val MOST = 32L * 1024 * 1024
        const val FF = 0xff.toByte()
    }
}

/** What a cleaned photo is made of: stretches of the source, and new bytes between them. Written without holding it. */
class CleanedSource internal constructor(private val source: PhotoSource, private val pieces: List<Piece>) {
    internal class Piece(val from: Long, val to: Long, val made: ByteArray? = null) {
        val size get() = made?.size?.toLong() ?: (to - from)
    }

    val size: Long = pieces.sumOf { it.size }

    fun writeTo(out: OutputStream, onProgress: (Long) -> Unit = {}) {
        val buffer = ByteArray(1 shl 17)
        var done = 0L
        for (piece in pieces) {
            if (piece.made != null) {
                out.write(piece.made)
                done += piece.made.size
                continue
            }
            var at = piece.from
            while (at < piece.to) {
                val count = minOf(buffer.size.toLong(), piece.to - at).toInt()
                source.read(at, buffer, 0, count)
                out.write(buffer, 0, count)
                at += count
                done += count
                onProgress(done)
            }
        }
    }

    fun toByteArray(): ByteArray = ByteArrayOutputStream(size.toInt()).also { writeTo(it) }.toByteArray()
}

/** Puts pieces one after the other. */
internal class PieceList {
    val pieces = ArrayList<CleanedSource.Piece>()

    val length get() = pieces.size

    fun copy(from: Long, to: Long) {
        val last = pieces.lastOrNull()
        if (last != null && last.made == null && last.to == from) pieces[pieces.size - 1] = CleanedSource.Piece(last.from, to)
        else pieces += CleanedSource.Piece(from, to)
        if (pieces.size > MOST) throw Refused()
    }

    fun add(bytes: ByteArray, at: Int = pieces.size) = pieces.add(at, CleanedSource.Piece(0, 0, bytes))

    private companion object {
        const val MOST = 200_000
    }
}

/** Overwrites places of a photo that keeps its length, so that nothing in it moves. The last one to write a place wins. */
internal class Overwrites(private val bytes: PhotoBytes) {
    private class Spot(val to: Long, val made: ByteArray?, val skip: Int)

    private val spots = TreeMap<Long, Spot>()

    fun zero(from: Long, to: Long) = put(from, to, null)

    fun write(from: Long, made: ByteArray) = put(from, from + made.size, made)

    private fun put(from: Long, to: Long, made: ByteArray?) {
        if (from < 0 || to > bytes.size || from > to) throw Refused()
        if (from == to) return
        var at = spots.floorKey(from) ?: spots.ceilingKey(from)
        while (at != null && at < to) {
            val old = spots.getValue(at)
            val next = spots.higherKey(at)
            if (old.to > from) {
                spots.remove(at)
                if (at < from) spots[at] = Spot(from, old.made, old.skip)
                if (old.to > to) spots[to] = Spot(old.to, old.made, old.skip + (to - at).toInt())
            }
            at = next
        }
        spots[from] = Spot(to, made, 0)
    }

    /** Does to a stretch that was read what [result] would do to it. */
    fun apply(at: Long, into: ByteArray, offset: Int, count: Int) {
        var from: Long? = spots.floorKey(at) ?: spots.ceilingKey(at)
        while (from != null && from < at + count) {
            val spot = spots.getValue(from)
            for (place in maxOf(from, at) until minOf(spot.to, at + count)) {
                into[offset + (place - at).toInt()] = spot.made?.get(spot.skip + (place - from).toInt()) ?: 0
            }
            from = spots.higherKey(from)
        }
    }

    fun result(end: Long = bytes.size): CleanedSource {
        val list = PieceList()
        var at = 0L
        for ((from, spot) in spots) {
            if (from >= end) break
            if (from > at) list.copy(at, from)
            val to = minOf(spot.to, end)
            if (spot.made != null) {
                list.add(spot.made.copyOfRange(spot.skip, spot.skip + (to - from).toInt()))
            } else {
                var left = to - from
                while (left > 0) minOf(left, ZEROS.size.toLong()).toInt().let {
                    list.add(if (it == ZEROS.size) ZEROS else ByteArray(it))
                    left -= it
                }
            }
            at = to
        }
        if (at < end) list.copy(at, end)
        return CleanedSource(bytes.source, list.pieces)
    }

    private companion object {
        /** Shared, so that a long stretch of zeros takes no memory of its own. */
        val ZEROS = ByteArray(1 shl 20)
    }
}
