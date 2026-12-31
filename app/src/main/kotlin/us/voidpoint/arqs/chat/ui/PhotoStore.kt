package us.voidpoint.arqs.chat.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import android.os.Process
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.contract.ChatEngine
import us.voidpoint.arqs.chat.svg.*
import us.voidpoint.arqs.chat.ui.logic.*

/** What the chat shows of a photo or drawing. */
class ChatPhoto(val image: ImageBitmap, val raw: Boolean = false)

/** The file of a message: in the app's storage, or its bytes where the engine keeps no files. */
class StoredPhoto(
    val file: File?, val bytes: ByteArray?,
    /** Where to keep what was made of it. It is deleted together with the file. */
    val kept: File? = null,
) {
    fun open(): PhotoFile? = if (file != null) PhotoFile.of(file) else bytes?.let { PhotoFile.of(it) }

    /** For the viewer: one that was made ready is read from what was made of it. */
    fun parts(): PictureParts? =
        (if (file != null && kept != null) LargePicture.open(file, kept) else null) ?: open()

    /** Its bytes when it is a drawing and builds like this one show them. */
    fun drawing(): ByteArray? {
        if (Svg.drawer == null) return null
        val all = bytes ?: file?.takeIf { it.length() <= SvgDrawing.MAX_BYTES }?.readBytes()
        return all?.takeIf { Svg.shows(it) }
    }
}

suspend fun ChatEngine.storedPhoto(key: PhotoKey): StoredPhoto? {
    val file = file(key.conversation, key.message, key.direction)
    if (file != null) return StoredPhoto(file, null, kept(key.conversation, key.message, key.direction))
    return fileBytes(key.conversation, key.message, key.direction)?.let { StoredPhoto(null, it) }
}

/** Photos and drawings, each with a queue of its own: a drawing that takes long never holds up a photo. */
class PictureCache(private val read: suspend (PhotoKey) -> StoredPhoto?) {
    private val found = mutableSetOf<PhotoKey>()
    /** One after the other, beside the photos that are still to be shown. */
    private val writing = Executors.newSingleThreadExecutor { work ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); work.run() }, "previews").apply { isDaemon = true }
    }
    private val photos = LoadCache<PhotoKey, ChatPhoto>(12) { key ->
        val stored = read(key)
        val drawing = stored != null && withContext(Dispatchers.IO) { runCatching { stored.drawing() }.getOrNull() } != null
        if (drawing) null.also { found += key }
        else stored?.let { withContext(Dispatchers.IO) { runCatching { preview(it) { work -> writing.execute(work) } }.getOrNull() } } // also when memory runs out
    }
    private val drawings = LoadCache<PhotoKey, ChatPhoto>(12) { key ->
        withContext(Dispatchers.IO) { runCatching { read(key)?.drawing() }.getOrNull() }
            ?.let { decodeImage(it, PREVIEW) }?.let { ChatPhoto(it) }
    }

    /** Counts how often each was to be looked at anew, because more is there to show it with. */
    val renewed = mutableStateMapOf<PhotoKey, Int>()

    fun forget(key: PhotoKey) {
        photos.forget(key)
        renewed[key] = (renewed[key] ?: 0) + 1
    }

    fun peek(key: PhotoKey): ChatPhoto? = photos.peek(key) ?: drawings.peek(key)

    suspend fun get(key: PhotoKey): ChatPhoto? =
        peek(key) ?: (if (key in found) null else photos.get(key)) ?: if (key in found) drawings.get(key) else null
}

private const val PREVIEW = 1024

/** From this on a preview is made once and kept. */
private const val KEEP_PIXELS = 4_000_000L
private const val KEEP_BYTES = 2_000_000L

/** A photo that ended the app this often while it was read is left alone, and stays a file. */
private const val MOST_TRIES = 2

/** Only a photo this large is a danger to the app. */
private const val LARGE_PIXELS = 30_000_000L

/**
 * Blocks. Null when it is not a photo, or not one that is shown by itself. What is to be kept of it is handed to
 * [later], so that nobody waits for it to be written.
 */
internal fun preview(stored: StoredPhoto, later: (() -> Unit) -> Unit = { it() }): ChatPhoto? {
    val folder = stored.kept
    val kept = folder?.let { File(it, "preview") }
    if (kept?.isFile == true) {
        BitmapFactory.decodeFile(kept.path)?.let { return ChatPhoto(it.asImageBitmap(), File(folder, "raw").exists()) }
        kept.delete()
    }
    val photo = stored.open() ?: return null
    val pixels = photo.size.width.toLong() * photo.size.height
    val tries = folder?.takeIf { pixels > LARGE_PIXELS }?.let { File(it, "tries") }
    if (tries != null) {
        if (tries.length() >= MOST_TRIES) return null
        folder.mkdirs()
        tries.appendBytes(ByteArray(1))
    }
    val made = try {
        photo.whole(PREVIEW) ?: return null
    } finally {
        // Reached unless the app ended.
        tries?.delete()
    }
    if (folder != null && (photo.raw || pixels >= KEEP_PIXELS || stored.file!!.length() >= KEEP_BYTES)) {
        later { runCatching { keep(made, photo.raw, folder, stored.file!!) } }
    }
    return ChatPhoto(made.asImageBitmap(), photo.raw)
}

/** Writes [made] by way of [part]. Without enough storage nothing is left, and never the first part of a picture. */
internal fun write(made: Bitmap, format: Bitmap.CompressFormat, part: File, to: File) {
    try {
        // This tells of a full storage by its result alone.
        if (part.outputStream().use { made.compress(format, 88, it) }) part.renameTo(to)
    } finally {
        part.delete()
    }
}

private fun keep(made: Bitmap, raw: Boolean, folder: File, of: File) {
    folder.mkdirs()
    if (raw) File(folder, "raw").createNewFile()
    val part = File(folder, "preview.part")
    write(made, if (made.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, part, File(folder, "preview"))
    // Deleted meanwhile, with its message.
    if (!of.exists()) folder.deleteRecursively()
}
