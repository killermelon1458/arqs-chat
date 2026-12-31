package us.voidpoint.arqs.chat.ui

import android.os.Build
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.viewModelScope
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.svg.*
import us.voidpoint.arqs.chat.ui.logic.*

/** Enough to fill a screen; the viewer draws anew what it enlarges. */
private const val DRAWING_SIDE = 2048

data class PhotoKey(val conversation: ConversationId, val message: MessageId, val direction: Direction)

/** A drawing too, in builds that show them. Of a photo the header is checked before decoding, and one frame is decoded. */
suspend fun decodeImage(bytes: ByteArray, maxSide: Int): ImageBitmap? = withContext(Dispatchers.Default) {
    if (Svg.shows(bytes)) return@withContext Svg.draw(bytes, SvgAsk(minOf(maxSide, DRAWING_SIDE)))?.asImageBitmap()
    runCatching { PhotoFile.of(bytes)?.whole(maxSide)?.asImageBitmap() }.getOrNull() // includes running out of memory
}

/** The picture of a message, or null when it is not a displayable image. */
@Composable
fun rememberPhoto(model: AppViewModel, conversation: ConversationId, message: Message): ChatPhoto? {
    val attachment = message.attachment
    // A video is never a picture, and need not be read into memory to find that out.
    val video = canPlay(message)
    val key = PhotoKey(conversation, message.id, message.direction)
    val photo by produceState(model.photos.peek(key), key, attachment?.available, model.photos.renewed[key]) {
        value = if (attachment?.available == true && !video) model.photos.get(key) else null
    }
    return photo
}

class PhotoActions(
    val onReply: () -> Unit, val onSave: () -> Unit, val onInfo: () -> Unit, val onDelete: () -> Unit,
    /** Offered for a drawing, which other apps may show better, and for a raw photo, which they can develop. */
    val onOpenElsewhere: () -> Unit = {},
)

/** At most so many pixels on the longer side; the part on the screen is read anew when it is enlarged. */
private const val WHOLE = 4096

private class OpenedPhoto(val whole: ImageBitmap?, val drawing: ByteArray?, val photo: PictureParts?)

/** A full screen window of its own: Back closes it and the chat behind stays where it was. */
@Composable
fun PhotoViewer(
    model: AppViewModel,
    conversation: ConversationId,
    message: Message,
    actions: PhotoActions,
    onClose: () -> Unit,
    large: LargeSlot? = null,
) {
    val attachment = message.attachment ?: return
    val key = PhotoKey(conversation, message.id, message.direction)
    val reading = remember { Mutex() }
    val opened by produceState<OpenedPhoto?>(null, messageKey(message)) {
        // What the chat shows, until there is something better.
        model.photos.peek(key)?.let { value = OpenedPhoto(it.image, null, null) }
        val stored = model.engine.storedPhoto(key) ?: return@produceState
        val drawing = withContext(Dispatchers.IO) { runCatching { stored.drawing() }.getOrNull() }
        var photo: PictureParts? = null
        try {
            // Kept from in there, so that it is closed also when the viewer is left before it was opened.
            if (drawing == null) withContext(Dispatchers.IO) { photo = runCatching { stored.parts() }.getOrNull() }
            val whole = if (drawing != null) decodeImage(drawing, WHOLE) else withContext(Dispatchers.IO) {
                // Half of it is still sharp on most screens when there is not enough memory for more.
                listOf(WHOLE, WHOLE / 2).firstNotNullOfOrNull { runCatching { photo?.whole(it) }.getOrNull() }?.asImageBitmap()
            }
            // One that is too much at this size is still there as the chat shows it.
            value = OpenedPhoto(whole ?: model.photos.peek(key)?.image, drawing, photo)
            awaitCancellation()
        } finally {
            photo?.let { model.viewModelScope.launch(Dispatchers.IO) { reading.withLock { it.close() } } }
        }
    }
    Window(onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        var shown by rememberSaveable { mutableStateOf(true) }
        val exploring = rememberTouchExploration()
        val visible = shown || exploring
        ViewerWindow(visible)
        PhotoViewerContent(
            opened?.whole, attachment.name, attachment.size, visible, { if (!exploring) shown = !shown }, actions, onClose,
            opened?.let { now ->
                now.drawing?.let { bytes -> { part -> Svg.draw(bytes, SvgAsk(0, part))?.asImageBitmap() } }
                    ?: now.photo?.let { photo ->
                        { part ->
                            // Waits for the one before it, which cannot be stopped while it is decoded.
                            reading.withLock {
                                withContext(Dispatchers.IO) {
                                    val asked = coroutineContext
                                    runCatching {
                                        photo.part(Part(part.left, part.top, part.right, part.bottom), part.width, part.height) { asked.isActive }
                                    }.getOrNull()?.asImageBitmap()
                                }
                            }
                        }
                    }
            },
            first = opened?.photo?.let { photo ->
                { part ->
                    reading.withLock {
                        withContext(Dispatchers.IO) {
                            runCatching { photo.quick(Part(part.left, part.top, part.right, part.bottom), part.width, part.height) }.getOrNull()?.asImageBitmap()
                        }
                    }
                }
            },
            pixels = opened?.photo?.size?.let { IntSize(it.width, it.height) },
            raw = opened?.photo?.raw == true,
            large = large?.let { slot ->
                when (val state = slot.state) {
                    is LargeState.Offered -> Triple("View picture", Icons.Default.ZoomIn) { onClose(); slot.onView() }
                    // It ends here before it is taken away.
                    is LargeState.Ready -> Triple(freeLabel(state), Icons.Default.CleaningServices) { onClose(); slot.onFree() }
                    else -> null
                }
            },
        )
    }
}

