package us.voidpoint.arqs.chat.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

/** A file chosen and read, waiting for the user to confirm sending it. */
class ChosenFile(val conversation: ConversationId, val name: String, val mediaType: String, val bytes: ByteArray)

private fun describe(context: Context, uri: Uri): Pair<String, Long?> = context.contentResolver.query(
    uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null,
)?.use { cursor ->
    if (!cursor.moveToFirst()) return@use null
    val name = cursor.getString(0) ?: return@use null
    name to (if (cursor.isNull(1)) null else cursor.getLong(1))
} ?: (uri.lastPathSegment.orEmpty() to null)

/** Opens the system file picker. Nothing is sent until the user confirms. */
@Composable
fun rememberFileAttacher(model: AppViewModel, conversation: ConversationId): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val (name, size, type) = withContext(Dispatchers.IO) {
                runCatching {
                    val (name, size) = describe(context, uri)
                    Triple(name, size, context.contentResolver.getType(uri) ?: "application/octet-stream")
                }.getOrNull()
            } ?: run {
                model.message = "That file could not be read."
                return@launch
            }
            val allowance = model.fileAllowance(conversation, name, type) ?: return@launch
            if (size != null && size > allowance.maxBytes) {
                model.message = tooLargeText(allowance)
                return@launch
            }
            val read = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)!!
                        .use { it.readBounded(allowance.maxBytes.coerceAtMost(Int.MAX_VALUE - 1L).toInt()) }
                }
            }
            val bytes = read.getOrNull()
            when {
                read.isFailure -> model.message = "That file could not be read."
                bytes == null -> model.message = tooLargeText(allowance)
                else -> model.chosenFile = ChosenFile(conversation, name, type, bytes)
            }
        }
    }
    return { launcher.launch(arrayOf("*/*")) }
}

@Composable
fun ConfirmSendFile(model: AppViewModel, conversation: ConversationId) {
    val chosen = model.chosenFile?.takeIf { it.conversation == conversation } ?: return
    val metadata = if (looksLikeImage(chosen.bytes)) {
        " It is sent unchanged, including any location and camera details stored in the picture."
    } else {
        " It is sent unchanged."
    }
    Confirm(
        "Send file?", "${shortName(chosen.name)} (${formatSize(chosen.bytes.size.toLong())}).$metadata",
        "Send", { model.sendFile(chosen) }, { model.chosenFile = null },
    )
}

/** Saves a copy through the system picker. The app never opens a file itself. */
@Composable
fun rememberFileSaver(model: AppViewModel, conversation: ConversationId): (Message) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by rememberSaveable { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        // The message key, "direction:id".
        val target = saving?.split(':')?.let { Direction.valueOf(it[0]) to MessageId(UUID.fromString(it[1])) }
        saving = null
        val uri = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || uri == null || target == null) {
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val bytes = model.engine.fileBytes(conversation, target.second, target.first)
            val saved = bytes != null && withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(bytes) } }.isSuccess
            }
            model.message = if (saved) "File saved." else "The file could not be saved. Check the free space."
        }
    }
    return save@{ message ->
        val attachment = message.attachment ?: return@save
        saving = messageKey(message)
        launcher.launch(
            Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(attachment.mediaType)
                .putExtra(Intent.EXTRA_TITLE, attachment.name),
        )
    }
}

/** Bounds are checked before decoding, and only one frame is ever decoded. */
private fun inlineImage(bytes: ByteArray): ImageBitmap? {
    if (!looksLikeImage(bytes)) return null
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (!imageBoundsAllowed(bounds.outWidth, bounds.outHeight)) null else previewBitmap(bytes)?.asImageBitmap()
    }.getOrNull() // includes running out of memory
}

/** A file inside a bubble: the picture when it is one, and always its name, size and type. */
@Composable
fun AttachmentContent(model: AppViewModel?, conversation: ConversationId?, message: Message) {
    val attachment = message.attachment ?: return
    val picture by produceState<ImageBitmap?>(null, messageKey(message), attachment.available) {
        value = if (model == null || conversation == null || !attachment.available) {
            null
        } else {
            model.engine.fileBytes(conversation, message.id, message.direction)
                ?.let { withContext(Dispatchers.Default) { inlineImage(it) } }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        picture?.let {
            Image(
                it, "Picture: ${attachment.name}", Modifier.sizeIn(maxWidth = 240.dp, maxHeight = 240.dp),
                contentScale = ContentScale.Fit,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (picture == null) Icon(Icons.AutoMirrored.Filled.InsertDriveFile, null)
            Column {
                Text(shortName(attachment.name), maxLines = 3)
                Text(
                    "${formatSize(attachment.size)}, ${attachment.mediaType}",
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
        if (sendingInProgress(message)) LinearProgressIndicator(Modifier.width(160.dp))
        attachmentNote(message)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}
