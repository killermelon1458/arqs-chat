package us.voidpoint.arqs.chat.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import android.os.Build
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import kotlin.math.roundToInt
import us.voidpoint.arqs.chat.contract.AvatarInput
import us.voidpoint.arqs.chat.contract.PicturePart
import us.voidpoint.arqs.chat.ui.logic.side
import us.voidpoint.arqs.chat.ui.logic.within

/** Said to the user as it is. */
class PictureProblem(message: String) : Exception(message)

/**
 * The pictures being chosen or adjusted. Each is a copy of the whole picture, upright, with nothing else of
 * its file, at most [LONGEST] pixels on the longer side. They lie in the cache, which is never backed up.
 * Calls block.
 */
class PictureFiles(context: Context) {
    private val folder = File(context.cacheDir, "pictures")

    fun file(name: String) = File(folder, name)

    /** Copies what [open] gives first, so that a picture of any size is read in parts and never held as a whole. */
    fun add(open: () -> InputStream?): String {
        folder.mkdirs()
        val name = UUID.randomUUID().toString()
        val source = File(folder, "$name.in")
        try {
            val stream = runCatching(open).getOrNull() ?: throw PictureProblem(UNREADABLE)
            stream.use { copy(it, source) }
            val picture = try {
                read(source)
            } catch (problem: PictureProblem) {
                throw problem
            } catch (_: OutOfMemoryError) {
                throw PictureProblem(TOO_LARGE)
            } catch (_: Exception) {
                throw PictureProblem(UNREADABLE)
            }
            file(name).writeBytes(jpeg(picture))
            picture.recycle()
            return name
        } catch (problem: Throwable) {
            file(name).delete()
            throw problem
        } finally {
            source.delete()
        }
    }

    /** One that went through [add] before, so it is not compressed once more. */
    fun restore(bytes: ByteArray): String {
        folder.mkdirs()
        return UUID.randomUUID().toString().also { file(it).writeBytes(bytes) }
    }

    fun open(name: String): Bitmap? = try {
        BitmapFactory.decodeFile(file(name).path)
    } catch (_: OutOfMemoryError) {
        null
    }

    /** The finished picture, with what it was cut from. */
    fun finish(name: String, part: PicturePart): AvatarInput? {
        val whole = open(name) ?: return null
        val square = cut(whole, part)
        val out = ByteArrayOutputStream()
        square.compress(Bitmap.CompressFormat.JPEG, 95, out)
        return AvatarInput(out.toByteArray(), file(name).readBytes(), part.within(whole.width, whole.height))
    }

    fun keepOnly(names: Collection<String>) {
        folder.listFiles()?.filter { it.name !in names }?.forEach { it.delete() }
    }

    private fun copy(from: InputStream, to: File) = to.outputStream().use { out ->
        val buffer = ByteArray(65_536)
        var size = 0L
        while (true) {
            val read = try {
                from.read(buffer)
            } catch (_: Exception) {
                throw PictureProblem(UNREADABLE)
            }
            if (read < 0) break
            size += read
            if (size > MOST_BYTES) throw PictureProblem(TOO_LARGE)
            out.write(buffer, 0, read)
        }
    }

    private fun read(source: File): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.path, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) throw PictureProblem("That picture format is not supported.")
        val camera = when (bounds.outMimeType) {
            "image/jpeg" -> !isProgressive(source)
            "image/heif", "image/heic" -> true
            else -> false
        }
        if (width.toLong() * height > if (camera) CAMERA_PIXELS else OTHER_PIXELS) throw PictureProblem(TOO_LARGE)
        if (bounds.outMimeType in setOf("image/heif", "image/heic") && !PhotoFile.enoughFor(width.toLong() * height)) throw PictureProblem(NO_MEMORY)
        var sample = 1
        while (maxOf(width, height) / (sample * 2) >= ENOUGH) sample *= 2
        val read = if (Build.VERSION.SDK_INT >= 28) {
            // Applies the camera's rotation, which BitmapFactory ignores.
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, _, _ ->
                decoder.setTargetSampleSize(sample)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            val bitmap = BitmapFactory.decodeFile(source.path, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: throw PictureProblem(UNREADABLE)
            upright(bitmap, runCatching { ExifInterface(source.path) }.getOrNull())
        }
        // Drawn anew: at the right size, on white where it is transparent, and without what else a bitmap can carry.
        val scale = minOf(1f, LONGEST / maxOf(read.width, read.height).toFloat())
        return redraw(read, (read.width * scale).roundToInt().coerceAtLeast(1), (read.height * scale).roundToInt().coerceAtLeast(1))
            .also { read.recycle() }
    }

    private fun jpeg(picture: Bitmap): ByteArray {
        for (quality in listOf(92, 80, 60)) {
            val out = ByteArrayOutputStream()
            picture.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (out.size() <= AvatarInput.MAX_BYTES) return out.toByteArray()
        }
        throw PictureProblem(TOO_LARGE)
    }

    companion object {
        const val LONGEST = 2048
        /** Read at no less than this, and so at less than twice as much, which bounds the memory it takes. */
        private const val ENOUGH = 1600
        private const val MOST_BYTES = 128L * 1024 * 1024
        /** What a phone's camera makes is read in strips. Other kinds may have to be unpacked whole. */
        private const val CAMERA_PIXELS = 210_000_000L
        private const val OTHER_PIXELS = 50_000_000L
        private const val NO_MEMORY = "This phone has too little free memory for that picture right now. Close other apps, or choose a smaller one."
        private const val UNREADABLE = "That picture could not be read."
        private const val TOO_LARGE = "That picture is too large for this phone to open."
        private const val FINISHED = 512

        /** The chosen square, at most 512 pixels a side. */
        fun cut(whole: Bitmap, part: PicturePart, most: Int = FINISHED): Bitmap {
            val placed = part.within(whole.width, whole.height)
            val side = placed.side(whole.width, whole.height).roundToInt().coerceIn(1, minOf(whole.width, whole.height))
            val left = (placed.x * whole.width - side / 2f).roundToInt().coerceIn(0, whole.width - side)
            val top = (placed.y * whole.height - side / 2f).roundToInt().coerceIn(0, whole.height - side)
            var now = Bitmap.createBitmap(whole, left, top, side, side)
            // In halves, as one large step would skip pixels.
            while (now.width >= most * 2) now = redraw(now, now.width / 2, now.width / 2)
            val target = now.width.coerceAtMost(most)
            return redraw(now, target, target)
        }

        private fun redraw(from: Bitmap, width: Int, height: Int): Bitmap =
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                Canvas(it).apply {
                    drawColor(Color.WHITE)
                    drawBitmap(from, null, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
                }
            }

        /** Whether a JPEG has to be held as a whole to be read, which a camera's never has. True when in doubt. */
        internal fun isProgressive(file: File): Boolean = runCatching {
            DataInputStream(BufferedInputStream(file.inputStream())).use { data ->
                require(data.readUnsignedShort() == 0xFFD8)
                while (true) {
                    require(data.readUnsignedByte() == 0xFF)
                    var marker = data.readUnsignedByte()
                    while (marker == 0xFF) marker = data.readUnsignedByte()
                    if (marker == 0xC0 || marker == 0xC1) return@use false
                    if (marker in 0xC2..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) return@use true
                    var left = data.readUnsignedShort() - 2
                    require(left >= 0)
                    while (left > 0) left -= data.skipBytes(left).also { require(it > 0) }
                }
                @Suppress("UNREACHABLE_CODE") true
            }
        }.getOrDefault(true)
    }
}