/**
 * Lets the dialog this is in fill the screen. The system bars come and go with [bars] and only when that
 * changes: hiding them again on a redraw takes them from someone who has just swiped them in.
 */
@Composable
internal fun ViewerWindow(bars: Boolean) {
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window ?: return
    SideEffect {
        // The dialog sets its own size now and then. Nothing is touched while it is right.
        val now = window.attributes
        if (now.width != WindowManager.LayoutParams.MATCH_PARENT || now.height != WindowManager.LayoutParams.MATCH_PARENT) {
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        }
        val edges = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        if (Build.VERSION.SDK_INT >= 28 && window.attributes.layoutInDisplayCutoutMode != edges) {
            window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = edges }
        }
    }
    LaunchedEffect(window, bars) {
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        // A swipe shows them for a moment, over the picture; a second one opens the notification shade.
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (bars) controller.show(WindowInsetsCompat.Type.systemBars())
        else controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}

/** Whether a screen reader is exploring by touch; the controls then stay. */
@Composable
internal fun rememberTouchExploration(): Boolean {
    val context = LocalContext.current
    val manager = remember { context.getSystemService(AccessibilityManager::class.java) }
    var exploring by remember { mutableStateOf(manager.isTouchExplorationEnabled) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { exploring = it }
        manager.addTouchExplorationStateChangeListener(listener)
        onDispose { manager.removeTouchExplorationStateChangeListener(listener) }
    }
    return exploring
}

