package us.voidpoint.arqs.chat.ui

import android.graphics.BitmapFactory
import android.os.Build
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Info
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

data class PhotoKey(val conversation: ConversationId, val message: MessageId, val direction: Direction)

/** PNG, JPEG or WebP only. Bounds are checked before decoding, and one frame is decoded. */
suspend fun decodeImage(bytes: ByteArray, maxSide: Int): ImageBitmap? = withContext(Dispatchers.Default) {
    if (!looksLikeImage(bytes)) return@withContext null
    runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (!imageBoundsAllowed(bounds.outWidth, bounds.outHeight)) null
        else previewBitmap(bytes, maxSide)?.asImageBitmap()
    }.getOrNull() // includes running out of memory
}

/** The picture of a message, or null when it is not a displayable image. */
@Composable
fun rememberPhoto(model: AppViewModel, conversation: ConversationId, message: Message): ImageBitmap? {
    val attachment = message.attachment
    // A video is never a picture, and need not be read into memory to find that out.
    val video = canPlay(message)
    val key = PhotoKey(conversation, message.id, message.direction)
    val photo by produceState(model.photos.peek(key), key, attachment?.available) {
        value = if (attachment?.available == true && !video) model.photos.get(key) else null
    }
    return photo
}

class PhotoActions(val onReply: () -> Unit, val onSave: () -> Unit, val onInfo: () -> Unit, val onDelete: () -> Unit)

/** A full screen window of its own: Back closes it and the chat behind stays where it was. */
@Composable
fun PhotoViewer(
    model: AppViewModel,
    conversation: ConversationId,
    message: Message,
    actions: PhotoActions,
    onClose: () -> Unit,
) {
    val attachment = message.attachment ?: return
    val full by produceState<ImageBitmap?>(null, messageKey(message)) {
        value = model.engine.fileBytes(conversation, message.id, message.direction)?.let { decodeImage(it, 4096) }
    }
    Window(onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        var shown by rememberSaveable { mutableStateOf(true) }
        val exploring = rememberTouchExploration()
        val visible = shown || exploring
        ViewerWindow(visible)
        PhotoViewerContent(
            full, attachment.name, attachment.size, visible, { if (!exploring) shown = !shown }, actions, onClose,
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
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val tap by rememberUpdatedState(onTap)
    val scrim = Color.Black.copy(alpha = 0.65f)
    // The same space whether or not the bars are hidden, so the controls do not jump.
    val insets = WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Box(
            Modifier.fillMaxSize().clipToBounds().testTag("photo")
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 8f)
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
            if (photo == null) CircularProgressIndicator()
            else Image(
                photo, "Picture: $name",
                Modifier.fillMaxSize().graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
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
                Text(formatSize(size), color = Color.White, style = MaterialTheme.typography.labelSmall)
            }
        }
        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(scrim)
                .windowInsetsPadding(insets.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)),
        ) {
            Control("Reply", Icons.AutoMirrored.Filled.Reply, actions.onReply)
            Control("Save", Icons.Default.Download, actions.onSave)
            Control("Info", Icons.Default.Info, actions.onInfo)
            Control("Delete from this device", Icons.Default.Delete, actions.onDelete)
        }
    }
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
