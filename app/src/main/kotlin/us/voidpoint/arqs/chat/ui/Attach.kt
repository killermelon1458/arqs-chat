package us.voidpoint.arqs.chat.ui

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewModelScope
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.contract.FileAllowance
import us.voidpoint.arqs.chat.files.PhotoCleaner
import us.voidpoint.arqs.chat.files.PhotoSource
import us.voidpoint.arqs.chat.files.RawPhotos
import us.voidpoint.arqs.chat.svg.Svg
import us.voidpoint.arqs.chat.svg.looksLikeSvg
import us.voidpoint.arqs.chat.ui.logic.*

/** One item in a message box. Without content it is still being read, or it cannot be sent ([error]). */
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
    /** Set for a recording made here. */
    val voice: Voice? = null,
    /** Asked about before it can be sent; the user has not answered yet. */
    val location: LocationLeft? = null,
) {
    /** It was read, and can be sent once nothing is asked any more. */
    val prepared: Boolean get() = bytes != null || source != null
    val ready: Boolean get() = prepared && location == null

    fun withLocation() = PendingAttachment(id, photo, name, mediaType, size, bytes, error, source, voice)
}

/** Whether a photo whose location could not be removed is known to hold one. */
enum class LocationLeft { Certain, Possible }

/** Above this the engine gets a file rather than bytes, because it may have to send it in parts. */
private const val AS_FILE_ABOVE = 100_000

private const val DAY_MS = 24L * 60 * 60 * 1000

private fun describe(context: Context, uri: Uri): Pair<String, Long?> = context.contentResolver.query(
    uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null,
)?.use { cursor ->
    if (!cursor.moveToFirst()) return@use null
    val name = cursor.getString(0) ?: return@use null
    name to (if (cursor.isNull(1)) null else cursor.getLong(1))
} ?: (uri.lastPathSegment.orEmpty() to null)

/** One item at a time, so that many photos are not in memory together. */
private val reading = Mutex()

/**
 * Shows picked or shared items in the message box at once, beside what is there, then reads them one
 * after the other and says of each whether it can be sent. [photo] is null where the content decides.
 */
internal fun attach(
    scope: CoroutineScope, model: AppViewModel, context: Context, conversation: ConversationId, uris: List<Uri>, photo: Boolean?,
) {
    val items = uris.map { uri -> uri to PendingAttachment(UUID.randomUUID(), photo == true, "", "", 0) }
    items.forEach { (_, item) -> model.attach(conversation, item) }
    scope.launch {
        for ((uri, item) in items) reading.withLock {
            // Removed by the user meanwhile, here and below.
            if (!model.isAttached(conversation, item.id)) return@withLock
            val prepared = prepare(context, item.id, uri, (photo ?: isPhoto(context, uri)) && !isDrawing(context, uri)) { name, type ->
                model.fileAllowance(conversation, name, type)
            }
            if (!model.prepared(conversation, item.id, prepared)) prepared?.source?.delete()
        }
    }
}

/** Null when nothing can be sent there now, which [allowed] has reported. */
private suspend fun prepare(
    context: Context, id: UUID, uri: Uri, picked: Boolean, allowed: suspend (String, String) -> FileAllowance?,
): PendingAttachment? {
    val described = withContext(Dispatchers.IO) {
        runCatching {
            val (name, size) = describe(context, uri)
            Triple(name, size, context.contentResolver.getType(uri) ?: "application/octet-stream")
        }.getOrNull()
    }
    var name = described?.first.orEmpty()
    var type = described?.third.orEmpty()
    var size = described?.second ?: 0
    fun refused(error: String) = PendingAttachment(id, picked, name, type, size, error = error)
    if (described == null) return refused("That file could not be read.")
    if (picked) return preparePhoto(context, id, uri, name, type, allowed)
    // The limit applies to what is actually sent.
    val allowance = allowed(name, type) ?: return null
    if (size > allowance.maxBytes) return refused(tooLargeText(allowance))
    // The copy here and the engine's own copy both need room.
    if (size > context.cacheDir.usableSpace / 3) return refused("There is not enough free space to send that file.")
    val copy = File(outgoing(context), id.toString())
    // Also when this is cancelled halfway, no part of a copy stays behind.
    var kept = false
    try {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openInputStream(uri)!!.use { input ->
                    copy.outputStream().use { input.copyBounded(it, allowance.maxBytes) }
                }
            }
        }
        size = result.getOrNull()
            ?: return refused(if (result.isFailure) "That file could not be read." else tooLargeText(allowance))
        if (size <= AS_FILE_ABOVE) {
            // A small file that did not declare its size.
            return PendingAttachment(id, picked, name, type, size, withContext(Dispatchers.IO) { copy.readBytes() })
        }
        kept = true
        return PendingAttachment(id, picked, name, type, size, source = copy)
    } finally {
        if (!kept) copy.delete()
    }
}

/**
 * A photo loses its location and other metadata and keeps its pixels: nothing is ever compressed again or changed
 * to another format. It is read from where it is and written to a copy, and never held as a whole. When that
 * cannot be done, the user is asked whether it may go as it is.
 */
