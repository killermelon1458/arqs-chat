package us.voidpoint.arqs.chat.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

private val PICTURE = 32.dp
private val SLOT = 38.dp
private val PHOTO_WIDTH = 260.dp
private val PHOTO_HEIGHT = 320.dp

/** Distinct per message, so that a screen reader does not list identical actions. */
fun actionsLabel(message: Message): String {
    val whose = if (message.direction == Direction.Outgoing) "your" else "received"
    val at = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).format(message.timestamp.atZone(ZoneId.systemDefault()))
    val what = if (message.attachment != null) "photo or file" else message.text.take(30)
    return "Actions for $whose message at $at: $what"
}

/** A quoted picture: the reply shows it small instead of its file name. */
class Quoted(val thumbnail: ImageBitmap)

/**
 * One message. The sender's picture sits beside the bubble; time and marks go below both and do not
 * move it. Press and hold opens the actions; [onMenu] gets the bubble's top on screen.
 */
@Composable
fun MessageBubble(
    message: Message,
    highlighted: Boolean,
    sendAllowed: Boolean,
    onRetry: () -> Unit,
    onRepair: () -> Unit,
    onJump: (MessageId) -> Unit,
    onMenu: (Int) -> Unit,
    picture: PictureSlot = PictureSlot.None,
    avatar: AvatarRef? = null,
    name: String = "",
    photo: ImageBitmap? = null,
    quoted: Quoted? = null,
    onOpenPhoto: () -> Unit = {},
) {
    val outgoing = message.direction == Direction.Outgoing
    val status = delivery(message)
    var failure by remember { mutableStateOf(false) }
    val line = with(LocalDensity.current) { MaterialTheme.typography.bodyLarge.lineHeight.toDp() }
    // Centered on a one-line bubble; a taller bubble keeps the same distance from its bottom.
    val gap = ((line + 16.dp - PICTURE) / 2).coerceAtLeast(0.dp)
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = if (outgoing) 48.dp else 0.dp, end = if (outgoing) 0.dp else 48.dp),
            horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start,
            verticalAlignment = Alignment.Bottom,
        ) {
            // Decorative: each bubble already says whether it is yours or received.
            val beside: @Composable () -> Unit = {
                val side = if (outgoing) Modifier.padding(start = 6.dp) else Modifier.padding(end = 6.dp)
                Box(side.padding(bottom = gap).size(PICTURE)) {
                    if (picture == PictureSlot.Picture) Avatar(avatar, name, 32, initialsFallback = !outgoing)
                }
            }
            if (!outgoing && picture != PictureSlot.None) beside()
            Box(Modifier.weight(1f, fill = false)) {
                BubbleBody(message, highlighted, photo, quoted, onJump, onMenu, onOpenPhoto)
            }
            if (outgoing && picture != PictureSlot.None) beside()
        }
        val slot = if (picture == PictureSlot.None) 0.dp else SLOT
        Column(
            Modifier.padding(start = if (outgoing) 0.dp else slot, end = if (outgoing) slot else 0.dp),
            horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start,
        ) {
            if (sendingInProgress(message)) LinearProgressIndicator(Modifier.width(160.dp))
            attachmentNote(message)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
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
    }
    if (failure && status != null) {
        val retry = outgoing && message.retryable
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

/** The bubble itself, also shown beside the open menu (then with no [onMenu]). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BubbleBody(
    message: Message,
    highlighted: Boolean,
    photo: ImageBitmap?,
    quoted: Quoted?,
    onJump: (MessageId) -> Unit,
    onMenu: ((Int) -> Unit)?,
    onOpenPhoto: () -> Unit,
) {
    val outgoing = message.direction == Direction.Outgoing
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current
    var top by remember { mutableIntStateOf(0) }
    val open = {
        if (onMenu != null) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            onMenu(location[1] + top)
        }
    }
    val press = if (onMenu == null) Modifier else Modifier
        .onGloballyPositioned { top = it.positionInWindow().y.toInt() }
        .onPreviewKeyEvent {
            val menuKey = it.key == Key.Menu || (it.isShiftPressed && it.key == Key.F10) ||
                (photo == null && (it.key == Key.Enter || it.key == Key.DirectionCenter))
            if (menuKey && it.type == KeyEventType.KeyUp) open()
            menuKey
        }
        .combinedClickable(
            onClickLabel = if (photo != null) "Open photo" else null,
            onLongClickLabel = actionsLabel(message),
            onLongClick = open,
            onClick = { if (photo != null) onOpenPhoto() },
        )
    val reply: (@Composable () -> Unit)? = message.reply?.let { { Quote(it, quoted, onJump, onMenu != null, open) } }
    if (photo != null) {
        Column(horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start) {
            reply?.let {
                Surface(color = bubbleColor(outgoing, highlighted), shape = MaterialTheme.shapes.large) {
                    Box(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) { it() }
                }
                Spacer(Modifier.height(2.dp))
            }
            val ratio = photo.width.toFloat() / photo.height
            val width = minOf(PHOTO_WIDTH, PHOTO_HEIGHT * ratio)
            Image(
                photo, (if (outgoing) "Your photo" else "Received photo"),
                Modifier.width(width).aspectRatio(ratio).clip(MaterialTheme.shapes.large).then(press),
                contentScale = ContentScale.Crop,
            )
        }
        return
    }
    Surface(color = bubbleColor(outgoing, highlighted), shape = MaterialTheme.shapes.large) {
        Column(press.padding(horizontal = 12.dp, vertical = 8.dp)) {
            reply?.invoke()
            val attachment = message.attachment
            if (attachment != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.AutoMirrored.Filled.InsertDriveFile, null)
                    Column {
                        Text(shortName(attachment.name), maxLines = 3)
                        Text(formatSize(attachment.size), style = MaterialTheme.typography.labelSmall)
                    }
                }
            } else {
                Text(
                    message.text,
                    Modifier.semantics { contentDescription = (if (outgoing) "You: " else "Received: ") + message.text },
                )
            }
        }
    }
}

@Composable
private fun bubbleColor(outgoing: Boolean, highlighted: Boolean) = when {
    highlighted -> MaterialTheme.colorScheme.tertiaryContainer
    outgoing -> MaterialTheme.colorScheme.primaryContainer
    else -> MaterialTheme.colorScheme.surfaceVariant
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Quote(reply: Reply, quoted: Quoted?, onJump: (MessageId) -> Unit, active: Boolean, onLongPress: () -> Unit) {
    val available = reply.availability == ReplyAvailability.Available
    val click = if (available && active) {
        Modifier.combinedClickable(
            onClickLabel = "Show original", onLongClick = onLongPress, onClick = { onJump(reply.target) },
        ).heightIn(min = 48.dp)
    } else Modifier
    Row(click, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (quoted != null) {
            Image(
                quoted.thumbnail, null, Modifier.size(40.dp).clip(MaterialTheme.shapes.small),
                contentScale = ContentScale.Crop,
            )
        }
        val label = when (reply.availability) {
            ReplyAvailability.Available ->
                if (quoted != null) "Reply to: photo" else "Reply to: ${reply.preview.orEmpty().take(80)}"
            ReplyAvailability.Missing -> "Reply to a message not on this device"
            ReplyAvailability.Deleted -> "Reply to a deleted message"
        }
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}
