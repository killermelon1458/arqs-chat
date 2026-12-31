package us.voidpoint.arqs.chat.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Rect
import android.media.ExifInterface
import android.os.Build
import android.util.Size
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.ceil
import kotlin.math.floor
import us.voidpoint.arqs.chat.files.PhotoHeader
import us.voidpoint.arqs.chat.files.PhotoSource
import us.voidpoint.arqs.chat.files.RawPhotos
import us.voidpoint.arqs.chat.ui.logic.Part
import us.voidpoint.arqs.chat.ui.logic.liesOnItsSide
import us.voidpoint.arqs.chat.ui.logic.looksLikeImage
import us.voidpoint.arqs.chat.ui.logic.stored

/** What the viewer reads a picture from. Calls block; one at a time. */
interface PictureParts : AutoCloseable {
    /** As it is seen. */
    val size: Size
    val raw: Boolean

    /** All of it, at most [longest] pixels on the longer side. */
    fun whole(longest: Int): Bitmap?

    /**
     * One part of it, with about as many pixels as asked for but never more than it has. Where that takes long, it
     * ends early with null as soon as [going] says that nobody waits any more.
     */
    fun part(part: Part, width: Int, height: Int, going: () -> Boolean = { true }): Bitmap?

    /** The same, less sharp but at once. Null where [part] is as fast. */
    fun quick(part: Part, width: Int, height: Int): Bitmap? = null
}

/**
 * A photo that is read from its file in parts and never held as a whole. What showing it costs is known from
 * its header, before anything is decoded. Of a raw photo it is the picture that the camera stored inside.
 * Calls block; one at a time.
 */
