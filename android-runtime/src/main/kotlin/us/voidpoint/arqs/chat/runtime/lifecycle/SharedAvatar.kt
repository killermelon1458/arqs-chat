package us.voidpoint.arqs.chat.runtime.lifecycle

import android.graphics.Bitmap
import android.graphics.Bitmap.CompressFormat.JPEG
import android.graphics.Bitmap.Config.ARGB_8888
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/** What a shared picture may take on the wire; well inside one packet at the default limit. */
const val SHARED_AVATAR_MAX_BYTES = 64 * 1024

/** Accepted from a peer, allowing for a later build that sends a little more. */
const val SHARED_AVATAR_MAX_INBOUND_BYTES = 192 * 1024

private const val MAX_SOURCE_SIDE = 4096
private const val MAX_OUTPUT_SIDE = 512
private const val QUALITY_START = 90
private const val QUALITY_MIN = 50
private const val QUALITY_STEP = 5
private val OUTPUT_SIDES = listOf(MAX_OUTPUT_SIDE, 384, 256)
private val ACCEPTED_TYPES = setOf("image/png", "image/jpeg", "image/webp")

/**
 * The picture as it may be sent to another person: upright, at most 512 px, re-encoded as JPEG so
 * that nothing else of the source file (EXIF, location, comments) goes with it. Null if [source] is
 * not an acceptable picture or cannot be made to fit [maxBytes].
 *
 * [square]: only the middle square, which is all the circle shows. A picture set before a part could be
 * chosen is stored whole, and what lies outside must not be sent.
 */
fun prepareSharedAvatar(source: ByteArray, maxBytes: Int, square: Boolean = false): ByteArray? {
    if (maxBytes <= 0) return null
    var bitmap: Bitmap? = null
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(source, 0, source.size, bounds)
        val mime = bounds.outMimeType ?: return null
        if (mime !in ACCEPTED_TYPES || bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        if (bounds.outWidth > MAX_SOURCE_SIDE || bounds.outHeight > MAX_SOURCE_SIDE) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = inSampleSize(
                if (square) minOf(bounds.outWidth, bounds.outHeight) else maxOf(bounds.outWidth, bounds.outHeight), MAX_OUTPUT_SIDE,
            )
        }
        val decoded = BitmapFactory.decodeByteArray(source, 0, source.size, options) ?: return null
        bitmap = decoded
        val oriented = applyExifOrientation(decoded, source)
        bitmap = oriented
        if (square && oriented.width != oriented.height) {
            val side = minOf(oriented.width, oriented.height)
            bitmap = Bitmap.createBitmap(oriented, (oriented.width - side) / 2, (oriented.height - side) / 2, side, side)
            oriented.recycle()
        }
        encodeJpeg(bitmap, maxBytes)
    } catch (t: Throwable) {
        null
    } finally {
        bitmap?.recycle()
    }
}

private fun applyExifOrientation(bitmap: Bitmap, source: ByteArray): Bitmap {
    return ExifInterface(ByteArrayInputStream(source)).let { exif ->
        val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        val matrix = Matrix()
        val needsTransform = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> { matrix.postRotate(90f); true }
            ExifInterface.ORIENTATION_ROTATE_180 -> { matrix.postRotate(180f); true }
            ExifInterface.ORIENTATION_ROTATE_270 -> { matrix.postRotate(270f); true }
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> {
                matrix.postScale(-1f, 1f, bitmap.width / 2f, bitmap.height / 2f); true
            }
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.postScale(1f, -1f, bitmap.width / 2f, bitmap.height / 2f); true
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f, bitmap.width / 2f, bitmap.height / 2f)
                true
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f, bitmap.width / 2f, bitmap.height / 2f)
                true
            }
            else -> false
        }
        return@let if (needsTransform) {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true).also { transformed ->
                if (transformed !== bitmap) bitmap.recycle()
            }
        } else bitmap
    }
}

private fun encodeJpeg(bitmap: Bitmap, maxBytes: Int): ByteArray? {
    for (maxSide in OUTPUT_SIDES) {
        val scaled = scaleDown(bitmap, maxSide)
        val flattened = flattenWhite(scaled)
        val result = tryQualities(flattened, maxBytes)
        if (scaled !== bitmap) scaled.recycle()
        if (flattened !== scaled && flattened !== bitmap) flattened.recycle()
        if (result != null) return result
    }
    return null
}

private fun tryQualities(bitmap: Bitmap, maxBytes: Int): ByteArray? {
    for (quality in QUALITY_START downTo QUALITY_MIN step QUALITY_STEP) {
        val stream = ByteArrayOutputStream()
        bitmap.compress(JPEG, quality, stream)
        val bytes = stream.toByteArray()
        if (bytes.size <= maxBytes) return bytes
    }
    return null
}

private fun flattenWhite(bitmap: Bitmap): Bitmap {
    return if (bitmap.hasAlpha()) {
        Bitmap.createBitmap(bitmap.width, bitmap.height, ARGB_8888).also { out ->
            Canvas(out).apply { drawColor(Color.WHITE); drawBitmap(bitmap, 0f, 0f, null) }
        }
    } else bitmap
}

private fun scaleDown(bitmap: Bitmap, maxSide: Int): Bitmap {
    val longer = maxOf(bitmap.width, bitmap.height)
    return if (longer <= maxSide) bitmap else {
        val scale = maxSide.toFloat() / longer
        Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt().coerceAtLeast(1), (bitmap.height * scale).roundToInt().coerceAtLeast(1), true)
    }
}

private fun inSampleSize(side: Int, limit: Int): Int {
    var sample = 1
    while (side / (sample * 2) >= limit) sample *= 2
    return sample
}
