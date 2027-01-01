package us.voidpoint.arqs.chat.ui

import android.graphics.Bitmap
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.ui.logic.formatSize

/** What can be done with a very large picture just now. */
sealed interface LargeState {
    /** It is made ready only when somebody asks. */
    data class Offered(val width: Int, val height: Int, val estimate: Long) : LargeState
    data class Waiting(val offer: Offered) : LargeState
    data class Preparing(val offer: Offered, val fraction: Float) : LargeState
    /** What is kept of it takes [bytes]. */
    data class Ready(val bytes: Long) : LargeState
}

/**
 * The very large pictures of the process. One after the other is made ready, wherever the user is meanwhile;
 * [onWork] keeps the app running for it. Nothing here knows a message, only its file.
 */
class LargePictures(
    /** The folder with what was made of files, see [us.voidpoint.arqs.chat.contract.ChatEngine.kept]. */
    private val root: File,
    private val read: suspend (PhotoKey) -> StoredPhoto?,
    private val onWork: () -> Unit = {},
    private val onDone: (PhotoKey) -> Unit = {},
    private val free: (File) -> Long = { it.usableSpace },
    private val most: Long = MOST,
    private val offer: (File) -> LargePicture.Offer? = LargePicture::offer,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val now = MutableStateFlow<Map<PhotoKey, LargeState>>(emptyMap())
    val states: StateFlow<Map<PhotoKey, LargeState>> = now
    private val ended = MutableSharedFlow<PhotoKey>(extraBufferCapacity = 8)
    /** Each one that was just made ready. */
    val finished: SharedFlow<PhotoKey> = ended
    private val notes = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** What the user should know. */
    val notices: SharedFlow<String> = notes
    private val taken = MutableStateFlow(0L)
    /** The storage that all of them take. */
    val total: StateFlow<Long> = taken
    /** Few at a time, as each may have to be read a little. */
    private val looking = Dispatchers.IO.limitedParallelism(2)
    private val wanted = Channel<PhotoKey>(Channel.UNLIMITED)
    private val stopped: MutableSet<PhotoKey> = ConcurrentHashMap.newKeySet()
    /** Files that are none of these, or could not be made ready. Not looked at again until the app is started anew. */
    private val failed: MutableSet<PhotoKey> = ConcurrentHashMap.newKeySet()

    val working get() = now.value.values.any { it is LargeState.Waiting || it is LargeState.Preparing }

    init {
        scope.launch {
            // Left by an app that was ended in the middle.
            root.listFiles()?.forEach { File(it, LargePicture.PART).delete() }
            count()
            for (key in wanted) runCatching { make(key) }.onFailure { set(key, null) }
        }
    }

    private fun set(key: PhotoKey, state: LargeState?) = now.update { if (state == null) it - key else it + (key to state) }

    private fun ready() = root.listFiles()?.map { File(it, LargePicture.NAME) }?.filter { it.isFile }.orEmpty()

    fun count() { taken.value = ready().sumOf { it.length() } }

    /** Finds out whether the picture of [key] is one of these. Cheap, and only once for each. */
    suspend fun look(key: PhotoKey) {
        if (key in now.value || key in failed) return
        val state = withContext(looking) { found(key) } ?: return
        now.update { if (key in it) it else it + (key to state) }
    }

    private suspend fun found(key: PhotoKey): LargeState? {
        val stored = read(key) ?: return null
        val made = File(stored.kept ?: return null, LargePicture.NAME)
        if (made.isFile) return LargeState.Ready(made.length())
        val offer = stored.file?.let { file ->
            runCatching { offer(file) }.getOrNull().also { if (it == null && file.exists()) failed += key }
        } ?: return null
        return LargeState.Offered(offer.width, offer.height, offer.estimate)
    }

    fun prepare(key: PhotoKey) {
        val offer = now.value[key] as? LargeState.Offered ?: return
        if (!fits(offer)) return
        stopped -= key
        set(key, LargeState.Waiting(offer))
        wanted.trySend(key)
        onWork()
    }

    /** Whether there is room for it. Says so when there is not. */
    private fun fits(offer: LargeState.Offered): Boolean {
        val space = free(root.parentFile ?: root)
        if (space >= offer.estimate + SPARE) return true
        notes.tryEmit("There is not enough free storage to view this picture. It needs ${formatSize(offer.estimate + SPARE)}, and ${formatSize(space)} is free.")
        return false
    }

    fun cancel(key: PhotoKey) {
        val state = now.value[key]
        stopped += key
        // One that was not begun yet is over at once; the other ends itself in a moment.
        if (state is LargeState.Waiting) set(key, state.offer)
    }

    fun cancelAll() = now.value.forEach { (key, state) -> if (state is LargeState.Waiting || state is LargeState.Preparing) cancel(key) }

    private suspend fun make(key: PhotoKey) {
        val offer = (now.value[key] as? LargeState.Waiting)?.offer ?: return
        val stored = read(key)
        val file = stored?.file
        val kept = stored?.kept
        if (file == null || kept == null) return set(key, null)
        set(key, LargeState.Preparing(offer, 0f))
        makeRoom(offer.estimate)
        // Those before it have taken some since it was asked for.
        if (!fits(offer)) return set(key, offer)
        val done = runCatching {
            LargePicture.prepare(file, kept, { key !in stopped && file.exists() }) { fraction ->
                now.update { all ->
                    val before = all[key] as? LargeState.Preparing
                    if (before == null || fraction < before.fraction + 0.005f) all else all + (key to LargeState.Preparing(offer, fraction))
                }
            }
            val small = File(kept, "preview")
            if (!small.exists()) LargePicture.open(file, kept)!!.use { picture ->
                write(picture.whole(1024)!!, Bitmap.CompressFormat.JPEG, File(kept, "preview.part"), small)
            }
        }
        count()
        when {
            !file.exists() -> { kept.deleteRecursively(); count(); set(key, null) }
            key in stopped -> { File(kept, LargePicture.NAME).delete(); count(); set(key, offer) }
            done.isFailure -> {
                File(kept, LargePicture.NAME).delete()
                count()
                failed += key
                set(key, null)
                notes.tryEmit("This picture could not be prepared. It can still be saved or opened in another app.")
            }
            else -> {
                set(key, LargeState.Ready(File(kept, LargePicture.NAME).length()))
                ended.tryEmit(key)
                onDone(key)
            }
        }
    }

    /** All of them together stay below a limit; those that were not looked at for longest go. */
    private suspend fun makeRoom(bytes: Long) {
        val old = ready().sortedBy { it.lastModified() }
        var sum = old.sumOf { it.length() } + bytes
        for (file in old) {
            if (sum <= most) break
            sum -= file.length()
            file.delete()
        }
        lookAgain()
    }

    private suspend fun lookAgain() {
        for ((key, state) in now.value) if (state is LargeState.Ready) {
            val kept = read(key)?.kept
            if (kept == null || !File(kept, LargePicture.NAME).isFile) set(key, found(key))
        }
        count()
    }

    /** Deletes what was made of it, except for the small preview. */
    fun free(key: PhotoKey) {
        scope.launch {
            val made = read(key)?.kept?.let { File(it, LargePicture.NAME) }
            val bytes = made?.length() ?: 0
            if (made?.delete() == true) notes.tryEmit("${formatSize(bytes)} freed. The picture itself is still here.")
            lookAgain()
        }
    }

    fun freeAll() {
        scope.launch {
            var bytes = 0L
            ready().forEach { val size = it.length(); if (it.delete()) bytes += size }
            if (bytes > 0) notes.tryEmit("${formatSize(bytes)} freed. The pictures themselves are still here.")
            lookAgain()
        }
    }

    private companion object {
        const val MOST = 1024L * 1024 * 1024
        /** Always left free for everything else. */
        const val SPARE = 200L * 1024 * 1024
    }
}

internal fun pixelText(width: Int, height: Int) = String.format(Locale.US, "%,d × %,d pixels", width, height)