class PhotoFile private constructor(
    private val file: File?,
    /** For one that is small, or lies inside another file. */
    private val bytes: ByteArray?,
    private val stored: Size,
    private val orientation: Int,
    override val raw: Boolean,
    private val inStrips: Boolean,
) : PictureParts {
    override val size: Size = if (liesOnItsSide(orientation)) Size(stored.height, stored.width) else stored

    private var parts: BitmapRegionDecoder? = null

    override fun whole(longest: Int): Bitmap? {
        if (!enough()) return null
        var sample = 1
        while (maxOf(stored.width, stored.height) / sample > longest) sample *= 2
        val bitmap = (if (inStrips) strips(sample) else null) ?: decode(sample) ?: return null
        return upright(bitmap, orientation)
    }

    override fun part(part: Part, width: Int, height: Int, going: () -> Boolean): Bitmap? {
        if (!enough()) return null
        val decoder = parts ?: open()?.also { parts = it } ?: return null
        val place = part.stored(orientation)
        val rect = Rect(
            floor(place.left * stored.width).toInt().coerceIn(0, stored.width - 1),
            floor(place.top * stored.height).toInt().coerceIn(0, stored.height - 1),
            ceil(place.right * stored.width).toInt().coerceIn(1, stored.width),
            ceil(place.bottom * stored.height).toInt().coerceIn(1, stored.height),
        )
        if (rect.width() <= 0 || rect.height() <= 0) return null
        val wanted = maxOf(width, height) * ENOUGH
        var sample = 1
        while (maxOf(rect.width(), rect.height()) / (sample * 2) >= wanted) sample *= 2
        return decoder.decodeRegion(rect, options(sample))?.let { upright(it, orientation) }
    }

    override fun close() {
        parts?.recycle()
        parts = null
    }

    /**
     * A large HEIC takes four bytes for each pixel while any of it is decoded, outside of the app's own memory. With
     * little left, Android would end apps to get it.
     */
    private fun enough() = !inStrips || enoughFor(stored.width.toLong() * stored.height)

    private fun options(sample: Int) = BitmapFactory.Options().apply { inSampleSize = sample }

    private fun decode(sample: Int): Bitmap? =
        if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options(sample))
        else file!!.inputStream().use { BitmapFactory.decodeFileDescriptor(it.fd, null, options(sample)) }

    @Suppress("DEPRECATION") // the one that takes a descriptor is there since Android 8, the others copy the file into memory
    private fun open(): BitmapRegionDecoder? = runCatching {
        if (bytes != null) BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
        else file!!.inputStream().use { BitmapRegionDecoder.newInstance(it.fd, false) }
    }.getOrNull()

    /** Decoded whole, a large HEIC takes four bytes of the device's memory for each pixel, whatever is asked for. */
    private fun strips(sample: Int): Bitmap? {
        val decoder = open() ?: return null
        try {
            val step = STRIP / sample * sample
            val whole = Bitmap.createBitmap(
                (stored.width / sample).coerceAtLeast(1), (stored.height / sample).coerceAtLeast(1), Bitmap.Config.ARGB_8888,
            )
            // Nothing shows through, so its preview is kept as a small JPEG.
            whole.setHasAlpha(false)
            val canvas = Canvas(whole)
            for (top in 0 until stored.height step step) {
                val strip = decoder.decodeRegion(Rect(0, top, stored.width, minOf(stored.height, top + step)), options(sample))
                    ?: return null
                canvas.drawBitmap(strip, 0f, (top / sample).toFloat(), null)
                strip.recycle()
            }
            return whole
        } finally {
            decoder.recycle()
        }
    }

    companion object {
        /** Read at no less than this part of what the screen can show. */
        internal const val ENOUGH = 0.8f
        private const val STRIP = 2048
        private const val SPARE_MEMORY = 400L * 1024 * 1024

        /** What the phone could give at once. Replaced in tests. */
        internal var freeMemory: () -> Long = {
            runCatching {
                File("/proc/meminfo").useLines { lines ->
                    lines.first { it.startsWith("MemAvailable:") }.filter(Char::isDigit).toLong() * 1024
                }
            }.getOrDefault(Long.MAX_VALUE)
        }

        /** Whether a HEIC of so many pixels can be decoded now. */
        internal fun enoughFor(pixels: Long) = pixels <= STRIPS_FROM || freeMemory() >= pixels * 4 + SPARE_MEMORY

        /** The most that is shown by itself. On the slowest phone tried, a preview of that takes three seconds, once. */
        const val MOST_PIXELS = 210_000_000L
        const val MOST_BYTES = 100L * 1024 * 1024
        /** PNG, WebP and GIF, which take longer or more memory for each pixel. */
        private const val OTHER_PIXELS = 100_000_000L
        /** Kinds that have to be unpacked as a whole. */
        private const val UNPACKED_BYTES = 320L * 1024 * 1024
        private const val STRIPS_FROM = 24_000_000L
        /** The picture inside a raw photo is read into memory. */
        private const val MOST_PREVIEW = 32L * 1024 * 1024

        /** Null when it is not a photo that can be shown, or one that would cost too much. */
        fun of(file: File): PhotoFile? = source(file) { of(file, null, it) }

        fun of(bytes: ByteArray): PhotoFile? = of(null, bytes, PhotoSource.of(bytes))

        fun <T> source(file: File, use: (PhotoSource) -> T): T = RandomAccessFile(file, "r").use { data ->
            use(object : PhotoSource {
                override val size = data.length()
                override fun read(at: Long, into: ByteArray, offset: Int, count: Int) {
                    data.seek(at)
                    data.readFully(into, offset, count)
                }
            })
        }

        private fun of(file: File?, bytes: ByteArray?, source: PhotoSource): PhotoFile? {
            val head = ByteArray(minOf(16, source.size).toInt()).also { source.read(0, it, 0, it.size) }
            if (looksLikeTiff(head)) {
                if (!RawPhotos.isRaw(source)) return null
                val preview = RawPhotos.preview(source)?.takeIf { it.size <= MOST_PREVIEW } ?: return null
                val inside = ByteArray(preview.size.toInt()).also { source.read(preview.at, it, 0, it.size) }
                return of(null, inside, PhotoSource.of(inside), preview.orientation)
            }
            if (!looksLikeImage(head)) return null
            return of(file, bytes, source, null)
        }

        private fun of(file: File?, bytes: ByteArray?, source: PhotoSource, turned: Int?): PhotoFile? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            else BitmapFactory.decodeFile(file!!.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val pixels = bounds.outWidth.toLong() * bounds.outHeight
            val heif = bounds.outMimeType in setOf("image/heif", "image/heic", "image/avif")
            val allowed = source.size <= MOST_BYTES && when (bounds.outMimeType) {
                "image/jpeg" -> PhotoHeader.jpeg(source).let { header ->
                    pixels <= MOST_PIXELS && header != null && (!header.progressive || header.unpacked <= UNPACKED_BYTES)
                }
                "image/heif", "image/heic" -> pixels <= MOST_PIXELS
                "image/png" -> pixels <= if (PhotoHeader.interlaced(source)) UNPACKED_BYTES / 4 else OTHER_PIXELS
                else -> pixels <= OTHER_PIXELS
            }
            if (!allowed) return null
            val orientation = turned ?: if (heif && file != null) heifOrientation(file) else PhotoHeader.orientation(source)
            return PhotoFile(
                file, bytes, Size(bounds.outWidth, bounds.outHeight), orientation, turned != null,
                inStrips = heif && pixels > STRIPS_FROM && Build.VERSION.SDK_INT >= 28,
            )
        }

        /** The container says how it is turned, which Android tells as if a camera had noted it. */
        private fun heifOrientation(file: File) =
            runCatching { ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }.getOrDefault(1)

        private fun looksLikeTiff(head: ByteArray) = head.size >= 8 &&
            (head[0] == 'I'.code.toByte() && head[1] == 'I'.code.toByte() || head[0] == 'M'.code.toByte() && head[1] == 'M'.code.toByte())
    }
}
