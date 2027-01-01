package us.voidpoint.arqs.chat.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.Size
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import us.voidpoint.arqs.chat.files.LargeJpeg
import us.voidpoint.arqs.chat.files.PhotoHeader
import us.voidpoint.arqs.chat.files.PhotoSource
import us.voidpoint.arqs.chat.ui.logic.Part
import us.voidpoint.arqs.chat.ui.logic.liesOnItsSide
import us.voidpoint.arqs.chat.ui.logic.stored

/** Reads a file from several threads at once. */
private class SharedSource(file: File) : PhotoSource, AutoCloseable {
    private val channel: FileChannel = RandomAccessFile(file, "r").channel
    override val size: Long = channel.size()

    override fun read(at: Long, into: ByteArray, offset: Int, count: Int) {
        val buffer = ByteBuffer.wrap(into, offset, count)
        var from = at
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer, from)
            if (read < 0) throw IOException("the file ended")
            from += read
        }
    }

    override fun close() = channel.close()
}

/**
 * A picture too large to be shown by itself, made ready once so that any part of it can be shown at once.
 *
 * Kept is one file next to the picture's preview: a copy at a quarter of the size and smaller ones, cut into tiles,
 * and an index of where the parts of the original begin. The full detail is always read from the original, so this
 * takes only a few percent of its size.
 */
