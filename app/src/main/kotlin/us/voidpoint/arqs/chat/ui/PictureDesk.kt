package us.voidpoint.arqs.chat.ui

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import java.io.ByteArrayInputStream
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.PictureDraft
import us.voidpoint.arqs.chat.ui.logic.errorText

/**
 * The picture being chosen or adjusted, one at a time. It outlives rotation, and also the end of the app: where
 * it lies and the chosen part are saved, never the picture itself.
 */
class PictureDesk(
    private val engine: ChatEngine, private val saved: SavedStateHandle, private val scope: CoroutineScope, private val say: (String) -> Unit,
) {
    /** The one in the editor. */
    var open by mutableStateOf(saved.get<String>(OPEN)?.let(PictureDraft::decode))
        private set
    /** Chosen in the first setup, before there is an installation to give it to. */
    var chosen by mutableStateOf(saved.get<String>(CHOSEN)?.let(PictureDraft::decode))
        private set
    /** For whom one is being opened or saved. */
    var busy by mutableStateOf<String?>(null)
        private set
    private var work: Job? = null
    /** So that nothing is cleared away while it is being written. */
    private val files = Mutex()

    private fun edit(draft: PictureDraft?) {
        open = draft
        saved[OPEN] = draft?.encode()
    }

    private fun choose(draft: PictureDraft?) {
        chosen = draft
        saved[CHOSEN] = draft?.encode()
    }

    fun move(by: (PicturePart) -> PicturePart) {
        // Not while it is being saved, as what is saved is what was seen.
        if (busy == null) open?.let { edit(it.copy(part = by(it.part))) }
    }

    fun pick(context: Context, uri: Uri, target: String) = work(context, target) { files ->
        val name = withContext(Dispatchers.IO) { files.add { context.contentResolver.openInputStream(uri) } }
        edit(PictureDraft(target, name, PicturePart.Middle))
    }

    fun adjust(context: Context, ref: AvatarRef, target: String) = work(context, target) { files ->
        val source = engine.avatarSource(ref) ?: throw PictureProblem("The picture could not be read. Choose it again.")
        val part = source.part ?: PicturePart.Middle
        val name = withContext(Dispatchers.IO) {
            if (source.part != null) files.restore(source.picture) else files.add { ByteArrayInputStream(source.picture) }
        }
        edit(PictureDraft(target, name, part, before = part))
    }

    fun adjustChosen() = chosen?.let { edit(it.copy(before = it.part)) }

    /** Nothing changes. Too late once it is being saved. */
    fun cancel(context: Context) {
        if (open != null && busy != null) return
        work?.cancel()
        edit(null)
        tidy(context)
    }

    fun use(context: Context) {
        val draft = open ?: return
        when {
            draft.part == draft.before -> cancel(context)
            draft.target == PictureDraft.SETUP -> {
                choose(draft)
                cancel(context)
            }
            else -> work(context, draft.target) { files ->
                val input = finished(files, draft)
                val command = if (draft.target == PictureDraft.OWN) Command.SetOwnAvatar(input, adjusted = draft.before != null)
                else Command.SetContactAvatar(ContactId(UUID.fromString(draft.target)), input)
                when (val result = engine.submit(command)) {
                    is Admission.Accepted -> {
                        edit(null)
                        say("Picture saved.")
                    }
                    is Admission.Rejected -> say(errorText(result.error))
                }
            }
        }
    }

    /** Gives the picture chosen in the setup to the new installation. */
    suspend fun saveChosen(context: Context) {
        val draft = chosen ?: return
        try {
            val result = engine.submit(Command.SetOwnAvatar(finished(PictureFiles(context), draft)))
            if (result is Admission.Rejected) say(errorText(result.error)) else choose(null)
        } catch (problem: PictureProblem) {
            say(problem.message!!)
        }
        tidy(context)
    }

    /** Deletes what nobody is working on any more, such as after the app was ended for good. */
    fun tidy(context: Context) {
        scope.launch { files.withLock { clear(PictureFiles(context)) } }
    }

    private suspend fun finished(files: PictureFiles, draft: PictureDraft) =
        withContext(Dispatchers.Default) {
            try {
                files.finish(draft.file, draft.part)
            } catch (_: OutOfMemoryError) {
                null
            }
        } ?: throw PictureProblem("The picture is no longer there. Choose it again.")

    private suspend fun clear(files: PictureFiles) {
        val kept = listOfNotNull(open?.file, chosen?.file)
        withContext(Dispatchers.IO) { files.keepOnly(kept) }
    }

    private fun work(context: Context, target: String, block: suspend (PictureFiles) -> Unit) {
        if (busy != null) return
        busy = target
        work = scope.launch {
            val folder = PictureFiles(context)
            try {
                files.withLock {
                    block(folder)
                    clear(folder)
                }
            } catch (problem: PictureProblem) {
                say(problem.message!!)
            } finally {
                busy = null
            }
        }
    }

    private companion object {
        const val OPEN = "pictureOpen"
        const val CHOSEN = "pictureChosen"
    }
}
