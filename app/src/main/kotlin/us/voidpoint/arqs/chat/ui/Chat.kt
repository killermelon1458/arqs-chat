package us.voidpoint.arqs.chat.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import us.voidpoint.arqs.chat.ui.logic.formatSize
import us.voidpoint.arqs.chat.ui.logic.asksForMobileData
import android.net.ConnectivityManager
import android.content.Context
import androidx.compose.runtime.LaunchedEffect
import us.voidpoint.arqs.chat.Playback
import us.voidpoint.arqs.chat.TransferService
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.UUID
import kotlinx.coroutines.launch
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

@Composable
fun ChatScreen(model: AppViewModel, screen: Screen.Chat) {
    val appContext = LocalContext.current.applicationContext
    LaunchedEffect(screen.id) { TransferService.clearEnded(appContext, screen.id.value.toString()) }
    var pages by rememberSaveable { mutableIntStateOf(1) }
    val history by remember(screen.id, pages) { pagedHistory(model.engine, screen.id, pages) }
        .collectAsStateWithLifecycle(History())
    // A page change restarts the flow; keep showing what was loaded so the scroll position survives.
    var shown by remember { mutableStateOf(History()) }
    if (!history.loading) shown = history
    val contact by remember(screen.contact) { model.engine.contact(screen.contact) }
        .collectAsStateWithLifecycle(Load.Loading)
    val conversations by model.engine.conversations.collectAsStateWithLifecycle()
    val diagnostics by model.engine.diagnostics.collectAsStateWithLifecycle()
    val installation by model.engine.installation.collectAsStateWithLifecycle()
    val summary = conversations.find { it.id == screen.id }
    val view = (contact as? Load.Data)?.value
    val composer = model.composer(screen.id)
    val attach = rememberAttachers(model, screen.id)
    val limits = diagnostics.chatDownloads[screen.id] ?: diagnostics.downloads
    var mobile by remember { mutableStateOf<MobileAsk?>(null) }
    mobile?.let { ask ->
        MobileDataDialog(
            ask.question, { ask.useMobile(); mobile = null }, { ask.wait(); mobile = null }, { mobile = null },
        )
    }
    val save = rememberFileSaver(model, screen.id)
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var delete by remember { mutableStateOf<Message?>(null) }
    var cancelling by remember { mutableStateOf<Message?>(null) }
    var resending by remember { mutableStateOf<Message?>(null) }
    var menu by remember { mutableStateOf(false) }
    // The message whose menu is open and where its bubble was.
    var held by remember { mutableStateOf<Pair<String, IntRect>?>(null) }
    var info by remember { mutableStateOf<String?>(null) }
    var viewing by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedText = remember { mutableStateOf<MessageId?>(null) }
    val context = LocalContext.current
    // Saved as a string so that a finished jump is not repeated after rotation.
    var jumpTo by rememberSaveable { mutableStateOf(screen.target?.let { jump(it, screen.targetOrder) }) }
    var highlighted by rememberSaveable { mutableStateOf<String?>(null) }

    // Jump to a search hit or reply target, loading older pages until it appears.
    LaunchedEffect(jumpTo, shown) {
        val wanted = jumpTo ?: return@LaunchedEffect
        val index = shown.messages.indexOfFirst { isJumpTarget(it, wanted) }
        when {
            index >= 0 -> {
                list.scrollToItem(index)
                highlighted = shown.messages[index].order.toString()
                jumpTo = null
            }
            shown.loading -> Unit
            shown.older -> pages++
            else -> {
                model.message = "The original message is not available."
                jumpTo = null
            }
        }
    }
    val playback = remember(context) { Playback.of(context) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(screen.id) {
        // Leaving the chat leaves its audio player; an activity that is destroyed does not.
        onDispose { if (owner.lifecycle.currentState != Lifecycle.State.DESTROYED) playback.left(screen.id) }
    }
    FollowNewest(list, shown.messages)
    MarkVisible(model, screen.id, list, shown.messages)

    val openFile = rememberFileOpening(model, screen.id)
    val gate = if (view == null) SendGate(false, null) else sendGate(view.trust, view.route, view.blocked)
    val title = summary?.title ?: view?.nickname ?: view?.peerName ?: "Chat"
    Scaffold(
        modifier = if (held != null) Modifier.blur(12.dp) else Modifier,
        topBar = {
            @OptIn(ExperimentalMaterial3Api::class)
            TopAppBar(
                title = {
                    Row(
                        Modifier.fillMaxWidth().clickable(onClickLabel = "Contact details") {
                            model.navigate(Screen.Contact(screen.contact))
                        }.heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Avatar(summary?.avatar ?: view?.avatar, title, 32)
                        Spacer(Modifier.width(8.dp))
                        Text(title, maxLines = 1)
                    }
                },
                navigationIcon = { BackButton(model::back) },
                actions = {
                    IconButton(onClick = { menu = true }, Modifier.size(48.dp)) { Icon(Icons.Default.MoreVert, "Chat options") }
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem({ Label("Contact details") }, {
                            menu = false
                            model.navigate(Screen.Contact(screen.contact))
                        })
                    }
                },
            )
        },
        bottomBar = {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding()) {
                gate.reason?.let { reason ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(reason, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                        val fix = gate.help == RouteHelp.FixLink
                        TextButton(onClick = {
                            model.navigate(if (fix) Screen.FixLink(screen.contact) else Screen.Contact(screen.contact))
                        }) {
                            Label(if (fix) "Fix link" else if (gate.help == RouteHelp.Unblock) "Unblock" else "Details")
                        }
                    }
                }
                val replyTo = composer.replyTo
                val acceptsFiles = summary?.acceptsFiles == true
                val original = replyTo?.let { id -> shown.messages.find { it.id == id } }
                val pending = model.attachments[screen.id].orEmpty()
                ComposerBar(
                    text = composer.text,
                    reply = replyTo?.let { original?.text ?: "Original message" },
                    replyThumbnail = original?.let { rememberPhoto(model, screen.id, it) },
                    canSend = if (pending.isEmpty()) canSend(gate, composer.text, composer.inFlight)
                    else gate.live && acceptsFiles && !composer.inFlight && pending.all { it.ready },
                    onText = { model.edit(screen.id, it, composer.replyTo) },
                    onCancelReply = { model.edit(screen.id, composer.text, null) },
                    onSend = {
                        val asking = pending.filter { asksForMobileData(metered(appContext), it.size, limits) }
                        if (asking.isNotEmpty()) {
                            // Sent without the agreement, it is held until Wi-Fi by itself.
                            mobile = MobileAsk(
                                "Send ${formatSize(asking.sumOf { it.size })} on mobile data?",
                                { model.send(screen.id, mobileData = true) },
                                { model.send(screen.id) },
                            )
                        } else {
                            model.send(screen.id)
                        }
                    },
                    canAttach = gate.live && acceptsFiles,
                    onAttachPhoto = attach.photo,
                    onAttachFile = attach.file,
                    attachDisabledButTappable = attachDisabledButTappable(gate.live, acceptsFiles),
                    onAttachUnavailable = {
                        model.message = "This person cannot receive files yet. Their app may need an update."
                    },
                    waiting = pending,
                    onRemove = { model.removeAttachment(screen.id, it) },
                    voice = rememberVoice(model, screen.id),
                )
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            Column(Modifier.fillMaxSize()) {
                OfflineBanner(installation.enrollment)
                ConnectionNotice(model)
                history.error?.let { Text(errorText(it), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
                if (shown.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (!shown.loading && shown.messages.isEmpty()) Text("No messages yet.", Modifier.padding(16.dp))
                // Composed only once loaded, so that an empty list cannot discard the restored scroll position.
                CompositionLocalProvider(LocalSelectedText provides selectedText) {
                    if (!shown.loading) LazyColumn(
                        Modifier.fillMaxSize().testTag("history"), state = list, reverseLayout = true,
                    ) {
                        itemsIndexed(shown.messages, key = { _, it -> messageKey(it) }) { index, message ->
                            val older = shown.messages.getOrNull(index + 1)
                            Column {
                                if (startsDay(older?.timestamp, message.timestamp)) DaySeparator(message.timestamp)
                                val outgoing = message.direction == Direction.Outgoing
                                val key = messageKey(message)
                                MessageBubble(
                                    message,
                                    picture = pictureSlot(shown.messages, index, installation.avatar != null),
                                    avatar = if (outgoing) installation.avatar else summary?.avatar ?: view?.avatar,
                                    name = if (outgoing) installation.displayName.orEmpty() else title,
                                    highlighted = highlighted == message.order.toString(),
                                    sendAllowed = gate.live,
                                    onRetry = { model.submit(Command.RetryMessage(screen.id, message.id)) },
                                    onRepair = { model.navigate(if (gate.help == RouteHelp.FixLink) Screen.FixLink(screen.contact) else Screen.Contact(screen.contact)) },
                                    onJump = { jumpTo = it.value.toString() },
                                    onMenu = { held = key to it },
                                    onRemoveReaction = {
                                        model.submit(Command.React(screen.id, message.id, message.order, null))
                                    },
                                    photo = rememberPhoto(model, screen.id, message),
                                    video = rememberVideo(model, screen.id, message),
                                    audio = if (!canPlayAudio(message)) null else message.attachment?.let { file ->
                                        val clip = Clip(
                                            screen.id, message.id, message.direction, message.order,
                                            file.name, title, video = false,
                                        )
                                        val player: @Composable () -> Unit = { AudioPlayer(model, clip) }
                                        player
                                    },
                                    quoted = quotedPhoto(model, screen.id, shown.messages, message),
                                    onOpenPhoto = { viewing = key },
                                    onOpenFile = { menu -> openFile(message, menu) },
                                    onDownload = {
                                        val size = message.attachment?.size ?: 0
                                        if (asksForMobileData(metered(appContext), size, limits)) {
                                            mobile = MobileAsk(
                                                "Download ${formatSize(size)} on mobile data?",
                                                {
                                                    model.submit(Command.UseMobileData(screen.id, message.id))
                                                    model.submit(Command.DownloadFile(screen.id, message.id))
                                                },
                                                { model.submit(Command.WaitForWifi(screen.id, message.id)) },
                                            )
                                        } else {
                                            model.submit(Command.DownloadFile(screen.id, message.id))
                                        }
                                    },
                                    onUseMobileData = { model.submit(Command.UseMobileData(screen.id, message.id)) },
                                    onPause = { model.submit(Command.PauseFile(screen.id, message.id)) },
                                    onResume = { model.submit(Command.ResumeFile(screen.id, message.id)) },
                                    onCancel = { cancelling = message },
                                    onSendAgain = { model.submit(Command.RetryMessage(screen.id, message.id)) },
                                    reconnecting = diagnostics.reconnecting || diagnostics.connection != null,
                                )
                            }
                        }
                        if (shown.older) item { TextButton(onClick = { pages++ }) { Label("Load older messages") } }
                    }
                }
            }
            val reviewing by remember { derivedStateOf { list.firstVisibleItemIndex > 1 } }
            if (reviewing) {
                val unread = summary?.unread ?: 0
                ExtendedFloatingActionButton(
                    onClick = { scope.launch { list.animateScrollToItem(0) } },
                    Modifier.align(Alignment.BottomEnd).padding(16.dp),
                ) { Label(if (unread > 0) "Newest ($unread unread)" else "Newest") }
            }
        }
    }
    fun find(key: String?) = shown.messages.find { messageKey(it) == key }
    val reactionRow = rememberReactionRow(model, screen.id, summary?.canReact == true && gate.live)
    held?.let { (key, anchor) ->
        val message = find(key) ?: return@let
        val outgoing = message.direction == Direction.Outgoing
        MessageMenu(
            anchor, outgoing,
            messageActions(
                message, gate.live,
                onReply = { model.edit(screen.id, composer.text, message.id) },
                onCopy = { copyText(context, "Message", message.text) },
                onCopyName = { message.attachment?.let { copyText(context, "File name", it.name) } },
                onSave = { save(message) },
                onInfo = { info = key },
                onRetry = { model.submit(Command.RetryMessage(screen.id, message.id)) },
                onResend = { resending = message },
                onCancelSending = { cancelling = message },
                onDelete = { delete = message },
            ),
            { held = null },
            reactionRow(message) { held = null },
        ) {
            BubbleBody(
                message, false, rememberPhoto(model, screen.id, message),
                quotedPhoto(model, screen.id, shown.messages, message), {}, null, {},
                video = rememberVideo(model, screen.id, message),
            )
        }
    }
    find(info)?.let { MessageInfoDialog(it) { info = null } }
    find(viewing)?.let { message ->
        val viewer: @Composable (AppViewModel, ConversationId, Message, PhotoActions, () -> Unit) -> Unit =
            if (canPlay(message)) { m, c, shownMessage, actions, close -> VideoViewer(m, c, shownMessage, actions, close) }
            else { m, c, shownMessage, actions, close -> PhotoViewer(m, c, shownMessage, actions, close) }
        viewer(
            model, screen.id, message,
            PhotoActions(
                onReply = { viewing = null; model.edit(screen.id, composer.text, message.id) },
                onSave = { save(message) },
                onInfo = { info = messageKey(message) },
                onDelete = { delete = message },
            ),
        ) { viewing = null }
    }
    resending?.let { chosen ->
        Confirm(
            "Send this again?",
            "The server accepted this message, but the other device never confirmed it and it will not " +
                "arrive by itself now. It is sent as the same message, so it is normally not shown twice " +
                "if it did arrive.",
            "Send again",
            { model.submit(Command.RetryMessage(screen.id, chosen.id)) },
            { resending = null },
        )
    }
    cancelling?.let { chosen ->
        Confirm(
            if (cancelLabel(chosen) == "Decline") "Decline this file?" else "Cancel this transfer?",
            "This ends the transfer for both of you and cannot be undone. A partly received file is deleted.",
            if (cancelLabel(chosen) == "Decline") "Decline" else "Cancel transfer",
            {
                // It may have finished while the question was open.
                val now = shown.messages.find { messageKey(it) == messageKey(chosen) } ?: chosen
                if (!canCancelFile(now)) {
                    model.message = "The transfer had already ended."
                } else {
                    cancelFileAlreadyAcceptedNotice(now)?.let { model.message = it }
                    model.submit(Command.CancelFile(screen.id, chosen.id))
                }
            },
            { cancelling = null },
            dismiss = "Keep",
        )
    }
    delete?.let { chosen ->
        Confirm(
            "Delete message?", "This deletes only your copy on this device. It is not recalled from the other person.",
            "Delete", { model.submit(Command.ConfirmDelete(screen.id, chosen.id, chosen.order)) }, { delete = null },
        )
    }
}

@Composable
private fun quotedPhoto(model: AppViewModel, conversation: ConversationId, messages: List<Message>, message: Message): Quoted? {
    val target = message.reply?.let { reply -> messages.singleOrNull { it.id == reply.target } } ?: return null
    return rememberPhoto(model, conversation, target)?.let { Quoted(it) }
}

/** Follows new messages only while the user is already at the newest one. */
@Composable
internal fun FollowNewest(list: LazyListState, messages: List<Message>) {
    var previous by remember { mutableStateOf<String?>(null) }
    val newest = messages.firstOrNull()?.let(::messageKey)
    LaunchedEffect(newest) {
        val before = previous
        if (before != null && before != newest &&
            wasAtNewest(messages.map(::messageKey), before, list.firstVisibleItemIndex)
        ) list.animateScrollToItem(0)
        previous = newest
    }
}

/** Reports only incoming messages actually on screen while this screen is in the foreground. */
@Composable
internal fun MarkVisible(model: AppViewModel, conversation: ConversationId, list: LazyListState, messages: List<Message>) {
    var token by remember { mutableStateOf(ForegroundToken(UUID.randomUUID())) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { token = ForegroundToken(UUID.randomUUID()) }
    val state by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val visible by remember(messages) {
        derivedStateOf {
            val keys = list.layoutInfo.visibleItemsInfo.map { it.key }.toSet()
            // Whether a file has arrived is part of it: a file seen arriving is reported again once complete.
            messages.filter { it.direction == Direction.Incoming && messageKey(it) in keys }
                .map { Triple(it.id, it.order, it.attachment?.available) }.toSet()
        }
    }
    LaunchedEffect(visible, state, token) {
        if (state.isAtLeast(Lifecycle.State.RESUMED) && visible.isNotEmpty()) {
            model.markShown(conversation, visible.mapTo(HashSet()) { it.first }, token, visible.mapTo(HashSet()) { it.second })
        }
    }
}

/** A message to jump to, as saved: its ID, and its row when that is known. */
internal fun jump(id: MessageId, order: Long?) = "${id.value}" + (order?.let { "/$it" } ?: "")

internal fun isJumpTarget(message: Message, wanted: String): Boolean {
    val parts = wanted.split('/')
    return message.id.value.toString() == parts[0] && (parts.size < 2 || message.order.toString() == parts[1])
}

@Composable
internal fun DaySeparator(at: Instant) {
    Text(
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).format(at.atZone(ZoneId.systemDefault())),
        Modifier.fillMaxWidth().wrapContentWidth().padding(8.dp), style = MaterialTheme.typography.labelMedium,
    )
}

@Composable
fun DeliveryIcon(delivery: Delivery, described: Boolean = true) {
    val icon = when (delivery.mark) {
        DeliveryMark.Pending -> Icons.Default.Schedule
        DeliveryMark.Sent -> Icons.Default.Check
        DeliveryMark.Delivered, DeliveryMark.Read -> Icons.Default.DoneAll
        DeliveryMark.Failed -> Icons.Default.Error
        DeliveryMark.Unconfirmed -> Icons.Default.QuestionMark
    }
    val description = delivery.label.takeIf { described }
    if (delivery.mark == DeliveryMark.Read) {
        // A filled badge, so that read differs from delivered by shape as well as by color.
        val colors = readColors(MaterialTheme.colorScheme.surface.luminance() < .5f)
        Box(Modifier.background(colors.badge, CircleShape).padding(horizontal = 4.dp, vertical = 1.dp)) {
            Icon(icon, description, Modifier.size(20.dp), tint = colors.mark)
        }
        return
    }
    val tint = when (delivery.mark) {
        DeliveryMark.Failed -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    // Undescribed where the same words are visible beside it, so they are read once.
    Icon(icon, description, Modifier.size(22.dp), tint = tint)
}

@Composable
fun ComposerBar(
    text: String,
    reply: String?,
    canSend: Boolean,
    onText: (String) -> Unit,
    onCancelReply: () -> Unit,
    onSend: () -> Unit,
    canAttach: Boolean = false,
    onAttachPhoto: () -> Unit = {},
    onAttachFile: () -> Unit = {},
    /** The attach button looks disabled but still handles taps, to explain why. */
    attachDisabledButTappable: Boolean = false,
    onAttachUnavailable: () -> Unit = {},
    waiting: List<PendingAttachment> = emptyList(),
    onRemove: (UUID) -> Unit = {},
    replyThumbnail: ImageBitmap? = null,
    /** False where files cannot be sent at all, as in a group. */
    attachments: Boolean = true,
    /** Records voice messages; null where that is not offered. */
    voice: VoiceControls? = null,
) {
    Column(Modifier.fillMaxWidth().padding(8.dp)) {
        reply?.let {
            Row(verticalAlignment = Alignment.CenterVertically) {
                replyThumbnail?.let { thumbnail ->
                    Image(thumbnail, null, Modifier.padding(end = 8.dp).size(40.dp), contentScale = ContentScale.Crop)
                }
                val quoted = if (replyThumbnail != null) "photo" else it.take(80)
                Text("Replying to: $quoted", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                IconButton(onClick = onCancelReply, Modifier.size(48.dp)) { Icon(Icons.Default.Close, "Cancel reply") }
            }
        }
        if (voice?.since != null) RecordingBar(voice.since, voice.onStop, voice.onDiscard)
        else Row(verticalAlignment = Alignment.Bottom) {
            var choosing by remember { mutableStateOf(false) }
            if (attachments) Box {
                IconButton(
                    onClick = { if (attachDisabledButTappable) onAttachUnavailable() else choosing = true },
                    Modifier.size(56.dp).alpha(if (attachDisabledButTappable) 0.38f else 1f),
                    enabled = canAttach || attachDisabledButTappable,
                ) {
                    Icon(Icons.Default.AttachFile, "Attach a photo or file")
                }
                DropdownMenu(choosing, { choosing = false }) {
                    DropdownMenuItem({ Label("Photo") }, { choosing = false; onAttachPhoto() })
                    DropdownMenuItem({ Label("File") }, { choosing = false; onAttachFile() })
                }
            }
            Surface(
                Modifier.weight(1f), shape = MaterialTheme.shapes.large,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Column {
                    if (waiting.isNotEmpty()) {
                        // Scrolls, so that many of them leave room for the text and the chat.
                        Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
                            waiting.forEach { key(it.id) { AttachmentPreview(it) { onRemove(it.id) } } }
                        }
                        if (waiting.size > 1) {
                            Text(
                                "${waiting.size} files, ${formatSize(waiting.sumOf { it.size })}",
                                Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    TextField(
                        text, onText, Modifier.fillMaxWidth(), placeholder = { Label("Message") }, maxLines = 6,
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                        ),
                    )
                }
            }
            if (voice != null && canAttach && text.isEmpty() && waiting.isEmpty()) {
                IconButton(voice.onStart, Modifier.size(56.dp)) { Icon(Icons.Default.Mic, "Record a voice message") }
            } else {
                IconButton(onClick = onSend, Modifier.size(56.dp), enabled = canSend) {
                    Icon(Icons.AutoMirrored.Filled.Send, "Send")
                }
            }
        }
    }
}

@Composable
private fun AttachmentPreview(attachment: PendingAttachment, onRemove: () -> Unit) {
    val thumbnail by produceState<ImageBitmap?>(null, attachment.id, attachment.ready) {
        value = if (!attachment.photo) null else {
            val bytes = attachment.bytes ?: withContext(Dispatchers.IO) { runCatching { attachment.source?.readBytes() }.getOrNull() }
            bytes?.let { decodeImage(it, 256) }
        }
    }
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, top = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val picture = thumbnail
            Box(Modifier.weight(1f)) {
                when {
                    picture != null -> Image(
                        picture, "Photo to send", Modifier.height(96.dp).widthIn(max = 160.dp),
                        contentScale = ContentScale.Fit,
                    )
                    !attachment.ready && attachment.error == null ->
                        CircularProgressIndicator(Modifier.size(32.dp))
                    attachment.voice != null -> VoicePreview(attachment, attachment.voice)
                    else -> Text("${shortName(attachment.name)}, ${formatSize(attachment.size)}", maxLines = 3)
                }
            }
            IconButton(onClick = onRemove, Modifier.size(48.dp)) { 
                if (attachment.voice != null) Icon(Icons.Default.Delete, "Delete recording")
                else Icon(Icons.Default.Close, "Remove attachment")
             }
        }
        attachment.error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private class MobileAsk(val question: String, val useMobile: () -> Unit, val wait: () -> Unit)

@Composable
fun MobileDataDialog(question: String, onUseMobile: () -> Unit, onWait: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Use mobile data?") },
        text = { Text(question) },
        // One under another: the three do not fit beside each other on a narrow screen.
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(onClick = onUseMobile) { Label("Use mobile data") }
                TextButton(onClick = onWait) { Label("Wait for Wi-Fi") }
                TextButton(onClick = onCancel) { Label("Cancel") }
            }
        },
    )
}

private fun metered(context: Context): Boolean =
    context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true