/**
 * The photo always fills the window. The controls lie on top of it, on a dark ground so that they
 * can be read over any picture, and showing or hiding them therefore does not move it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PhotoViewerContent(
    photo: ImageBitmap?,
    name: String,
    size: Long,
    controls: Boolean,
    onTap: () -> Unit,
    actions: PhotoActions,
    onClose: () -> Unit,
    /** Draws or reads one part anew, so that it is sharp when enlarged. */
    sharpen: (suspend (SvgPart) -> ImageBitmap?)? = null,
    /** How large a photo is; null for a drawing, which has no pixels. */
    pixels: IntSize? = null,
    /** The picture inside a raw photo is what is seen. */
    raw: Boolean = false,
    /** What can be done with a very large picture. */
    large: Triple<String, ImageVector, () -> Unit>? = null,
    /** Something less sharp until [sharpen] is done, where that takes long. */
    first: (suspend (SvgPart) -> ImageBitmap?)? = null,
) {
    var area by remember { mutableStateOf(IntSize.Zero) }
    val most = if (pixels == null) if (sharpen == null) 8f else 20f else mostZoom(area, pixels)
    var sharp by remember { mutableStateOf<Pair<Rect, ImageBitmap>?>(null) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val tap by rememberUpdatedState(onTap)
    var tooSlow by remember { mutableStateOf(false) }
    if (sharpen != null && photo != null && !tooSlow) LaunchedEffect(scale, offset, area, photo) {
        // Not while fingers are still moving.
        delay(150)
        val seen = seenPart(area, photo.width.toFloat() / photo.height, scale, offset) ?: return@LaunchedEffect
        // One part that fails is enough: the enlarged picture stays, without another wait at each movement.
        first?.invoke(seen.second)?.let { sharp = seen.first to it }
        val part = sharpen(seen.second)
        if (part == null) tooSlow = true else sharp = seen.first to part
    }
    val scrim = Color.Black.copy(alpha = 0.65f)
    // The same space whether or not the bars are hidden, so the controls do not jump.
    val insets = WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Box(
            Modifier.fillMaxSize().clipToBounds().testTag("photo").onSizeChanged { area = it }
                .pointerInput(most) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, most)
                        val limit = Offset(this.size.width * (scale - 1) / 2f, this.size.height * (scale - 1) / 2f)
                        offset = Offset(
                            (offset.x + pan.x).coerceIn(-limit.x, limit.x),
                            (offset.y + pan.y).coerceIn(-limit.y, limit.y),
                        )
                    }
                }
                // Cancelled by a drag or a pinch, which the detector above consumes.
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { tap() },
                        onDoubleTap = {
                            scale = if (scale > 1f) 1f else 3f
                            offset = Offset.Zero
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            if (photo == null) CircularProgressIndicator(color = Color.White)
            else Image(
                photo, "Picture: $name",
                Modifier.fillMaxSize().graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                }.drawWithContent {
                    drawContent()
                    val (place, picture) = sharp ?: return@drawWithContent
                    if (scale > 1f) withTransform({
                        translate(place.left, place.top)
                        scale(place.width / picture.width, place.height / picture.height, Offset.Zero)
                    }) { drawImage(picture) }
                },
                contentScale = ContentScale.Fit,
            )
        }
        if (!controls) return@Box
        Row(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().background(scrim)
                .windowInsetsPadding(insets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose, Modifier.size(48.dp)) { Icon(Icons.Default.Close, "Close", tint = Color.White) }
            Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                Text(shortName(name), color = Color.White, maxLines = 2)
                Text((if (raw) "RAW, " else "") + formatSize(size), color = Color.White, style = MaterialTheme.typography.labelSmall)
            }
        }
        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(scrim)
                .windowInsetsPadding(insets.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)),
        ) {
            Control("Reply", Icons.AutoMirrored.Filled.Reply, actions.onReply)
            Control("Save", Icons.Default.Download, actions.onSave)
            if (sharpen != null && pixels == null || raw) Control("Open in another app", Icons.AutoMirrored.Filled.OpenInNew, actions.onOpenElsewhere)
            large?.let { (label, icon, run) -> Control(label, icon, run) }
            Control("Info", Icons.Default.Info, actions.onInfo)
            Control("Delete from this device", Icons.Default.Delete, actions.onDelete)
        }
    }
}

/** Enough to see each pixel of a photo as a small square, and at least as much as for a small one. */
internal fun mostZoom(area: IntSize, pixels: IntSize): Float {
    if (area.width <= 0 || area.height <= 0) return 8f
    val fitted = minOf(area.width.toFloat(), area.height * pixels.width.toFloat() / pixels.height)
    return (2 * pixels.width / fitted).coerceIn(8f, 200f)
}

/**
 * What an [area] shows of a picture with this [ratio] that was fitted into it and then enlarged about
 * its middle: its place in the area before enlarging, and the same part for drawing it anew.
 */
internal fun seenPart(area: IntSize, ratio: Float, scale: Float, offset: Offset): Pair<Rect, SvgPart>? {
    if (scale <= 1f || area.width <= 0 || area.height <= 0) return null
    val width = minOf(area.width.toFloat(), area.height * ratio)
    val height = width / ratio
    val middle = Offset(area.width / 2f, area.height / 2f)
    val whole = Rect(middle - Offset(width / 2, height / 2), Size(width, height))
    val corner = middle - (middle + offset) / scale
    val seen = whole.intersect(Rect(corner, Size(area.width / scale, area.height / scale)))
    if (seen.width <= 0 || seen.height <= 0) return null
    return seen to SvgPart(
        (seen.left - whole.left) / width, (seen.top - whole.top) / height,
        (seen.right - whole.left) / width, (seen.bottom - whole.top) / height,
        (seen.width * scale).roundToInt().coerceIn(1, SvgDrawing.MAX_SIDE),
        (seen.height * scale).roundToInt().coerceIn(1, SvgDrawing.MAX_SIDE),
    )
}

@Composable
internal fun RowScope.Control(label: String, icon: ImageVector, onClick: () -> Unit) {
    Column(
        Modifier.weight(1f).clickable(role = Role.Button, onClick = onClick).heightIn(min = 56.dp).padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, tint = Color.White)
        Text(label, color = Color.White, style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
    }
}
