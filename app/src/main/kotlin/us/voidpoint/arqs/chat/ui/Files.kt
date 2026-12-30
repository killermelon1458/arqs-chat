package us.voidpoint.arqs.chat.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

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
            // Streamed from the app's copy; only an engine without files hands over bytes.
            val file = model.engine.file(conversation, target.second, target.first)
            val bytes = if (file == null) model.engine.fileBytes(conversation, target.second, target.first) else null
            val saved = (file != null || bytes != null) && withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri, "wt")!!.use { out ->
                        if (file != null) file.inputStream().use { it.copyTo(out) } else out.write(bytes!!)
                    }
                }.isSuccess
            }
            val text = if (saved) "File saved." else "The file could not be saved. Check the free space."
            model.opens = if (!saved) null else text to {
                // The saved copy, readable and no more, in whatever app the user picks.
                val view = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, context.contentResolver.getType(uri) ?: "*/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                model.opens = null
                model.message = try {
                    context.startActivity(view)
                    null
                } catch (_: RuntimeException) {
                    "No app on this device can open that file."
                }
            }
            model.message = text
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

/**
 * Opens a stored file in an app of the user's choice. A file that is not all here, or that no app can
 * open, gets its menu instead, which has Save.
 */
@Composable
fun rememberFileOpening(model: AppViewModel, conversation: ConversationId): (Message, menu: () -> Unit) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    return { message, menu ->
        val attachment = message.attachment
        if (attachment == null || !attachment.available) menu() else scope.launch {
            val file = model.engine.file(conversation, message.id, message.direction)
            if (file == null || !OpenFileProvider.openElsewhere(
                    context, file, attachment.name, openType(attachment.name, attachment.mediaType),
                )
            ) {
                model.message = "No app on this device can open that file."
                menu()
            }
        }
    }
}

/** The sender's type, or the one its name suggests when the sender's says nothing. */
private fun openType(name: String, type: String): String =
    type.takeUnless { it == "application/octet-stream" || it == "*/*" }
        ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
        ?: type
