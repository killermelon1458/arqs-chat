package us.voidpoint.arqs.chat.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.LoadCache
import us.voidpoint.arqs.chat.ui.logic.*

class Composer(text: String, replyTo: MessageId?, replySender: String? = null) {
    var text by mutableStateOf(text)
    var replyTo by mutableStateOf(replyTo)
    /** In a group, who wrote [replyTo]. */
    var replySender by mutableStateOf(replySender)
    var inFlight by mutableStateOf(false)
    /** Kept until the message is admitted, so repeating a send of the same content cannot duplicate it. */
    var pending: SendText? = null
}

/** Pairing UI state. Kept in memory only, so rotation preserves it and nothing is written to saved state. */
class PairingUiState {
    var exported by mutableStateOf<PairingBytes?>(null)
    var exportError by mutableStateOf<ChatError?>(null)
    var dismissedReview by mutableStateOf<ReviewHandle?>(null)
    var responseClosed by mutableStateOf(false)
    var replacement by mutableStateOf<List<ContactView>?>(null)
    var busy by mutableStateOf(false)
}

class AppViewModel(
    val engine: ChatEngine, private val saved: SavedStateHandle = SavedStateHandle(),
    /** Null where a very large picture is a file like any other. */
    val large: LargePictures? = null,
) : ViewModel() {
    var stack by mutableStateOf(
        saved.get<ArrayList<String>>(STACK)?.mapNotNull(::decode)?.takeIf { it.isNotEmpty() }
            ?: listOf<Screen>(Screen.Conversations),
    )
        private set
    var message by mutableStateOf<String?>(null)
    /** What the current message offers to open, only while it is that message. */
    var opens by mutableStateOf<Pair<String, () -> Unit>?>(null)
    /** Kept in memory only, so rotation preserves it. */
    /** Kept here so that moving between screens does not restart its waits. */
    val banner = us.voidpoint.arqs.chat.ui.logic.BannerState()

    /** The photos and files waiting in each message box, in the order they are sent. Not kept across process death. */
    val attachments = mutableStateMapOf<ConversationId, List<PendingAttachment>>()

    fun attach(id: ConversationId, item: PendingAttachment) {
        attachments[id] = attachments[id].orEmpty() + item
    }

    /** The picture being chosen or adjusted. */
    val pictures = PictureDesk(engine, saved, viewModelScope) { message = it }

    fun isAttached(id: ConversationId, item: UUID) = attachments[id].orEmpty().any { it.id == item }

    /** Puts [result] in the place of [item], or takes the item away for null. False when the user already did. */
    fun prepared(id: ConversationId, item: UUID, result: PendingAttachment?): Boolean {
        val waiting = attachments[id].orEmpty()
        if (!isAttached(id, item)) return false
        setAttachments(id, waiting.mapNotNull { if (it.id == item) result else it })
        return true
    }

    /** The user agreed that this one goes with its location. */
    fun sendWithLocation(id: ConversationId, item: UUID) =
        setAttachments(id, attachments[id].orEmpty().map { if (it.id == item) it.withLocation() else it })

    fun removeAttachment(id: ConversationId, item: UUID) {
        attachments[id].orEmpty().find { it.id == item }?.source?.delete()
        prepared(id, item, null)
    }

    private fun setAttachments(id: ConversationId, items: List<PendingAttachment>) {
        if (items.isEmpty()) attachments.remove(id) else attachments[id] = items
    }

    /** Finishes what follows the end of a recording, also when its chat was left. */
    fun keepRecording(work: suspend () -> Unit) {
        viewModelScope.launch { work() }
    }

    /** What another app shared, until a chat is chosen for it. In memory only. */
    var shared by mutableStateOf<Shared?>(null)
        private set

    /** Asks which chat [content] is for. Nothing is sent before the user taps Send there. */
    fun share(content: Shared) {
        shared = content
        update(listOf(Screen.Conversations, Screen.ShareTo))
    }

    /** Puts what was shared into the message box of [target]. */
    fun shareInto(target: Screen, id: ConversationId, addText: SharedText, attach: (List<Uri>) -> Unit) {
        val content = shared ?: return
        val composer = composer(id)
        content.text?.let { edit(id, sharedText(composer.text, it, addText), composer.replyTo, composer.replySender) }
        update(listOf(Screen.Conversations, target))
        shared = null
        if (content.files.isNotEmpty()) attach(content.files)
    }

    /** Decoded pictures of the chat, so that scrolling does not decode them again. */
    val photos = PictureCache { engine.storedPhoto(it) }
    /** A picture that a notification asked for, until its chat has opened it. */
    var openPicture by mutableStateOf<Pair<MessageId, Direction>?>(null)

    init {
        large?.let { all ->
            viewModelScope.launch { all.finished.collect { photos.forget(it) } }
            viewModelScope.launch { all.notices.collect { message = it } }
        }
    }

    val videos = LoadCache<PhotoKey, VideoPreview>(24) { key ->
        engine.file(key.conversation, key.message, key.direction)?.let { readVideoPreview(it) }
    }
    val screen get() = stack.last()

    private val composers = mutableMapOf<ConversationId, Composer>()
    private val pairings = mutableStateMapOf<SessionId, PairingUiState>()

    /** Unfinished or just finished pairings, offered again under New contact. */
    var openPairings by mutableStateOf(
        saved.get<ArrayList<String>>(OPEN).orEmpty().map { SessionId(UUID.fromString(it)) },
    )
        private set

    fun navigate(target: Screen) = update(stack + target)
    fun back() {
        if (screen == Screen.ShareTo) shared = null
        if (stack.size > 1) update(stack.dropLast(1))
    }
    fun replace(target: Screen) = update(stack.dropLast(1) + target)
    fun home() = update(listOf(Screen.Conversations))

    private fun update(next: List<Screen>) {
        stack = next
        saved[STACK] = ArrayList(next.map(::encode))
    }

    private fun setOpen(next: List<SessionId>) {
        openPairings = next
        saved[OPEN] = ArrayList(next.map { it.value.toString() })
    }

    private fun remember(session: SessionId) = setOpen(openPairings - session + session)

    private fun forget(session: SessionId) = setOpen(openPairings - session)

    /** The clock went backwards and the user is asked to confirm the time. */
    var askClock by mutableStateOf(false)

    fun report(error: ChatError, invalid: String? = null) {
        if (error.code == ErrorCode.ClockChanged) {
            askClock = true
            return
        }
        message = invalid.takeIf { error.code == ErrorCode.Invalid } ?: errorText(error)
    }

    /** Told the clips a deletion removed, by the beginning of their keys. */
    var onDeleted: (String) -> Unit = {}

    fun <T> submit(command: Command<T>, onAccepted: (T) -> Unit = {}) {
        viewModelScope.launch {
            val deletes = deletedClips(command) { contact ->
                engine.conversations.value.find { it.contact == contact }?.id
            }
            when (val result = engine.submit(command)) {
                is Admission.Accepted -> {
                    deletes?.let { gone ->
                        // Recordings that wait in the box of a deleted chat go with it.
                        attachments.toMap().forEach { (id, items) ->
                            if ("${id.value}/".startsWith(gone)) setAttachments(id, items.filter { it.voice == null })
                        }
                        onDeleted(gone)
                    }
                    onAccepted(result.value)
                }
                is Admission.Rejected -> report(result.error)
            }
        }
    }

    fun submitHandling(command: Command<Unit>, onRejected: (ChatError) -> Unit) {
        viewModelScope.launch {
            val result = engine.submit(command)
            if (result is Admission.Rejected) onRejected(result.error)
        }
    }

    /** Calls [finished] once the engine has answered, whatever it said. */
    fun submitThen(command: Command<Unit>, finished: () -> Unit) {
        viewModelScope.launch {
            try {
                val result = engine.submit(command)
                if (result is Admission.Rejected) report(result.error)
            } finally {
                finished()
            }
        }
    }

    /** Read marking is best effort; a refusal is not something the user can act on. */
    fun markShown(conversation: ConversationId, shown: Set<MessageId>, token: ForegroundToken, orders: Set<Long>) {
        viewModelScope.launch { engine.submit(Command.MarkShown(conversation, shown, token, orders)) }
    }

    fun composer(id: ConversationId): Composer = composers.getOrPut(id) {
        val draft = engine.conversations.value.find { it.id == id }?.draft
            ?: engine.groups.value.find { it.conversation == id }?.draft
        Composer(draft?.text.orEmpty(), draft?.replyTo, draft?.replySender)
    }

    fun edit(id: ConversationId, text: String, replyTo: MessageId?, replySender: String? = null) {
        val composer = composer(id)
        composer.text = text
        composer.replyTo = replyTo
        composer.replySender = replySender.takeIf { replyTo != null }
        val draft = if (text.isEmpty() && replyTo == null) null else Draft(text, replyTo, composer.replySender)
        viewModelScope.launch { engine.submit(Command.SaveDraft(id, draft)) }
    }

    /** [mobileData] records that the user agreed to send an attachment over mobile data. */
    fun send(id: ConversationId, mobileData: Boolean = false) {
        val composer = composer(id)
        if (composer.inFlight) return
        attachments[id]?.let { return sendWithAttachments(id, composer, it, mobileData) }
        if (composer.text.isBlank()) return
        val action = composer.pending
            ?.takeIf {
                it.text == composer.text && it.replyTo == composer.replyTo && it.replySender == composer.replySender
            }
            ?: SendText(UUID.randomUUID(), id, composer.text, composer.replyTo, composer.replySender)
        composer.pending = action
        composer.inFlight = true
        viewModelScope.launch {
            try {
                when (val result = engine.send(action)) {
                    is Admission.Accepted -> {
                        composer.pending = null
                        // Keep whatever was typed while the send was in flight.
                        val rest = composer.text.removePrefix(action.text)
                        val reply = composer.replyTo
                            .takeIf { it != action.replyTo || composer.replySender != action.replySender }
                        edit(id, rest, reply, composer.replySender)
                    }
                    // The draft stays for correction or a later attempt.
                    is Admission.Rejected -> report(result.error)
                }
            } finally {
                composer.inFlight = false
            }
        }
    }

    /**
     * The text, if any, is its own message before the first file; the engine queues both or neither.
     * What could not be queued stays in the message box.
     */
    private fun sendWithAttachments(
        id: ConversationId, composer: Composer, items: List<PendingAttachment>, mobileData: Boolean,
    ) {
        if (items.any { !it.ready }) return
        val text = composer.text
        val replyTo = composer.replyTo
        val replySender = composer.replySender
        if (text.isBlank() && replyTo != null) {
            message = "A photo or file alone cannot be a reply. Add some text, or cancel the reply."
            return
        }
        var caption = text.takeIf { it.isNotBlank() }?.let { SendText(UUID.randomUUID(), id, it, replyTo, replySender) }
        composer.inFlight = true
        viewModelScope.launch {
            try {
                for (item in items) {
                    // Taken out while the ones before it were queued.
                    if (!isAttached(id, item.id)) continue
                    val action = SendFile(
                        item.id, id, item.name, item.mediaType, item.bytes ?: ByteArray(0), caption, item.source, mobileData,
                    )
                    when (val result = engine.sendFile(action)) {
                        is Admission.Accepted -> {
                            removeAttachment(id, item.id)
                            if (caption != null) {
                                edit(
                                    id, composer.text.removePrefix(text),
                                    composer.replyTo.takeIf { it != replyTo || composer.replySender != replySender },
                                    composer.replySender,
                                )
                            }
                            caption = null
                        }
                        is Admission.Rejected -> return@launch reportFile(result.error)
                    }
                }
            } finally {
                composer.inFlight = false
            }
        }
    }

    /** Null when no file can be sent; the reason is reported. */
    suspend fun fileAllowance(id: ConversationId, name: String, mediaType: String): FileAllowance? =
        when (val result = engine.fileAllowance(id, name, mediaType)) {
            is Admission.Accepted -> result.value
            is Admission.Rejected -> {
                reportFile(result.error)
                null
            }
        }

    private fun reportFile(error: ChatError) {
        message = fileErrorText(error.code) ?: errorText(error)
    }

    fun createGroup(request: UUID, members: List<ContactId>, name: String?, finished: () -> Unit) {
        viewModelScope.launch {
            when (val result = engine.submit(Command.CreateGroup(request, members, name))) {
                is Admission.Accepted -> replace(Screen.Group(result.value))
                is Admission.Rejected -> message = groupErrorText(result.error)
            }
            finished()
        }
    }

    fun pairingState(id: SessionId) = pairings.getOrPut(id) { PairingUiState() }

    /** True while an invitation is being made, which can take some seconds. */
    var startingPairing by mutableStateOf(false)
        private set

    fun startPairing(mode: PairingMode) {
        if (startingPairing) return
        startingPairing = true
        viewModelScope.launch {
            try {
                makeInvitation(mode)
            } finally {
                startingPairing = false
            }
        }
    }

    private suspend fun makeInvitation(mode: PairingMode) {
        // Only one invitation is left outstanding by this UI.
        (openPairings + engine.pendingPairings.value).distinct().forEach { old ->
            val view = (engine.pairing(old).first { it !is Load.Loading } as? Load.Data)?.value
            if (view != null && outstandingInvitation(view) &&
                engine.submit(Command.CancelPairing(old)) is Admission.Accepted
            ) {
                forget(old)
            }
        }
        when (val result = engine.submit(Command.StartPairing(mode))) {
            is Admission.Accepted -> {
                remember(result.value)
                navigate(Screen.Pairing(result.value))
            }
            is Admission.Rejected -> report(result.error)
        }
    }

    fun resumePairing(id: SessionId) = submit(Command.ResumePairing(id)) { navigate(Screen.Pairing(id)) }

    fun export(id: SessionId) {
        val state = pairingState(id)
        viewModelScope.launch { exported(state, engine.exportPairing(id)) }
    }

    private fun exported(state: PairingUiState, result: Admission<PairingBytes>) {
        when (result) {
            is Admission.Accepted -> {
                state.exported = result.value
                state.exportError = null
            }
            is Admission.Rejected -> state.exportError = result.error
        }
    }

    /** Import never establishes trust; it only opens the review. */
    fun import(bytes: ByteArray, source: PairingSource) {
        if (bytes.size !in 1..MAX_ARTIFACT_BYTES) {
            message = "That is not pairing data, or it is too large."
            return
        }
        viewModelScope.launch {
            when (val result = engine.importPairing(PairingBytes(bytes), source)) {
                is Admission.Accepted -> {
                    val state = pairingState(result.value)
                    remember(result.value)
                    state.dismissedReview = null
                    if (screen != Screen.Pairing(result.value)) navigate(Screen.Pairing(result.value))
                }
                is Admission.Rejected -> report(
                    result.error,
                    invalid = "That is not ARQS Chat pairing data, or part of it is missing. Copy or scan the " +
                        "whole code and try again.",
                )
            }
        }
    }

    private val announced = mutableSetOf<SessionId>()

    /** Says so once, and leaves a pairing screen that was still waiting. */
    fun pairingSucceeded(sessions: List<SessionId>) {
        val fresh = sessions.filter { announced.add(it) }
        if (fresh.isEmpty()) return
        message = "Pairing successful"
        if (fresh.any { screen == Screen.Pairing(it) }) home()
        fresh.forEach {
            pairings.remove(it)
            forget(it)
            submit(Command.AcknowledgePairing(it))
        }
    }

    /** Says so once, unless the screen that shows it is open. */
    fun linksFixed(fixes: List<LinkFix>) {
        for (fix in fixes) {
            if (fix.result != LinkFixResult.Fixed || screen == Screen.FixLink(fix.contact)) continue
            message = "Link fixed"
            submit(Command.AcknowledgeLinkFix(fix.contact))
        }
    }

    fun approve(view: PairingView, replace: ContactId? = null, replaceIncomplete: String? = null) {
        val state = pairingState(view.id)
        if (state.busy) return
        state.busy = true
        viewModelScope.launch {
            try {
                val result = approveAndContinue(
                    engine, viewModelScope, view, replace,
                    onResponse = { exported(state, it) },
                    onRouteResult = { if (it is Admission.Rejected) report(it.error) },
                    replaceIncomplete = replaceIncomplete,
                )
                state.replacement = null
                if (result is Admission.Rejected) {
                    if (result.error.code == ErrorCode.ReplacementRequired && replace == null) {
                        state.replacement = contactsWith(view.fingerprint)
                    } else {
                        report(result.error)
                    }
                }
            } finally {
                state.busy = false
            }
        }
    }

    fun retryRoute(id: SessionId) = submit(Command.RetryPairingRoute(id))

    /** Inviter-side dismissal: deliberately no engine call, so the invitation stays valid. */
    fun dismissReview(view: PairingView) {
        val state = pairingState(view.id)
        state.dismissedReview = view.review
    }

    fun cancelPairing(id: SessionId) = submit(Command.CancelPairing(id)) { finishPairing(id) }

    fun finishPairing(id: SessionId) {
        pairings.remove(id)
        forget(id)
        back()
    }

    /** Takes an ended pairing off the lists. */
    fun drop(id: SessionId) {
        pairings.remove(id)
        forget(id)
    }

    /** After the time ran out: the side that invited makes a new invitation, the other scans one. */
    fun startAgain(view: PairingView) {
        finishPairing(view.id)
        if (view.role == PairingRole.Initiator) startPairing(view.mode)
        else if (screen != Screen.NewChat) navigate(Screen.NewChat)
    }

    fun closePairing(id: SessionId) {
        submit(Command.ClosePairing(id))
        back()
    }

    /** Contacts already holding this exact verified fingerprint; no other contact is ever a replacement target. */
    suspend fun contactsWith(fingerprint: String?): List<ContactView> {
        if (fingerprint == null) return emptyList()
        return engine.conversations.value.mapNotNull { summary ->
            (engine.contact(summary.contact).first { it !is Load.Loading } as? Load.Data)?.value
        }.filter { it.fingerprint == fingerprint }
    }

    companion object {
        private const val STACK = "stack"
        private const val OPEN = "openPairings"
        const val MAX_ARTIFACT_BYTES = 16_384
    }
}
