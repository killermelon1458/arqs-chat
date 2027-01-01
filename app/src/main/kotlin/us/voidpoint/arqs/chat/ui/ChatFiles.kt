package us.voidpoint.arqs.chat.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import us.voidpoint.arqs.chat.PictureService
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import us.voidpoint.arqs.chat.ui.logic.Clip
import us.voidpoint.arqs.chat.Playback
import us.voidpoint.arqs.chat.contract.Command
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.contract.DownloadLimits
import us.voidpoint.arqs.chat.contract.Message
import us.voidpoint.arqs.chat.contract.RecipientDelivery
import us.voidpoint.arqs.chat.ui.logic.CopyAction
import us.voidpoint.arqs.chat.ui.logic.asksForMobileData
import us.voidpoint.arqs.chat.ui.logic.canCancelFile
import us.voidpoint.arqs.chat.ui.logic.canPlay
import us.voidpoint.arqs.chat.ui.logic.canPlayAudio
import us.voidpoint.arqs.chat.ui.logic.cancelFileAlreadyAcceptedNotice
import us.voidpoint.arqs.chat.ui.logic.cancelLabel
import us.voidpoint.arqs.chat.ui.logic.formatSize
import us.voidpoint.arqs.chat.ui.logic.messageKey

/** Nothing smaller can be a very large picture. */
private const val SMALL = 1_000_000L

private class MobileAsk(val question: String, val useMobile: () -> Unit, val wait: () -> Unit)

