package us.voidpoint.arqs.chat.ui

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

/** A still picture and the length of a video; either is null when the file does not give it. */
class VideoPreview(val frame: ImageBitmap?, val durationMs: Long?)

// Of their own, so that a file the system's reader hangs on holds up neither the chat nor other pictures.
private val reading = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))
private const val MOST_SIDE = 8192
private const val PREVIEW_SIDE = 640

/** Reads through the system's own media reader, which treats the file as data only. */
suspend fun readVideoPreview(file: File): VideoPreview = withTimeoutOrNull(10_000) {
    reading.async { preview(file) }.await()
} ?: VideoPreview(null, null)

private fun preview(file: File): VideoPreview {
    var duration: Long? = null
    var frame: ImageBitmap? = null
    val reader = MediaMetadataRetriever()
    try {
        reader.setDataSource(file.path)
        fun number(key: Int) = reader.extractMetadata(key)?.toLongOrNull()
        duration = number(MediaMetadataRetriever.METADATA_KEY_DURATION)?.takeIf { it > 0 }
        val width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) ?: 0
        val height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT) ?: 0
        if (width in 1..MOST_SIDE && height in 1..MOST_SIDE) {
            val scale = minOf(1f, PREVIEW_SIDE.toFloat() / maxOf(width, height))
            fun at(timeUs: Long): Bitmap? = if (Build.VERSION.SDK_INT >= 27) {
                reader.getScaledFrameAtTime(
                    timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxOf(1, (width * scale).toInt()), maxOf(1, (height * scale).toInt()),
                )
            } else {
                reader.getFrameAtTime(timeUs)?.let {
                    val by = minOf(1f, PREVIEW_SIDE.toFloat() / maxOf(it.width, it.height))
                    Bitmap.createScaledBitmap(it, maxOf(1, (it.width * by).toInt()), maxOf(1, (it.height * by).toInt()), true)
                }
            }
            frame = firstLit(duration, ::at)?.asImageBitmap()
        }
    } catch (_: Throwable) {
        // A damaged or unknown file, running out of memory included: there is just no picture.
    } finally {
        runCatching { reader.release() }
    }
    return VideoPreview(frame, duration)
}

/**
 * The opening picture, or when that is nearly black one from further in. Null when every one tried
 * is, which shows the name instead.
 */
fun firstLit(durationMs: Long?, frameAt: (timeUs: Long) -> Bitmap?): Bitmap? {
    val later = durationMs?.let { length -> listOf(10, 25, 50).map { length * 1000 * it / 100 } }.orEmpty()
    return (listOf(-1L) + later).firstNotNullOfOrNull { time -> frameAt(time)?.takeUnless(::nearlyBlack) }
}

private fun nearlyBlack(picture: Bitmap): Boolean {
    var lit = 0
    for (column in 0 until 16) for (row in 0 until 16) {
        val colour = picture.getPixel(column * picture.width / 16, row * picture.height / 16)
        if (maxOf(colour shr 16 and 255, colour shr 8 and 255, colour and 255) > 40) lit++
    }
    // Fewer than one point in fifty stands out from black.
    return lit * 50 < 256
}

/** The preview of a message's video, or null when there is nothing to play yet. */
@Composable
fun rememberVideo(model: AppViewModel, conversation: ConversationId, message: Message): VideoPreview? {
    if (!canPlay(message)) return null
    val key = PhotoKey(conversation, message.id, message.direction)
    val preview by produceState(model.videos.peek(key) ?: VideoPreview(null, null), key) {
        value = model.videos.get(key) ?: VideoPreview(null, null)
    }
    return preview
}
