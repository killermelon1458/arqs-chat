package us.voidpoint.arqs.chat.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.files.PhotoCleaner
import us.voidpoint.arqs.chat.ui.logic.*

/** What sits in a message box. [bytes] is null while it is read and when it cannot be sent ([error]). */
class PendingAttachment(
    val id: UUID,
    val photo: Boolean,
    val name: String,
    val mediaType: String,
    val size: Long,
    val bytes: ByteArray? = null,
    val error: String? = null,
    /** A copy of the content in the cache, for one too large to hand over as bytes. */
    val source: File? = null,
) {
    val ready: Boolean get() = bytes != null || source != null
}

/** Above this the engine gets a file rather than bytes, because it may have to send it in parts. */
private const val AS_FILE_ABOVE = 100_000

private const val DAY_MS = 24L * 60 * 60 * 1000

/** A photo to clean may be much larger than what can be sent, but not unbounded. */
private const val MAX_PHOTO_SOURCE = 48 * 1024 * 1024

/** A photo without its location, or null when that could not be done. The source is not changed. */
class CleanedPhoto(val bytes: ByteArray, val name: String, val mediaType: String)

/**
 * JPEG, PNG, WebP, GIF and HEIC keep their pixels and lose their metadata. Nothing is ever compressed again
 * (product rule), so any other format, and any damaged file, is refused.
 */
fun cleanPhoto(source: ByteArray, name: String, mediaType: String): CleanedPhoto? = runCatching {
    PhotoCleaner.clean(source)?.let { CleanedPhoto(it, name, mediaType) }
}.getOrNull() // includes running out of memory

private fun describe(context: Context, uri: Uri): Pair<String, Long?> = context.contentResolver.query(
    uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null,
)?.use { cursor ->
    if (!cursor.moveToFirst()) return@use null
    val name = cursor.getString(0) ?: return@use null
    name to (if (cursor.isNull(1)) null else cursor.getLong(1))
} ?: (uri.lastPathSegment.orEmpty() to null)

/** Reads a picked item into the message box and says there whether it can be sent. */
private suspend fun attach(model: AppViewModel, context: Context, conversation: ConversationId, uri: Uri, photo: Boolean) {
    val id = UUID.randomUUID()
    model.attachments[conversation] = PendingAttachment(id, photo, "", "", 0)
    fun current() = model.attachments[conversation]?.id == id
    val described = withContext(Dispatchers.IO) {
        runCatching {
            val (name, size) = describe(context, uri)
            Triple(name, size, context.contentResolver.getType(uri) ?: "application/octet-stream")
        }.getOrNull()
    }
    var name = described?.first.orEmpty()
    var type = described?.third.orEmpty()
    var size = described?.second ?: 0
    fun finish(bytes: ByteArray?, error: String?, source: File? = null) {
        if (current()) {
            model.attachments[conversation] = PendingAttachment(id, photo, name, type, size, bytes, error, source)
        } else {
            source?.delete()
        }
    }
    if (described == null) return finish(null, "That file could not be read.")

    suspend fun read(limit: Long) = withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.openInputStream(uri)!!
                .use { it.readBounded(limit.coerceAtMost(Int.MAX_VALUE - 1L).toInt()) }
        }
    }
    var bytes: ByteArray? = null
    if (photo) {
        val source = read(MAX_PHOTO_SOURCE.toLong())
        val data = source.getOrNull()
            ?: return finish(null, if (source.isFailure) "That photo could not be read." else "That photo is too large to prepare.")
        val cleaned = withContext(Dispatchers.Default) { cleanPhoto(data, name, type) }
            ?: return finish(
                null,
                if (looksLikeImage(data)) "The location could not be removed from this photo, so it cannot be sent."
                else "Only JPEG, PNG, WebP, GIF and HEIC photos can be sent as photos. Photos are never recompressed.",
            )
        bytes = cleaned.bytes
        name = cleaned.name
        type = cleaned.mediaType
        size = cleaned.bytes.size.toLong()
    }
    // The limit applies to what is actually sent.
    val allowance = model.fileAllowance(conversation, name, type)
    if (allowance == null) {
        if (current()) model.attachments.remove(conversation)
        return
    }
    if (size > allowance.maxBytes) return finish(null, tooLargeText(allowance))
    val prepared = bytes
    if (prepared != null && prepared.size <= AS_FILE_ABOVE) return finish(prepared, null)
    // The copy here and the engine's own copy both need room.
    if (size > context.cacheDir.usableSpace / 3) return finish(null, "There is not enough free space to send that file.")
    val result = withContext(Dispatchers.IO) {
        runCatching {
            val directory = File(context.cacheDir, "outgoing").apply { mkdirs() }
            directory.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > DAY_MS }?.forEach { it.delete() }
            val copy = File(directory, id.toString())
            val written = if (prepared != null) {
                copy.writeBytes(prepared)
                prepared.size.toLong()
            } else {
                context.contentResolver.openInputStream(uri)!!.use { input ->
                    copy.outputStream().use { input.copyBounded(it, allowance.maxBytes) }
                }
            }
            if (written == null) {
                copy.delete()
                null
            } else copy to written
        }
    }
    val (copy, written) = result.getOrNull()
        ?: return finish(null, if (result.isFailure) "That file could not be read." else tooLargeText(allowance))
    size = written
    if (written <= AS_FILE_ABOVE) {
        // A small file that did not declare its size.
        val small = withContext(Dispatchers.IO) { copy.readBytes().also { copy.delete() } }
        return finish(small, null)
    }
    finish(prepared, null, copy)
}

/** The bytes copied, or null when there are more than [limit]. */
private fun InputStream.copyBounded(out: OutputStream, limit: Long): Long? {
    val buffer = ByteArray(1 shl 16)
    var total = 0L
    while (true) {
        val n = read(buffer)
        if (n < 0) return total
        total += n
        if (total > limit) return null
        out.write(buffer, 0, n)
    }
}

class Attachers(val photo: () -> Unit, val file: () -> Unit)

/** Photos come from the system photo picker, files from the file picker. */
@Composable
fun rememberAttachers(model: AppViewModel, conversation: ConversationId): Attachers {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    fun take(uri: Uri?, photo: Boolean) {
        if (uri != null) scope.launch { attach(model, context, conversation, uri, photo) }
    }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { take(it, true) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { take(it, false) }
    return Attachers(
        { photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
        { files.launch(arrayOf("*/*")) },
    )
}