/** The files of one chat, direct or group: what can be done with them, and the questions about it. */
internal class ChatFiles(
    private val model: AppViewModel,
    private val id: ConversationId,
    private val limits: DownloadLimits,
    private val metered: () -> Boolean,
    val attach: Attachers,
    val save: (Message) -> Unit,
    val open: (Message, () -> Unit) -> Unit,
    viewing: MutableState<String?>,
) {
    private val mobile = mutableStateOf<MobileAsk?>(null)
    private val cancelling = mutableStateOf<Message?>(null)
    private val viewing = viewing

    fun view(message: Message) { viewing.value = messageKey(message) }
    fun cancel(message: Message) { cancelling.value = message }
    fun pause(message: Message) = model.submit(Command.PauseFile(id, message.id))
    fun resume(message: Message) = model.submit(Command.ResumeFile(id, message.id))
    fun useMobileData(message: Message) = model.submit(Command.UseMobileData(id, message.id))

    /** Sends what waits in the message box, to so many [people]; asks first when that is much mobile data. */
    fun send(waiting: List<PendingAttachment>, people: Int = 1) {
        val asking = waiting.filter { asksForMobileData(metered(), it.size, limits) }
        if (asking.isEmpty()) return model.send(id)
        val size = asking.sumOf { it.size }
        // Sent without the agreement, it is held until Wi-Fi by itself.
        mobile.value = MobileAsk(
            if (people < 2) "Send ${formatSize(size)} on mobile data?"
            else "Send ${formatSize(size)} to each of $people people on mobile data? That is ${formatSize(size * people)} in all.",
            { model.send(id, mobileData = true) },
            { model.send(id) },
        )
    }

    fun download(message: Message) {
        val size = message.attachment?.size ?: 0
        if (!asksForMobileData(metered(), size, limits)) return model.submit(Command.DownloadFile(id, message.id))
        mobile.value = MobileAsk(
            "Download ${formatSize(size)} on mobile data?",
            {
                model.submit(Command.UseMobileData(id, message.id))
                model.submit(Command.DownloadFile(id, message.id))
            },
            { model.submit(Command.WaitForWifi(id, message.id)) },
        )
    }

    /** One member's copy of an own file in a group. */
    fun copy(message: Message, action: CopyAction, one: RecipientDelivery) = model.submit(
        when (action) {
            CopyAction.Pause -> Command.PauseFile(id, message.id, one.member)
            CopyAction.Resume -> Command.ResumeFile(id, message.id, one.member)
            CopyAction.Cancel -> Command.CancelFile(id, message.id, one.member)
        },
    )

    /** The player of an audio file; [title] is told in the notification. */
    fun audio(message: Message, title: String): (@Composable () -> Unit)? {
        val file = message.attachment?.takeIf { canPlayAudio(message) } ?: return null
        val clip = Clip(id, message.id, message.direction, message.order, file.name, title, video = false)
        return { AudioPlayer(model, clip) }
    }

    /** What can be done with a very large picture; null for all others. */
    @Composable
    fun large(message: Message): LargeSlot? {
        val all = model.large ?: return null
        val attachment = message.attachment ?: return null
        if (!attachment.available || attachment.size < SMALL || canPlay(message)) return null
        val key = PhotoKey(id, message.id, message.direction)
        LaunchedEffect(key) { all.look(key) }
        val state by remember(key) { all.states.map { it[key] }.distinctUntilChanged() }.collectAsState(all.states.value[key])
        return state?.let { LargeSlot(it, { all.prepare(key) }, { all.cancel(key) }, { all.free(key) }) }
    }

    /** Opens a picture that a notification asked for, or that was made ready while the user waited here. */
    @Composable
    private fun OpenReady(messages: List<Message>) {
        val now by rememberUpdatedState(messages)
        val wanted = model.openPicture
        LaunchedEffect(wanted, messages) {
            val found = messages.find { it.id == wanted?.first && it.direction == wanted.second } ?: return@LaunchedEffect
            model.openPicture = null
            view(found)
        }
        val context = LocalContext.current
        val owner = LocalLifecycleOwner.current
        val all = model.large ?: return
        LaunchedEffect(all) {
            all.finished.collect { key ->
                val message = now.find { it.id == key.message && it.direction == key.direction }
                val waiting = owner.lifecycle.currentState == Lifecycle.State.RESUMED && viewing.value == null && model.composer(id).text.isEmpty()
                if (key.conversation == id && message != null && waiting) view(message)
            }
        }
        if (viewing.value != null) LaunchedEffect(Unit) { PictureService.clearReady(context.applicationContext) }
    }

    /** The open photo or video, and the questions that wait for an answer. */
    @Composable
    fun Windows(messages: List<Message>, onReply: (Message) -> Unit, onInfo: (Message) -> Unit, onDelete: (Message) -> Unit) {
        OpenReady(messages)
        mobile.value?.let { ask ->
            MobileDataDialog(
                ask.question, { ask.useMobile(); mobile.value = null }, { ask.wait(); mobile.value = null },
                { mobile.value = null },
            )
        }
        messages.find { messageKey(it) == viewing.value }?.let { message ->
            val actions = PhotoActions(
                onReply = { viewing.value = null; onReply(message) },
                onSave = { save(message) },
                onInfo = { onInfo(message) },
                onDelete = { onDelete(message) },
                onOpenElsewhere = { open(message) {} },
            )
            if (canPlay(message)) VideoViewer(model, id, message, actions) { viewing.value = null }
            else PhotoViewer(model, id, message, actions, { viewing.value = null }, large(message))
        }
        cancelling.value?.let { chosen ->
            val decline = cancelLabel(chosen) == "Decline"
            Confirm(
                if (decline) "Decline this file?" else "Cancel this transfer?",
                if (chosen.deliveries.isNotEmpty()) {
                    "This ends the transfer to everyone who does not have the file yet, and cannot be undone. " +
                        "Message info can end it for one person."
                } else {
                    "This ends the transfer for both of you and cannot be undone. A partly received file is deleted."
                },
                if (decline) "Decline" else "Cancel transfer",
                {
                    // It may have finished while the question was open.
                    val now = messages.find { messageKey(it) == messageKey(chosen) } ?: chosen
                    if (!canCancelFile(now)) {
                        model.message = "The transfer had already ended."
                    } else {
                        cancelFileAlreadyAcceptedNotice(now)?.let { model.message = it }
                        model.submit(Command.CancelFile(id, chosen.id))
                    }
                },
                { cancelling.value = null },
                dismiss = "Keep",
            )
        }
    }
}

@Composable
internal fun rememberChatFiles(model: AppViewModel, id: ConversationId, limits: DownloadLimits): ChatFiles {
    val context = LocalContext.current
    val app = context.applicationContext
    val playback = remember(context) { Playback.of(context) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(id) {
        // Leaving the chat leaves its audio player; an activity that is destroyed does not.
        onDispose { if (owner.lifecycle.currentState != Lifecycle.State.DESTROYED) playback.left(id) }
    }
    val attach = rememberAttachers(model, id)
    val save = rememberFileSaver(model, id)
    val open = rememberFileOpening(model, id)
    val viewing = rememberSaveable { mutableStateOf<String?>(null) }
    return remember(model, id, limits) { ChatFiles(model, id, limits, { metered(app) }, attach, save, open, viewing) }
}
