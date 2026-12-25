package us.voidpoint.arqs.chat.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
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
)

/** A photo to clean may be much larger than what can be sent, but not unbounded. */
private const val MAX_PHOTO_SOURCE = 48 * 1024 * 1024
private const val REENCODE_QUALITY = 95

/** A photo without its location, or null when that could not be done. The source is not changed. */
class CleanedPhoto(val bytes: ByteArray, val name: String, val mediaType: String)

/**
 * JPEG, PNG and WebP keep their pixels and lose their metadata. Anything else that decodes is
 * encoded again. A damaged file of a known format is refused, never sent as it is.
 */
fun cleanPhoto(source: ByteArray, name: String, mediaType: String): CleanedPhoto? = runCatching {
    if (looksLikeImage(source)) {
        PhotoCleaner.clean(source)?.let { CleanedPhoto(it, name, mediaType) }
    } else {
        reencode(source, name)
    }
}.getOrNull() // includes running out of memory

private fun reencode(source: ByteArray, name: String): CleanedPhoto? {
    val bitmap = if (Build.VERSION.SDK_INT >= 28) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(source))) { decoder, info, _ ->
            require(imageBoundsAllowed(info.size.width, info.size.height))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } else {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(source, 0, source.size, bounds)
        if (!imageBoundsAllowed(bounds.outWidth, bounds.outHeight)) return null
        BitmapFactory.decodeByteArray(source, 0, source.size) ?: return null
    }
    val format = if (bitmap.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
    val out = ByteArrayOutputStream()
    if (!bitmap.compress(format, REENCODE_QUALITY, out)) return null
    val (extension, type) =
        if (format == Bitmap.CompressFormat.PNG) "png" to "image/png" else "jpg" to "image/jpeg"
    return CleanedPhoto(out.toByteArray(), "${name.substringBeforeLast('.').ifEmpty { "photo" }}.$extension", type)
}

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
    fun finish(bytes: ByteArray?, error: String?) {
        if (current()) {
            model.attachments[conversation] = PendingAttachment(id, photo, name, type, size, bytes, error)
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
            ?: return finish(null, "The location could not be removed from this photo, so it cannot be sent.")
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
    if (bytes == null) {
        val result = read(allowance.maxBytes)
        bytes = result.getOrNull()
            ?: return finish(null, if (result.isFailure) "That file could not be read." else tooLargeText(allowance))
        size = bytes.size.toLong()
    }
    finish(bytes, null)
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
