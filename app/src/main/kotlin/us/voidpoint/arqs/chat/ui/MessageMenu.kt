package us.voidpoint.arqs.chat.ui

import androidx.compose.ui.semantics.heading
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

private val GAP = 8.dp

class MessageAction(val label: String, val enabled: Boolean = true, val run: () -> Unit)

/** The actions that apply to [message], in menu order. */
fun messageActions(
    message: Message,
    sendAllowed: Boolean,
    onReply: () -> Unit,
    onCopy: () -> Unit,
    onSave: () -> Unit,
    onInfo: () -> Unit,
    onRetry: () -> Unit,
    onCancelSending: () -> Unit,
    onDelete: () -> Unit,
    onResend: () -> Unit = {},
    onCopyName: () -> Unit = {},
    large: LargeSlot? = null,
): List<MessageAction> = buildList {
    add(MessageAction("Reply", run = onReply))
    if (message.attachment == null) add(MessageAction("Copy", run = onCopy))
    if (message.attachment?.available == true) add(MessageAction("Save", run = onSave))
    when (val state = large?.state) {
        is LargeState.Offered -> add(MessageAction("View picture", run = large.onView))
        is LargeState.Waiting, is LargeState.Preparing -> add(MessageAction("Stop preparing the picture", run = large.onCancel))
        is LargeState.Ready -> add(MessageAction(freeLabel(state), run = large.onFree))
        null -> Unit
    }
    if (message.attachment != null) add(MessageAction("Copy file name", run = onCopyName))
    add(MessageAction("Info", run = onInfo))
    if (message.direction == Direction.Outgoing && message.retryable) add(MessageAction("Retry", sendAllowed, onRetry))
    if (message.unconfirmed) add(MessageAction("Send again", sendAllowed, onResend))
    if (canCancelFile(message)) add(MessageAction(cancelLabel(message), run = onCancelSending))
    add(MessageAction("Delete from this device", run = onDelete))
}

/**
 * The held message stays where it was with its actions below and [reactions], a row of
 * [REACTION_ROW], above; the caller blurs the chat behind.
 */
@Composable
fun MessageMenu(
    anchor: IntRect,
    outgoing: Boolean,
    actions: List<MessageAction>,
    onDismiss: () -> Unit,
    reactions: (@Composable () -> Unit)? = null,
    bubble: @Composable () -> Unit,
) {
    Window(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        MessageMenuContent(anchor, outgoing, actions, onDismiss, reactions, bubble)
    }
}

@Composable
fun MessageMenuContent(
    anchor: IntRect,
    outgoing: Boolean,
    actions: List<MessageAction>,
    onDismiss: () -> Unit,
    reactions: (@Composable () -> Unit)? = null,
    bubble: @Composable () -> Unit,
) {
    val view = LocalView.current
    val first = remember { FocusRequester() }
    val close by rememberUpdatedState(onDismiss)
    Layout(
        modifier = Modifier.fillMaxSize()
            // A tap outside the actions closes. Letting go after a hold, which selects text, does not.
            .pointerInput(Unit) { detectTapGestures(onLongPress = {}, onTap = { close() }) }
            .semantics { onClick("Close menu") { close(); true } },
        content = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start,
                verticalArrangement = Arrangement.spacedBy(GAP),
            ) {
                reactions?.invoke()
                // The bubble keeps the width it had, so that its text does not wrap differently.
                val width = with(LocalDensity.current) { anchor.width.toDp() }
                Box(Modifier.width(width).heightIn(max = 240.dp).clipToBounds()) { bubble() }
                Surface(shape = MaterialTheme.shapes.medium, tonalElevation = 3.dp, shadowElevation = 3.dp) {
                    Column(Modifier.width(IntrinsicSize.Max).widthIn(min = 200.dp)) {
                        actions.forEachIndexed { index, action ->
                            DropdownMenuItem(
                                { Label(action.label) },
                                { onDismiss(); action.run() },
                                if (index == 0) Modifier.focusRequester(first) else Modifier,
                                enabled = action.enabled,
                            )
                        }
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val content = measurables.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        layout(constraints.maxWidth, constraints.maxHeight) {
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            val x = (if (outgoing) anchor.right - content.width else anchor.left) - location[0]
            val above = if (reactions == null) 0 else (REACTION_ROW + GAP).roundToPx()
            val y = anchor.top - location[1] - above
            content.place(
                x.coerceIn(0, maxOf(0, constraints.maxWidth - content.width)),
                y.coerceIn(0, maxOf(0, constraints.maxHeight - content.height)),
            )
        }
    }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
}

private fun time(at: Instant) = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).format(at.atZone(ZoneId.systemDefault()))

/** What the app knows about a message. For its recipients in a group see [RecipientList]. */
fun messageInfo(message: Message): List<String> = buildList {
    message.attachment?.let {
        add("Name: ${it.name}")
        add("Size: ${formatSize(it.size)}")
        add("Type: ${it.mediaType}")
    }
    val written = message.writtenAt
    if (message.direction == Direction.Outgoing) {
        add("Sent: ${time(message.timestamp)}")
    } else {
        // By the sender's clock, so it is only told and never used to put messages in order.
        if (written != null && Duration.between(written, message.timestamp) > Duration.ofMinutes(1)) {
            add("Written: ${time(written)}, by the sender's clock")
        }
        add("Received: ${time(message.timestamp)}")
    }
    delivery(message)?.let { add("Status: ${it.label}") }
}

@Composable
fun MessageInfoDialog(
    message: Message,
    /** Pauses, resumes or cancels one member's copy of an own file in a group. */
    onCopy: (CopyAction, RecipientDelivery) -> Unit = { _, _ -> },
    onClose: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Message info") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                messageInfo(message).forEach { Text(it) }
                RecipientList(message, onCopy)
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Label("Close") } },
    )
}

/** Who has read an own group message, then who has it, then the others with the reason. */
@Composable
private fun RecipientList(message: Message, onCopy: (CopyAction, RecipientDelivery) -> Unit) {
    for ((title, people) in recipientGroups(message)) {
        Text(
            "$title ${people.size}", Modifier.padding(top = 16.dp).semantics { heading() },
            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
        )
        for (one in people) Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 4.dp).semantics(mergeDescendants = true) {}) {
                Text(one.label)
                val below = when (one.evidence) {
                    // Not when they read it: only the arrival of the receipt is known here.
                    Evidence.Read -> one.readAt?.let { "Read receipt arrived ${time(it)}" }
                    Evidence.PeerAccepted -> null
                    else -> recipientStatus(one, message.attachment != null)
                }
                below?.let { Note(it) }
            }
            for (action in copyActions(one)) TextButton(onClick = { onCopy(action, one) }) { Label(action.name) }
        }
    }
}
