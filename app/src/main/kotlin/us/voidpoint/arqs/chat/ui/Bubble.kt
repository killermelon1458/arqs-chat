package us.voidpoint.arqs.chat.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import us.voidpoint.arqs.chat.contract.TransferHold
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import us.voidpoint.arqs.chat.ui.logic.TransferRate
import kotlinx.coroutines.delay
import android.os.SystemClock
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.indication
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.focusable
import androidx.compose.foundation.LocalIndication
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.round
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

/** The message whose text currently holds the selection, so that a tap elsewhere only clears it. */
val LocalSelectedText = compositionLocalOf<MutableState<MessageId?>> { mutableStateOf(null) }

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
 * move it. A tap on text opens the actions and holding it selects text; a photo or file is held for
 * the actions and tapped to open it. [onMenu] gets where the bubble is on screen.
 */
@Composable
fun MessageBubble(
    message: Message,
    highlighted: Boolean,
    sendAllowed: Boolean,
    onRetry: () -> Unit,
    onRepair: () -> Unit,
    onJump: (MessageId) -> Unit,
    onMenu: (IntRect) -> Unit,
    picture: PictureSlot = PictureSlot.None,
    avatar: AvatarRef? = null,
    name: String = "",
    photo: ChatPhoto? = null,
    video: VideoPreview? = null,
    quoted: Quoted? = null,
    onOpenPhoto: () -> Unit = {},
    onDownload: () -> Unit = {},
    onUseMobileData: () -> Unit = {},
    onPause: () -> Unit = {},
    onResume: () -> Unit = {},
    onCancel: () -> Unit = {},
    onSendAgain: () -> Unit = {},
    /** The network changed or the server cannot be reached just now. */
    reconnecting: Boolean = false,
    /** The player of an audio file that is stored here. */
    audio: (@Composable () -> Unit)? = null,
    onOpenFile: (menu: () -> Unit) -> Unit = { it() },
    onRemoveReaction: () -> Unit = {},
    /** For a picture that is too large to be shown by itself. */
    large: LargeSlot? = null,
) {
    val outgoing = message.direction == Direction.Outgoing
    val status = delivery(message)
    var failure by remember { mutableStateOf(false) }
    val line = with(LocalDensity.current) { MaterialTheme.typography.bodyLarge.lineHeight.toDp() }
    // Centered on a one-line bubble; a taller bubble keeps the same distance from its bottom.
    val gap = ((line + 16.dp - PICTURE) / 2).coerceAtLeast(0.dp) +
        if (message.reactions.isEmpty()) 0.dp else REACTION_OVERHANG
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
            WithReactions(message, onRemoveReaction, Modifier.weight(1f, fill = false)) {
                BubbleBody(message, highlighted, photo, quoted, onJump, onMenu, onOpenPhoto, video, audio, onOpenFile)
            }
            if (outgoing && picture != PictureSlot.None) beside()
        }
        val slot = if (picture == PictureSlot.None) 0.dp else SLOT
        Column(
            Modifier.padding(start = if (outgoing) 0.dp else slot, end = if (outgoing) slot else 0.dp),
            horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start,
        ) {
            val transfer = message.attachment?.transfer
            if (transfer?.phase == TransferPhase.Active) {
                LinearProgressIndicator({ transfer.fraction }, Modifier.width(160.dp))
                if (transfer.hold == null && transfer.fraction < 1f) {
                    TransferLine(message.id, message.attachment?.size ?: 0, transfer.fraction, reconnecting)
                }
                Row {
                    if (canPauseFile(message)) TextButton(onClick = onPause) { Label("Pause") }
                    if (canResumeFile(message)) TextButton(onClick = onResume) { Label("Resume") }
                    TextButton(onClick = onCancel) { Label(cancelLabel(message)) }
                }
            } else if (transfer == null && sendingInProgress(message)) {
                LinearProgressIndicator(Modifier.width(160.dp))
            }
            if (transfer?.hold == TransferHold.WaitingForWifi) {
                TextButton(onClick = onUseMobileData) { Label("Use mobile data") }
            }
            if (transfer?.phase == TransferPhase.Offered) {
                Row {
                    if (!outgoing && transfer.hold != TransferHold.Queued &&
                        transfer.hold != TransferHold.WaitingForWifi
                    ) {
                        // The tap shows at once, and cannot be repeated while the answer is on its way.
                        var tapped by remember(message.id) { mutableStateOf(false) }
                        if (tapped) LaunchedEffect(message.id) { delay(3_000); tapped = false }
                        TextButton(onClick = { tapped = true; onDownload() }, enabled = !tapped) {
                            Label(if (tapped) "Starting…" else "Download")
                        }
                    }
                    TextButton(onClick = onCancel) { Label(cancelLabel(message)) }
                }
            }
            large?.let { LargeLine(it, outgoing) }
            if (canSendAgain(message)) TextButton(onClick = onSendAgain) { Label("Send again") }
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
                        Label(status.label)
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
                    !sendAllowed -> TextButton(onClick = { failure = false; onRepair() }) { Label("Connection details") }
                    retry -> TextButton(onClick = { failure = false; onRetry() }) { Label("Retry") }
                }
            },
            dismissButton = { TextButton(onClick = { failure = false }) { Label("Close") } },
        )
    }
}

