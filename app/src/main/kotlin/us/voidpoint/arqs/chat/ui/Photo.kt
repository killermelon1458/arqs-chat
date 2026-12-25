package us.voidpoint.arqs.chat.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

data class PhotoKey(val conversation: ConversationId, val message: MessageId, val direction: Direction)

/** PNG, JPEG or WebP only. Bounds are checked before decoding, and one frame is decoded. */
suspend fun decodeImage(bytes: ByteArray, maxSide: Int): ImageBitmap? = withContext(Dispatchers.Default) {
    if (!looksLikeImage(bytes)) return@withContext null
    runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (!imageBoundsAllowed(bounds.outWidth, bounds.outHeight)) null
        else previewBitmap(bytes, maxSide)?.asImageBitmap()
    }.getOrNull() // includes running out of memory
}

/** The picture of a message, or null when it is not a displayable image. */
@Composable
fun rememberPhoto(model: AppViewModel, conversation: ConversationId, message: Message): ImageBitmap? {
    val attachment = message.attachment
    val key = PhotoKey(conversation, message.id, message.direction)
    val photo by produceState(model.photos.peek(key), key, attachment?.available) {
        value = if (attachment?.available == true) model.photos.get(key) else null
    }
    return photo
}

/** Full screen with pinch and double-tap zoom; name, size and Save are here, not in the chat. */
@Composable
fun PhotoViewer(model: AppViewModel, conversation: ConversationId, message: Message, onSave: () -> Unit, onClose: () -> Unit) {
    val attachment = message.attachment ?: return
    val full by produceState<ImageBitmap?>(null, messageKey(message)) {
        value = model.engine.fileBytes(conversation, message.id, message.direction)?.let { decodeImage(it, 4096) }
    }
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false)) {
        PhotoViewerContent(full, attachment.name, attachment.size, onSave, onClose)
    }
}

@Composable
fun PhotoViewerContent(photo: ImageBitmap?, name: String, size: Long, onSave: () -> Unit, onClose: () -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    Column(Modifier.fillMaxSize().background(Color.Black)) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose, Modifier.size(48.dp)) { Icon(Icons.Default.Close, "Close", tint = Color.White) }
            Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                Text(shortName(name), color = Color.White, maxLines = 2)
                Text(formatSize(size), color = Color.White, style = MaterialTheme.typography.labelSmall)
            }
            TextButton(onClick = onSave) { Text("Save", color = Color.White) }
        }
        Box(
            Modifier.weight(1f).fillMaxWidth().clipToBounds()
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 8f)
                        val limit = Offset(this.size.width * (scale - 1) / 2f, this.size.height * (scale - 1) / 2f)
                        offset = Offset(
                            (offset.x + pan.x).coerceIn(-limit.x, limit.x),
                            (offset.y + pan.y).coerceIn(-limit.y, limit.y),
                        )
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures(onDoubleTap = {
                        scale = if (scale > 1f) 1f else 3f
                        offset = Offset.Zero
                    })
                },
            contentAlignment = Alignment.Center,
        ) {
            if (photo == null) CircularProgressIndicator()
            else Image(
                photo, "Picture: $name",
                Modifier.fillMaxSize().graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
                contentScale = ContentScale.Fit,
            )
        }
    }
}