internal suspend fun preparePhoto(
    context: Context, id: UUID, uri: Uri, name: String, type: String, allowed: suspend (String, String) -> FileAllowance?,
): PendingAttachment? {
    fun refused(error: String) = PendingAttachment(id, true, name, type, 0, error = error)
    val allowance = allowed(name, type) ?: return null
    val copy = File(outgoing(context), id.toString())
    val unread = File(copy.path + ".in")
    var kept = false
    try {
        val made = withContext(Dispatchers.IO) {
            runCatching {
                PhotoInput.open(context, uri, unread, allowance.maxBytes).use { input ->
                    val source = input.source ?: return@use refused(tooLargeText(allowance))
                    val cleaned = PhotoCleaner.clean(source)
                    val size = cleaned?.size ?: source.size
                    if (size > allowance.maxBytes) return@use refused(tooLargeText(allowance))
                    // The copy here and the engine's own copy both need room.
                    if (size > context.cacheDir.usableSpace / 3) return@use refused("There is not enough free space to send that file.")
                    val location = when {
                        cleaned != null || type.lowercase() in WITHOUT_LOCATION -> null
                        else -> when (RawPhotos.holdsLocation(source)) {
                            true -> LocationLeft.Certain
                            false -> null
                            null -> LocationLeft.Possible
                        }
                    }
                    copy.outputStream().use { out ->
                        if (cleaned != null) cleaned.writeTo(out) { ensureActive() } else input.copyTo(out) { ensureActive() }
                    }
                    if (size <= AS_FILE_ABOVE) PendingAttachment(id, true, name, type, size, copy.readBytes(), location = location)
                    else PendingAttachment(id, true, name, type, size, source = copy, location = location)
                }
            }
        }
        val result = made.getOrElse { if (it is CancellationException) throw it else refused("That photo could not be read.") }
        kept = result.source != null
        return result
    } finally {
        unread.delete()
        if (!kept) copy.delete()
    }
}

/** A photo where it lies, or a copy of it when it comes from an app that only gives it from start to end. */
private class PhotoInput(private val stream: FileInputStream?, val source: PhotoSource?) : AutoCloseable {
    fun copyTo(out: OutputStream, onPart: () -> Unit) {
        val buffer = ByteArray(1 shl 16)
        var at = 0L
        while (at < source!!.size) {
            val count = minOf(buffer.size.toLong(), source.size - at).toInt()
            source.read(at, buffer, 0, count)
            out.write(buffer, 0, count)
            at += count
            onPart()
        }
    }

    override fun close() { stream?.close() }

    companion object {
        /** Its source is null when there is more than [limit]. */
        fun open(context: Context, uri: Uri, copy: File, limit: Long): PhotoInput {
            // The size decides, as a pipe has none and can be read only once.
            runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()?.let { descriptor ->
                val stream = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
                val size = runCatching { stream.channel.size() }.getOrDefault(0)
                if (size > 0 && size == descriptor.statSize && runCatching { stream.channel.position(0) }.isSuccess) {
                    return PhotoInput(stream, stream.source(size))
                }
                stream.close()
            }
            val size = context.contentResolver.openInputStream(uri)!!.use { input -> copy.outputStream().use { input.copyBounded(it, limit) } }
                ?: return PhotoInput(null, null)
            val stream = copy.inputStream()
            return PhotoInput(stream, stream.source(size))
        }

        private fun FileInputStream.source(length: Long) = object : PhotoSource {
            override val size = length
            override fun read(at: Long, into: ByteArray, offset: Int, count: Int) {
                val buffer = ByteBuffer.wrap(into, offset, count)
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer, at + buffer.position() - offset) < 0) throw EOFException()
                }
            }
        }
    }
}

private suspend fun outgoing(context: Context): File = withContext(Dispatchers.IO) {
    File(context.cacheDir, "outgoing").apply {
        mkdirs()
        listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > DAY_MS }?.forEach { it.delete() }
    }
}

/** Images that hold no location. They cannot be shown as photos, so they go as files. */
private val WITHOUT_LOCATION = setOf("image/svg+xml", "image/bmp", "image/x-ms-bmp", "image/x-icon", "image/vnd.microsoft.icon")

/** Told from its type, its name or its first bytes, so that a photo shared as a plain file loses its location too. */
private suspend fun isPhoto(context: Context, uri: Uri): Boolean = withContext(Dispatchers.IO) {
    runCatching {
        val type = context.contentResolver.getType(uri)?.lowercase().orEmpty()
        type.startsWith("image/") && type !in WITHOUT_LOCATION ||
            isRawPhotoName(describe(context, uri).first) ||
            context.contentResolver.openInputStream(uri)!!.use { input -> input.readFirst(16).let { looksLikeImage(it) || looksLikeRaw(it) } }
    }.getOrDefault(false)
}

/** A drawing goes unchanged, also when it was chosen or shared as a photo. */
private suspend fun isDrawing(context: Context, uri: Uri): Boolean = Svg.drawer != null && withContext(Dispatchers.IO) {
    runCatching { context.contentResolver.openInputStream(uri)!!.use { looksLikeSvg(it.readFirst(4096)) } }.getOrDefault(false)
}

private fun InputStream.readFirst(count: Int): ByteArray {
    val out = ByteArray(count)
    var at = 0
    while (at < count) {
        val n = read(out, at, count - at)
        if (n < 0) break
        at += n
    }
    return out.copyOf(at)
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
    val context = LocalContext.current.applicationContext
    fun take(uri: Uri?, photo: Boolean) {
        // Goes on when the user looks at another chat meanwhile.
        if (uri != null) attach(model.viewModelScope, model, context, conversation, listOf(uri), photo)
    }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { take(it, true) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { take(it, false) }
    return Attachers(
        { photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
        { files.launch(arrayOf("*/*")) },
    )
}