/** The bubble itself, also shown beside the open menu (then with no [onMenu]). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BubbleBody(
    message: Message,
    highlighted: Boolean,
    photo: ChatPhoto?,
    quoted: Quoted?,
    onJump: (MessageId) -> Unit,
    onMenu: ((IntRect) -> Unit)?,
    onOpenPhoto: () -> Unit,
    video: VideoPreview? = null,
    audio: (@Composable () -> Unit)? = null,
    /** A tap on a file that is neither a photo nor a video shown here; it gets a way to open the menu. */
    onOpenFile: (menu: () -> Unit) -> Unit = { it() },
) {
    val outgoing = message.direction == Direction.Outgoing
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current
    val focus = LocalFocusManager.current
    val selected = LocalSelectedText.current
    val interaction = remember { MutableInteractionSource() }
    var bounds by remember { mutableStateOf(IntRect.Zero) }
    val open = {
        if (onMenu != null) {
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            onMenu(bounds.translate(location[0], location[1]))
        }
    }
    val hold = {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        open()
    }
    val text = message.attachment == null
    fun menuKey(event: KeyEvent): Boolean {
        val pressed = event.key == Key.Menu || (event.isShiftPressed && event.key == Key.F10) ||
            (text && (event.key == Key.Enter || event.key == Key.DirectionCenter))
        if (pressed && event.type == KeyEventType.KeyUp) open()
        return pressed
    }
    val placed = if (onMenu == null) Modifier else Modifier
        .onGloballyPositioned { bounds = IntRect(it.positionInWindow().round(), it.size) }
        .onPreviewKeyEvent(::menuKey)
    val press = when {
        onMenu == null -> Modifier
        // Not clickable(): holding must be left to text selection, without opening the menu on release.
        text -> placed
            .pointerInput(message.id) {
                detectTapGestures(onLongPress = {}, onTap = {
                    if (selected.value != null) focus.clearFocus() else open()
                })
            }
            .indication(interaction, LocalIndication.current)
            .focusable(interactionSource = interaction)
            .semantics(mergeDescendants = true) {
                onClick(label = actionsLabel(message)) { open(); true }
            }
        else -> placed.combinedClickable(
            onClickLabel = if (photo != null) "Open photo" else if (video != null) "Play video"
            else if (message.attachment?.available == true) "Open file" else "Actions",
            onLongClickLabel = actionsLabel(message),
            onLongClick = hold,
            onClick = { if (photo != null || video != null) onOpenPhoto() else onOpenFile(open) },
        )
    }
    val reply: (@Composable () -> Unit)? = message.reply?.let { { Quote(it, quoted, onJump, onMenu != null, hold) } }
    // A stored video with a picture of its own stands without a bubble, as a photo does; its name is
    // in its menu and Info.
    val still = video?.takeIf { message.attachment != null && it.frame != null }
    if (photo != null || still != null) {
        Column(horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start) {
            reply?.let {
                Surface(color = bubbleColor(outgoing, highlighted), shape = MaterialTheme.shapes.large) {
                    Box(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) { it() }
                }
                Spacer(Modifier.height(2.dp))
            }
            if (photo != null) {
                val ratio = photo.image.width.toFloat() / photo.image.height
                val width = minOf(PHOTO_WIDTH, PHOTO_HEIGHT * ratio)
                Box {
                    Image(
                        photo.image, (if (outgoing) "Your photo" else "Received photo") + if (photo.raw) ", RAW" else "",
                        Modifier.width(width).aspectRatio(ratio).clip(MaterialTheme.shapes.large).then(press),
                        contentScale = ContentScale.Crop,
                    )
                    // Told with the picture, so not read out twice.
                    if (photo.raw) Label(
                        "RAW",
                        Modifier.align(Alignment.BottomEnd).padding(8.dp).clearAndSetSemantics {}
                            .background(Color.Black.copy(alpha = 0.6f), MaterialTheme.shapes.small).padding(horizontal = 6.dp, vertical = 2.dp),
                        color = Color.White, style = MaterialTheme.typography.labelMedium,
                    )
                }
            } else if (still != null) {
                VideoStill(still, message.attachment!!.name, press)
            }
        }
        return
    }
    Surface(color = bubbleColor(outgoing, highlighted), shape = MaterialTheme.shapes.large) {
        Column(press.padding(horizontal = 12.dp, vertical = 8.dp)) {
            reply?.invoke()
            val attachment = message.attachment
            if (attachment != null && video != null) VideoStill(video, attachment.name, Modifier.padding(bottom = 6.dp))
            if (attachment != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.AutoMirrored.Filled.InsertDriveFile, null)
                    Column {
                        Label(shortName(attachment.name), maxLines = 3)
                        Label(
                            (if (isRawName(attachment.name)) "RAW photo, " else "") + formatSize(attachment.size),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
                audio?.invoke()
            } else {
                MessageText(message, inChat = onMenu != null)
            }
        }
    }
}

/** What a very large picture offers, below its message. */
class LargeSlot(val state: LargeState, val onView: () -> Unit, val onCancel: () -> Unit, val onFree: () -> Unit)

internal fun freeLabel(state: LargeState.Ready) = "Free up ${formatSize(state.bytes)}"

@Composable
private fun LargeLine(large: LargeSlot, outgoing: Boolean) {
    when (val state = large.state) {
        is LargeState.Offered -> {
            Text(
                "${pixelText(state.width, state.height)}. Viewing it takes about ${formatSize(state.estimate)} of storage.",
                style = MaterialTheme.typography.bodySmall, textAlign = if (outgoing) TextAlign.End else TextAlign.Start,
            )
            TextButton(onClick = large.onView) { Label("View picture") }
        }
        is LargeState.Waiting, is LargeState.Preparing -> {
            val fraction = (state as? LargeState.Preparing)?.fraction
            if (fraction == null) LinearProgressIndicator(Modifier.width(160.dp)) else LinearProgressIndicator({ fraction }, Modifier.width(160.dp))
            Text(
                if (fraction == null) "Waiting for another picture" else "Preparing the picture, ${(fraction * 100).toInt()}%",
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = large.onCancel) { Label("Cancel") }
        }
        is LargeState.Ready -> TextButton(onClick = large.onFree) { Label(freeLabel(state)) }
    }
}

/** The still of a video with its length; a dark ground when the file gives no picture. */
@Composable
private fun VideoStill(video: VideoPreview, name: String, modifier: Modifier) {
    val frame = video.frame
    val ratio = frame?.let { it.width.toFloat() / it.height } ?: (16f / 9f)
    val width = minOf(PHOTO_WIDTH, PHOTO_HEIGHT * ratio)
    Box(
        modifier.width(width).aspectRatio(ratio).clip(MaterialTheme.shapes.large)
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        if (frame != null) Image(frame, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        Icon(
            Icons.Default.PlayArrow, "Play video, $name",
            Modifier.size(48.dp).background(Color.Black.copy(alpha = 0.6f), CircleShape).padding(8.dp),
            tint = Color.White,
        )
        video.durationMs?.let {
            Text(
                formatDuration(it),
                Modifier.align(Alignment.BottomEnd).padding(6.dp).background(Color.Black.copy(alpha = 0.6f))
                    .padding(horizontal = 4.dp),
                color = Color.White, style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

@Composable
private fun MessageText(message: Message, inChat: Boolean) {
    val outgoing = message.direction == Direction.Outgoing
    val selected = LocalSelectedText.current
    val uri = LocalUriHandler.current
    val linkStyle = TextLinkStyles(SpanStyle(textDecoration = TextDecoration.Underline))
    val links = remember(message.text) { webLinks(message.text) }
    // A link's touch area reacts to the finger lifting however long it was held, and a hold selects.
    val held = remember { booleanArrayOf(false) }
    val shown = buildAnnotatedString {
        append(message.text)
        links.forEach { link ->
            if (inChat) addLink(
                LinkAnnotation.Url(link.url, linkStyle) { if (!held[0]) runCatching { uri.openUri(link.url) } },
                link.start, link.end,
            )
            else addStyle(linkStyle.style!!, link.start, link.end)
        }
    }
    // A description would hide the links from a screen reader.
    val described = if (links.isNotEmpty()) Modifier else Modifier.semantics {
        contentDescription = (if (outgoing) "You: " else "Received: ") + message.text
    }
    // The copy beside an open menu can be selected too; its links are not live, and its selection is
    // its own window's.
    OwnSelection(
        Modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                held[0] = false
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    held[0] = event.changes.any {
                        it.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis
                    }
                } while (!held[0] && event.changes.any { it.pressed })
            }
        }.onFocusChanged {
            if (!inChat) Unit
            else if (it.hasFocus) selected.value = message.id
            else if (selected.value == message.id) selected.value = null
        },
    ) { Label(shown, described) }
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
        val author = reply.sender?.let { LocalMemberNames.current[it] ?: it.take(8) }
        val label = when (reply.availability) {
            ReplyAvailability.Available -> if (quoted != null) "Reply to: photo"
            else "Reply to${author?.let { " $it" }.orEmpty()}: ${reply.preview.orEmpty().take(80)}"
            ReplyAvailability.Missing -> "Reply to a message not on this device"
            ReplyAvailability.Deleted -> "Reply to a deleted message"
        }
        Label(label, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun TransferLine(id: MessageId, size: Long, fraction: Float, reconnecting: Boolean) {
    val rate = remember(id, reconnecting) { TransferRate(size) }
    val latest by rememberUpdatedState(fraction)
    val line by produceState("", rate) {
        while (true) {
            value = rate.line(SystemClock.elapsedRealtime(), latest)
            delay(1_000)
        }
    }
    Text(if (reconnecting) "" else line, style = MaterialTheme.typography.bodySmall)
}