class LargePicture private constructor(
    private val original: SharedSource, private val large: LargeJpeg,
    private val prepared: SharedSource, private val levels: List<Level>, private val indexAt: Long, private val orientation: Int,
) : PictureParts {
    /** One size of the copy. [places] holds the start and the length of each tile. */
    private class Level(val sample: Int, val width: Int, val height: Int, val places: LongArray) {
        val across get() = (width + TILE - 1) / TILE
    }

    override val size: Size = if (liesOnItsSide(orientation)) Size(large.height, large.width) else Size(large.width, large.height)
    override val raw = false

    override fun whole(longest: Int): Bitmap? {
        val level = levels.firstOrNull { maxOf(it.width, it.height) <= longest } ?: levels.last()
        val all = Rect(0, 0, large.width, large.height)
        return upright(compose(all, level.sample, level.width, level.height), orientation)
    }

    override fun part(part: Part, width: Int, height: Int, going: () -> Boolean): Bitmap? = part(part, width, height, 1, going)

    override fun quick(part: Part, width: Int, height: Int): Bitmap? = part(part, width, height, 4) { true }

    /** From no larger a size than [least], where 1 is the original's. Null when that is not what is needed anyway. */
    private fun part(part: Part, width: Int, height: Int, least: Int, going: () -> Boolean): Bitmap? {
        val place = part.stored(orientation)
        val turned = liesOnItsSide(orientation)
        val rect = RectF(place.left * large.width, place.top * large.height, place.right * large.width, place.bottom * large.height)
        if (rect.width() < 1f || rect.height() < 1f) return null
        val across = if (turned) height else width
        val down = if (turned) width else height
        val wanted = maxOf(across, down) * PhotoFile.ENOUGH
        var sample = 1
        while (sample < levels.last().sample && maxOf(rect.width(), rect.height()) / (sample * 2) >= wanted) sample *= 2
        if (sample < least) sample = least else if (least > 1) return null
        val exact = Rect(
            rect.left.toInt(), rect.top.toInt(),
            kotlin.math.ceil(rect.right).toInt().coerceAtMost(large.width), kotlin.math.ceil(rect.bottom).toInt().coerceAtMost(large.height),
        )
        // Never more than there is, and never more than the screen shows.
        val smaller = minOf(1f / sample, across / exact.width().toFloat(), down / exact.height().toFloat())
        return upright(
            compose(exact, sample, (exact.width() * smaller).toInt().coerceAtLeast(1), (exact.height() * smaller).toInt().coerceAtLeast(1), going),
            orientation,
        ).takeIf { going() }
    }

    /** Puts the tiles together that [place], in pixels of the original, touches. A damaged one stays empty. */
    private fun compose(place: Rect, sample: Int, width: Int, height: Int, going: () -> Boolean = { true }): Bitmap {
        val into = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(into)
        canvas.scale(width / place.width().toFloat(), height / place.height().toFloat())
        canvas.translate(-place.left.toFloat(), -place.top.toFloat())
        val level = levels.find { it.sample == sample }
        // Of the original, one tile gives half and full size.
        val side = if (level == null) LargeJpeg.TILE else TILE * sample
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val work = ArrayList<Callable<Unit>>()
        for (row in place.top / side..(place.bottom - 1) / side) {
            val index = if (level == null) lazy { indexOf(row) } else null
            for (column in place.left / side..(place.right - 1) / side) work += Callable {
                if (!going()) return@Callable
                val tile = runCatching {
                    if (level == null) index!!.value.let { rows -> large.tile(column, row) { line -> rows.getValue(line) } }
                    else level.places.let { at ->
                        val number = 2 * (row * level.across + column)
                        ByteArray(at[number + 1].toInt()).also { prepared.read(at[number], it, 0, it.size) }
                    }
                }.getOrNull()?.let { decode(it, if (level == null) sample else 1) } ?: return@Callable
                val at = Rect(
                    column * side, row * side, minOf(large.width, (column + 1) * side), minOf(large.height, (row + 1) * side),
                )
                synchronized(canvas) { canvas.drawBitmap(tile, null, at, paint) }
                tile.recycle()
            }
        }
        together(readers, work)
        return into
    }

    private fun indexOf(row: Int): Map<Int, ByteArray> {
        val first = row * large.tileRows
        val lines = first until minOf(first + large.tileRows, large.rows)
        val all = ByteArray(lines.count() * large.entryBytes)
        prepared.read(indexAt + first.toLong() * large.entryBytes, all, 0, all.size)
        return lines.associateWith { all.copyOfRange((it - first) * large.entryBytes, (it - first + 1) * large.entryBytes) }
    }

    override fun close() {
        original.close()
        prepared.close()
    }

    /** What is known of one that is not made ready yet. */
    class Offer(val width: Int, val height: Int, /** About how much storage it will take. */ val estimate: Long)

    class Stopped : Exception()

    companion object {
        private const val TILE = 512
        private const val MAGIC = 0x41524c31
        private const val QUALITY = 85
        private const val HEADER = 64
        /** The name of the kept file, and of one that is being made. */
        const val NAME = "large"
        const val PART = "large.part"
        private val cores = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        private val readers by lazy { Executors.newFixedThreadPool(cores) { Thread(it, "large picture").apply { isDaemon = true } } }

        private fun decode(bytes: ByteArray, sample: Int): Bitmap? = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample; inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB) },
        )

        private fun together(pool: java.util.concurrent.ExecutorService, work: List<Callable<Unit>>) {
            try {
                pool.invokeAll(work).forEach { it.get() }
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        }

        /** Null when it is shown by itself, or is of a kind that cannot be made ready and stays a file. */
        fun offer(file: File): Offer? {
            if (runCatching { PhotoFile.of(file) }.getOrNull()?.also { it.close() } != null) return null
            return SharedSource(file).use { source ->
                val large = LargeJpeg.open(source) ?: return null
                if (large.width.toLong() * large.height < SMALLEST) return null
                Offer(large.width, large.height, estimate(large, source.size))
            }
        }

        /** Much data for few pixels is no picture that needs this. */
        internal const val SMALLEST = 1_000_000L

        private fun estimate(large: LargeJpeg, bytes: Long): Long {
            val index = large.entryBytes.toLong() * large.rows
            val copied = large.quarterWidth.toLong() * large.quarterHeight * 4 / 3
            // As dense as the original, within what this quality gives.
            val density = (8.0 * bytes / (large.width.toDouble() * large.height) * 1.6).coerceIn(0.6, 3.2)
            return index + (copied * density / 8).toLong()
        }

        /** Null when it is not made ready, or what was kept is of no use. */
        fun open(file: File, kept: File): LargePicture? {
            val made = File(kept, NAME)
            if (!made.isFile) return null
            val original = SharedSource(file)
            var prepared: SharedSource? = null
            return try {
                val source = SharedSource(made).also { prepared = it }
                val head = ByteArray(HEADER).also { source.read(0, it, 0, HEADER) }.let(ByteBuffer::wrap)
                val large = LargeJpeg.open(original)
                val right = head.int == MAGIC && large != null && head.int == large.width && head.int == large.height && head.long == original.size
                val orientation = head.int
                val count = head.int
                val tableAt = head.long
                if (!right || count !in 1..16 || tableAt !in HEADER.toLong()..source.size) throw IOException("not usable")
                val table = ByteArray((source.size - tableAt).toInt()).also { source.read(tableAt, it, 0, it.size) }.let(ByteBuffer::wrap)
                val levels = List(count) {
                    val sample = table.int
                    val width = table.int
                    val height = table.int
                    val places = LongArray(table.int)
                    for (i in places.indices) places[i] = table.long
                    Level(sample, width, height, places)
                }
                made.setLastModified(System.currentTimeMillis())
                LargePicture(original, large!!, source, levels, HEADER.toLong(), orientation)
            } catch (_: Exception) {
                original.close()
                prepared?.close()
                made.delete()
                null
            }
        }

        /**
         * Makes [file] ready in the folder [kept]. [going] is asked often and ends it by returning false; then, and
         * after any failure, nothing is left behind.
         */
        fun prepare(file: File, kept: File, going: () -> Boolean, onProgress: (Float) -> Unit) {
            kept.mkdirs()
            val part = File(kept, PART)
            val pool = Executors.newFixedThreadPool(cores) { Thread(it, "large picture").apply { isDaemon = true; priority = 3 } }
            try {
                SharedSource(file).use { source ->
                    RandomAccessFile(part, "rw").use { out ->
                        out.setLength(0)
                        Making(source, LargeJpeg.open(source) ?: throw IOException("not a picture of this kind"), out, pool, going, onProgress).all()
                        out.fd.sync()
                    }
                }
                // Its message may have been deleted meanwhile.
                if (!going() || !file.exists() || !part.renameTo(File(kept, NAME))) throw Stopped()
                onProgress(1f)
            } finally {
                pool.shutdownNow()
                part.delete()
                if (!file.exists()) kept.deleteRecursively()
            }
        }
    }

    private class Making(
        private val source: SharedSource, private val large: LargeJpeg, out: RandomAccessFile,
        private val pool: java.util.concurrent.ExecutorService, private val going: () -> Boolean, private val onProgress: (Float) -> Unit,
    ) {
        private val channel = out.channel
        private val indexBytes = large.entryBytes.toLong() * large.rows
        private val end = AtomicLong(HEADER + indexBytes)
        private val profile = ByteArrayOutputStream().also { all -> large.profile.forEach(all::write) }.toByteArray()
        private val rowsDone = AtomicInteger()
        private val failed = java.util.concurrent.atomic.AtomicBoolean()

        fun all() {
            val quarter = Level(4, large.quarterWidth, large.quarterHeight, places(large.quarterWidth, large.quarterHeight))
            val starts = starts()
            val bands = (large.rows + large.quarterTileRows - 1) / large.quarterTileRows
            if (starts == null) {
                val band = Band(quarter)
                large.walk { row, entry, pixels -> band.take(row, entry, pixels) }
            } else {
                val next = AtomicInteger()
                together(pool, List(cores) {
                    Callable {
                        val band = Band(quarter)
                        try {
                            while (true) {
                                val first = next.getAndIncrement() * large.quarterTileRows
                                if (first >= bands * large.quarterTileRows) break
                                large.walk(first, minOf(first + large.quarterTileRows, large.rows), starts[first], band::take)
                            }
                        } catch (e: Throwable) {
                            // The others need not go on.
                            failed.set(true)
                            throw e
                        }
                    }
                })
            }
            val levels = arrayListOf(quarter)
            while (maxOf(levels.last().width, levels.last().height) > TILE) levels += halved(levels.last())
            finish(levels)
        }

        /** Where each row starts, when parts can be walked through side by side. */
        private fun starts(): LongArray? {
            if (cores == 1 || large.marks(0, 1 shl 30) == null) return null
            val passed = AtomicInteger()
            val shares = cores * 4
            val marks = arrayOfNulls<LongArray>(shares)
            together(pool, List(shares) { share ->
                Callable {
                    marks[share] = large.marks(share, shares, ::check)
                    onProgress(MARKS * passed.incrementAndGet() / shares)
                }
            })
            return large.join(marks.asList())
        }

        fun check() {
            if (failed.get() || !going()) throw Stopped()
        }

        private fun places(width: Int, height: Int) = LongArray(2 * ((width + TILE - 1) / TILE) * ((height + TILE - 1) / TILE))

        private fun write(at: Long, bytes: ByteArray, count: Int = bytes.size) {
            val buffer = ByteBuffer.wrap(bytes, 0, count)
            var place = at
            while (buffer.hasRemaining()) place += channel.write(buffer, place)
        }

        private fun keep(tile: Bitmap, level: Level, column: Int, row: Int) {
            val packed = ByteArrayOutputStream(1 shl 16)
            if (!tile.compress(Bitmap.CompressFormat.JPEG, QUALITY, packed)) throw IOException("cannot pack a tile")
            val bytes = withProfile(packed.toByteArray(), profile)
            val at = end.getAndAdd(bytes.size.toLong())
            write(at, bytes)
            val number = 2 * (row * level.across + column)
            level.places[number] = at
            level.places[number + 1] = bytes.size.toLong()
        }

        /** Collects the rows of one row of tiles. */
        private inner class Band(private val level: Level) {
            private val tiles = Array(level.across) { Bitmap.createBitmap(TILE, TILE, Bitmap.Config.ARGB_8888).apply { setHasAlpha(false) } }

            fun take(row: Int, entry: ByteArray, pixels: IntArray) {
                check()
                write(HEADER + row.toLong() * entry.size, entry)
                val y = row * large.quarterRows
                val high = minOf(large.quarterRows, level.height - y)
                for (column in tiles.indices) {
                    val wide = minOf(TILE, level.width - column * TILE)
                    if (high > 0) tiles[column].setPixels(pixels, column * TILE, large.quarterStride, 0, y % TILE, wide, high)
                }
                if ((row + 1) % large.quarterTileRows == 0 || row == large.rows - 1) {
                    val tall = minOf(TILE, level.height - y / TILE * TILE)
                    for (column in tiles.indices) {
                        check()
                        val wide = minOf(TILE, level.width - column * TILE)
                        val tile = tiles[column]
                        if (wide == TILE && tall == TILE) keep(tile, level, column, y / TILE)
                        else Bitmap.createBitmap(tile, 0, 0, wide, tall).also { keep(it, level, column, y / TILE) }
                    }
                }
                val done = rowsDone.incrementAndGet()
                if (done % 16 == 0) onProgress(MARKS + (LEVELS - MARKS) * done / large.rows)
            }
        }

        private fun halved(from: Level): Level {
            val level = Level(from.sample * 2, (from.width + 1) / 2, (from.height + 1) / 2, places((from.width + 1) / 2, (from.height + 1) / 2))
            val down = level.places.size / 2 / level.across
            together(pool, List(down * level.across) { number ->
                Callable {
                    check()
                    val column = number % level.across
                    val row = number / level.across
                    val wide = minOf(TILE, level.width - column * TILE)
                    val tall = minOf(TILE, level.height - row * TILE)
                    val tile = Bitmap.createBitmap(wide, tall, Bitmap.Config.ARGB_8888).apply { setHasAlpha(false) }
                    val canvas = Canvas(tile)
                    val fromDown = from.places.size / 2 / from.across
                    for (y in 0..1) for (x in 0..1) {
                        val fromColumn = 2 * column + x
                        val fromRow = 2 * row + y
                        if (fromColumn >= from.across || fromRow >= fromDown) continue
                        val at = 2 * (fromRow * from.across + fromColumn)
                        val bytes = ByteArray(from.places[at + 1].toInt())
                        val buffer = ByteBuffer.wrap(bytes)
                        while (buffer.hasRemaining()) if (channel.read(buffer, from.places[at] + buffer.position()) < 0) throw IOException("the file ended")
                        // As it is, without its profile, which is put in again when it is kept.
                        val options = BitmapFactory.Options().apply { inSampleSize = 2 }
                        val plain = withProfile(bytes, ByteArray(0))
                        val quarter = BitmapFactory.decodeByteArray(plain, 0, plain.size, options) ?: throw IOException("cannot read a tile")
                        canvas.drawBitmap(
                            quarter, null,
                            Rect(x * TILE / 2, y * TILE / 2, minOf(wide, (x + 1) * TILE / 2), minOf(tall, (y + 1) * TILE / 2)), null,
                        )
                        quarter.recycle()
                    }
                    keep(tile, level, column, row)
                    tile.recycle()
                }
            })
            onProgress(LEVELS + (1 - LEVELS) * (1 - 1f / (level.sample / 4)))
            return level
        }

        private fun finish(levels: List<Level>) {
            val table = ByteBuffer.allocate(levels.sumOf { 16 + 8 * it.places.size })
            for (level in levels) {
                table.putInt(level.sample).putInt(level.width).putInt(level.height).putInt(level.places.size)
                level.places.forEach(table::putLong)
            }
            val at = end.get()
            write(at, table.array())
            val orientation = runCatching { PhotoHeader.orientation(source) }.getOrDefault(1)
            write(
                0, ByteBuffer.allocate(HEADER).putInt(MAGIC).putInt(large.width).putInt(large.height).putLong(source.size)
                    .putInt(orientation).putInt(levels.size).putLong(at).array(),
            )
        }

        companion object {
            /** How far each step brings it. */
            private const val MARKS = 0.15f
            private const val LEVELS = 0.92f
        }
    }
}

/** A JPEG with this colour [profile] in the place of its own. */
internal fun withProfile(jpeg: ByteArray, profile: ByteArray): ByteArray {
    val out = ByteArrayOutputStream(jpeg.size + profile.size)
    out.write(jpeg, 0, 2)
    var at = 2
    var put = false
    while (at + 4 <= jpeg.size && jpeg[at] == 0xff.toByte()) {
        val marker = jpeg[at + 1].toInt() and 0xff
        val length = (jpeg[at + 2].toInt() and 0xff shl 8 or (jpeg[at + 3].toInt() and 0xff)) + 2
        if (marker != 0xe0 && !put) { out.write(profile); put = true }
        if (marker == 0xda) break
        val own = marker == 0xe2 && String(jpeg, at + 4, minOf(11, length - 4), Charsets.ISO_8859_1) == "ICC_PROFILE"
        if (!own) out.write(jpeg, at, length)
        at += length
    }
    out.write(jpeg, at, jpeg.size - at)
    return out.toByteArray()
}
