package us.voidpoint.arqs.chat.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
    var pages by rememberSaveable { mutableIntStateOf(1) }
    val history by remember(screen.id, pages) { pagedHistory(model.engine, screen.id, pages) }
        .collectAsStateWithLifecycle(History())
    // A page change restarts the flow; keep showing what was loaded so the scroll position survives.
    var shown by remember { mutableStateOf(History()) }
    if (!history.loading) shown = history
    val contact by remember(screen.contact) { model.engine.contact(screen.contact) }
        .collectAsStateWithLifecycle(Load.Loading)
    val conversations by model.engine.conversations.collectAsStateWithLifecycle()
    val installation by model.engine.installation.collectAsStateWithLifecycle()
    val summary = conversations.find { it.id == screen.id }
    val view = (contact as? Load.Data)?.value
    val composer = model.composer(screen.id)
    val attach = rememberFileAttacher(model, screen.id)
    val save = rememberFileSaver(model, screen.id)
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var delete by remember { mutableStateOf<MessageId?>(null) }
    var menu by remember { mutableStateOf(false) }
    // Saved as a string so that a finished jump is not repeated after rotation.
    var jumpTo by rememberSaveable { mutableStateOf(screen.target?.value?.toString()) }
    var highlighted by rememberSaveable { mutableStateOf<String?>(null) }

    // Jump to a search hit or reply target, loading older pages until it appears.
    LaunchedEffect(jumpTo, shown) {
        val target = jumpTo?.let { MessageId(UUID.fromString(it)) } ?: return@LaunchedEffect
        val index = shown.messages.indexOfFirst { it.id == target }
        when {
            index >= 0 -> {
                list.scrollToItem(index)
                highlighted = target.value.toString()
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
    FollowNewest(list, shown.messages)
    MarkVisible(model, screen.id, list, shown.messages)

    val gate = if (view == null) SendGate(false, null) else sendGate(view.trust, view.route, view.blocked)
    val title = summary?.title ?: view?.nickname ?: view?.peerName ?: "Chat"
    Scaffold(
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
                        DropdownMenuItem({ Text("Contact details") }, {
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
                        TextButton(onClick = { model.navigate(Screen.Contact(screen.contact)) }) {
                            Text(if (gate.help == RouteHelp.Unblock) "Unblock" else "Details")
                        }
                    }
                }
                val replyTo = composer.replyTo
                val acceptsFiles = summary?.acceptsFiles == true
                ComposerBar(
                    text = composer.text,
                    reply = replyTo?.let { id -> shown.messages.find { it.id == id }?.text ?: "Original message" },
                    canSend = canSend(gate, composer.text, composer.inFlight),
                    onText = { model.edit(screen.id, it, composer.replyTo) },
                    onCancelReply = { model.edit(screen.id, composer.text, null) },
                    onSend = { model.send(screen.id) },
                    canAttach = gate.allowed && acceptsFiles,
                    onAttach = {
                        if (attachDisabledButTappable(gate.allowed, acceptsFiles)) {
                            model.message = "This person cannot receive files yet. Their app may need an update."
                        } else {
                            attach()
                        }
                    },
                    attachDisabledButTappable = attachDisabledButTappable(gate.allowed, acceptsFiles),
                )
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            Column(Modifier.fillMaxSize()) {
                OfflineBanner(installation.enrollment)
                history.error?.let { Text(errorText(it), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
                if (shown.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (!shown.loading && shown.messages.isEmpty()) Text("No messages yet.", Modifier.padding(16.dp))
                // Composed only once loaded, so that an empty list cannot discard the restored scroll position.
                if (!shown.loading) LazyColumn(
                    Modifier.fillMaxSize().testTag("history"), state = list, reverseLayout = true,
                ) {
                    itemsIndexed(shown.messages, key = { _, it -> messageKey(it) }) { index, message ->
                        val older = shown.messages.getOrNull(index + 1)
                        Column {
                            if (startsDay(older?.timestamp, message.timestamp)) DaySeparator(message.timestamp)
                            val outgoing = message.direction == Direction.Outgoing
                            MessageBubble(
                                message,
                                picture = pictureSlot(shown.messages, index, installation.avatar != null),
                                avatar = if (outgoing) installation.avatar else summary?.avatar ?: view?.avatar,
                                name = if (outgoing) installation.displayName.orEmpty() else title,
                                highlighted = highlighted == message.id.value.toString(),
                                sendAllowed = gate.allowed,
                                onReply = { model.edit(screen.id, composer.text, message.id) },
                                onDelete = { delete = message.id },
                                onRetry = { model.submit(Command.RetryMessage(screen.id, message.id)) },
                                onRepair = { model.navigate(Screen.Contact(screen.contact)) },
                                onJump = { jumpTo = it.value.toString() },
                                attachment = { AttachmentContent(model, screen.id, message) },
                                onSave = { save(message) },
                                onCancelFile = {
                                    cancelFileAlreadyAcceptedNotice(message)?.let { model.message = it }
                                    model.submit(Command.CancelFile(screen.id, message.id))
                                },
                            )
                        }
                    }
                    if (shown.older) item { TextButton(onClick = { pages++ }) { Text("Load older messages") } }
                }
            }
            val reviewing by remember { derivedStateOf { list.firstVisibleItemIndex > 1 } }
            if (reviewing) {
                val unread = summary?.unread ?: 0
                ExtendedFloatingActionButton(
                    onClick = { scope.launch { list.animateScrollToItem(0) } },
                    Modifier.align(Alignment.BottomEnd).padding(16.dp),
                ) { Text(if (unread > 0) "Newest ($unread unread)" else "Newest") }
            }
        }
    }
    ConfirmSendFile(model, screen.id)
    delete?.let { id ->
        Confirm(
            "Delete message?", "This deletes only your copy on this device. It is not recalled from the other person.",
            "Delete", { model.submit(Command.ConfirmDelete(screen.id, id)) }, { delete = null },
        )
    }
}

/** Follows new messages only while the user is already at the newest one. */
@Composable
private fun FollowNewest(list: LazyListState, messages: List<Message>) {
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
private fun MarkVisible(model: AppViewModel, conversation: ConversationId, list: LazyListState, messages: List<Message>) {
    var token by remember { mutableStateOf(ForegroundToken(UUID.randomUUID())) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { token = ForegroundToken(UUID.randomUUID()) }
    val state by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val visible by remember(messages) {
        derivedStateOf {
            val keys = list.layoutInfo.visibleItemsInfo.map { it.key }.toSet()
            messages.filter { it.direction == Direction.Incoming && messageKey(it) in keys }
                .map { it.id }.toSet()
        }
    }
    LaunchedEffect(visible, state, token) {
        if (state.isAtLeast(Lifecycle.State.RESUMED) && visible.isNotEmpty()) {
            model.markShown(conversation, visible, token)
        }
    }
}

@Composable
private fun DaySeparator(at: Instant) {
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

/** Distinct per message, so that a screen reader does not list identical buttons. */
fun actionsLabel(message: Message): String {
    val whose = if (message.direction == Direction.Outgoing) "your" else "received"
    val at = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).format(message.timestamp.atZone(ZoneId.systemDefault()))
    return "Actions for $whose message at $at: ${message.text.take(30)}"
}

/**
 * The text sits in its own selection container, so long-press selects with handles and the system copy action.
 * Message actions live on a separate button so they never compete with selection or scrolling.
 */
@Composable
fun MessageBubble(
    message: Message,
    highlighted: Boolean,
    sendAllowed: Boolean,
    onReply: () -> Unit,
    onDelete: () -> Unit,
    onRetry: () -> Unit,
    onRepair: () -> Unit,
    onJump: (MessageId) -> Unit,
    picture: PictureSlot = PictureSlot.None,
    avatar: AvatarRef? = null,
    name: String = "",
    attachment: @Composable () -> Unit = { AttachmentContent(null, null, message) },
    onSave: () -> Unit = {},
    onCancelFile: () -> Unit = {},
) {
    val outgoing = message.direction == Direction.Outgoing
    val status = delivery(message)
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf(false) }
    val retry = outgoing && message.retryable
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start,
    ) {
        // Decorative: each bubble already says whether it is yours or received.
        val beside: @Composable RowScope.() -> Unit = {
            val gap = if (outgoing) Modifier.padding(start = 6.dp) else Modifier.padding(end = 6.dp)
            Box(Modifier.align(Alignment.Bottom).then(gap).size(32.dp)) {
                if (picture == PictureSlot.Picture) Avatar(avatar, name, 32, initialsFallback = !outgoing)
            }
        }
        if (!outgoing && picture != PictureSlot.None) beside()
        Column(Modifier.weight(1f, fill = false), horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start) {
            Surface(
                color = when {
                    highlighted -> MaterialTheme.colorScheme.tertiaryContainer
                    outgoing -> MaterialTheme.colorScheme.primaryContainer
                    else -> MaterialTheme.colorScheme.surfaceVariant
                },
                shape = MaterialTheme.shapes.large,
            ) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    message.reply?.let { reply ->
                        val label = when (reply.availability) {
                            ReplyAvailability.Available -> "Reply to: ${reply.preview.orEmpty().take(80)}"
                            ReplyAvailability.Missing -> "Reply to a message not on this device"
                            ReplyAvailability.Deleted -> "Reply to a deleted message"
                        }
                        Text(
                            label,
                            if (reply.availability == ReplyAvailability.Available) {
                                Modifier.clickable(onClickLabel = "Show original") { onJump(reply.target) }
                                    .heightIn(min = 48.dp)
                            } else Modifier,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (message.attachment != null) {
                        attachment()
                    } else SelectionContainer {
                        Text(
                            message.text,
                            Modifier.semantics {
                                contentDescription = (if (outgoing) "You: " else "Received: ") + message.text
                            },
                        )
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
                        .format(message.timestamp.atZone(ZoneId.systemDefault())),
                    style = MaterialTheme.typography.labelSmall,
                )
                when (status?.mark) {
                    null -> Unit
                    DeliveryMark.Failed, DeliveryMark.Unconfirmed -> TextButton(
                        onClick = { failure = true }, Modifier.heightIn(min = 48.dp),
                    ) {
                        DeliveryIcon(status, described = false)
                        Spacer(Modifier.width(4.dp))
                        Text(status.label)
                    }
                    else -> DeliveryIcon(status)
                }
            }
        }
        if (outgoing && picture != PictureSlot.None) beside()
        Box {
            IconButton(onClick = { menu = true }, Modifier.size(48.dp)) {
                Icon(Icons.Default.MoreVert, actionsLabel(message))
            }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("Reply") }, { menu = false; onReply() })
                if (message.attachment?.available == true) {
                    DropdownMenuItem({ Text("Save file to...") }, { menu = false; onSave() })
                }
                if (canCancelFile(message)) {
                    DropdownMenuItem({ Text("Cancel sending") }, { menu = false; onCancelFile() })
                }
                if (message.attachment == null) DropdownMenuItem({ Text("Copy message") }, {
                    menu = false
                    copyText(context, "Message", message.text)
                })
                if (retry) DropdownMenuItem({ Text("Retry") }, { menu = false; onRetry() }, enabled = sendAllowed)
                DropdownMenuItem({ Text("Delete from this device") }, { menu = false; onDelete() })
            }
        }
    }
    if (failure && status != null) {
        val refused = message.attachment?.refusal?.let { attachmentNote(message) }
        val reason = refused ?: message.error?.let(::errorText) ?: if (status.mark == DeliveryMark.Unconfirmed) {
            "No confirmation arrived in time. The message may or may not have been delivered."
        } else {
            "The message could not be sent."
        }
        AlertDialog(
            onDismissRequest = { failure = false },
            title = { Text(status.label) },
            text = { Text(if (sendAllowed) reason else "$reason Restore the connection before retrying.") },
            confirmButton = {
                when {
                    !sendAllowed -> TextButton(onClick = { failure = false; onRepair() }) { Text("Connection details") }
                    retry -> TextButton(onClick = { failure = false; onRetry() }) { Text("Retry") }
                }
            },
            dismissButton = { TextButton(onClick = { failure = false }) { Text("Close") } },
        )
    }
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
    onAttach: () -> Unit = {},
    /** The attach button looks disabled but still handles taps (for example to explain why). */
    attachDisabledButTappable: Boolean = false,
) {
    Column(Modifier.fillMaxWidth().padding(8.dp)) {
        reply?.let {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Replying to: ${it.take(80)}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                IconButton(onClick = onCancelReply, Modifier.size(48.dp)) { Icon(Icons.Default.Close, "Cancel reply") }
            }
        }
        Row(verticalAlignment = Alignment.Bottom) {
            IconButton(
                onClick = onAttach,
                Modifier.size(56.dp).alpha(if (attachDisabledButTappable) 0.38f else 1f),
                enabled = canAttach || attachDisabledButTappable,
            ) {
                Icon(Icons.Default.AttachFile, "Attach a file")
            }
            OutlinedTextField(text, onText, Modifier.weight(1f), placeholder = { Text("Message") }, maxLines = 6)
            IconButton(onClick = onSend, Modifier.size(56.dp), enabled = canSend) {
                Icon(Icons.AutoMirrored.Filled.Send, "Send")
            }
        }
    }
}
