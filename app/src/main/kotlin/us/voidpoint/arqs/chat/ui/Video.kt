package us.voidpoint.arqs.chat.ui

import android.os.Build
import android.view.SurfaceView
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import kotlinx.coroutines.delay
import us.voidpoint.arqs.chat.Playback
import us.voidpoint.arqs.chat.PlayerView
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

private const val CONTROLS_MS = 5_000L

/** A full screen player. Back closes it, and leaving the screen releases the player. */
@Composable
fun VideoViewer(
    model: AppViewModel,
    conversation: ConversationId,
    message: Message,
    actions: PhotoActions,
    onClose: () -> Unit,
) {
    val attachment = message.attachment ?: return
    val context = LocalContext.current
    val playback = remember(context) { Playback.of(context) }
    var file by remember { mutableStateOf<File?>(null) }
    var missing by remember { mutableStateOf(false) }
    LaunchedEffect(messageKey(message)) {
        file = model.engine.file(conversation, message.id, message.direction)
        missing = file == null
    }
    val chat = model.engine.conversations.value.find { it.id == conversation }?.title.orEmpty()
    val clip = Clip(conversation, message.id, message.direction, message.order, attachment.name, chat, video = true)
        .let { made -> playback.current?.takeIf { it.key == made.key } ?: made }
    Window(onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        var shown by rememberSaveable { mutableStateOf(true) }
        // Only the first opening starts by itself.
        var autoplay by rememberSaveable { mutableStateOf(true) }
        val loaded = playback.current == clip
        val shows = if (loaded) playback.view else remember { PlayerView() }
        val player = if (loaded) playback.player else null
        val exploring = rememberTouchExploration()
        val trouble = if (missing) "This file is no longer stored here."
        else videoTrouble(shows.failed, shows.pictureUnplayable, shows.soundUnplayable)
        // A finger on the controls, or selected text in them, keeps them up.
        var held by remember { mutableStateOf(false) }
        val visible = shown || held || exploring || missing || shows.failed

        val owner = LocalLifecycleOwner.current
        var started by remember { mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
        DisposableEffect(owner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_START) started = true
                if (event == Lifecycle.Event.ON_STOP) started = false
            }
            owner.lifecycle.addObserver(observer)
            // Closing the viewer stops it. An activity that is destroyed does not.
            onDispose {
                owner.lifecycle.removeObserver(observer)
                if (owner.lifecycle.currentState != Lifecycle.State.DESTROYED) playback.close(clip)
            }
        }
        val source = file
        LaunchedEffect(started, source, loaded) {
            if (started && source != null && !loaded) {
                playback.load(clip, source, autoplay)
                autoplay = false
            }
        }
        // Every press of a control starts the time again.
        LaunchedEffect(shown, held, exploring, shows.playing) {
            if (shown && !held && !exploring) {
                delay(CONTROLS_MS)
                shown = false
            }
        }

        val view = LocalView.current
        SideEffect {
            view.keepScreenOn = shows.playing
            val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            if (Build.VERSION.SDK_INT >= 28) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            val bars = WindowCompat.getInsetsController(window, view)
            bars.isAppearanceLightStatusBars = false
            bars.isAppearanceLightNavigationBars = false
            if (visible) bars.show(WindowInsetsCompat.Type.systemBars())
            else bars.hide(WindowInsetsCompat.Type.systemBars())
        }

        val openElsewhere = {
            val stored = file
            val type = attachment.mediaType.takeIf { it.startsWith("video/") } ?: "video/*"
            if (stored == null || !OpenFileProvider.openElsewhere(context, stored, attachment.name, type)) {
                model.message = "No app on this device can open that file."
            }
            playback.pause()
            Unit
        }
        VideoScreen(
            attachment.name, attachment.size, visible, trouble,
            shows.playing, shows.position, shows.duration, shows.seekable && !shows.failed,
            blocked = missing || shows.failed,
            onTap = { shown = !visible },
            onHeld = {
                if (held && !it) shown = true
                held = it
            },
            onPlayPause = {
                playback.toggle()
                shown = true
            },
            onSeek = {
                playback.seek(it)
                shown = true
            },
            onStartOver = {
                playback.startOver()
                shown = true
            },
            onOpenElsewhere = openElsewhere,
            actions = actions,
            onClose = onClose,
        ) {
            val current = player
            if (current != null) {
                key(current) {
                    // The player may outlive this view, and must not keep it.
                    DisposableEffect(Unit) { onDispose { current.clearVideoSurface() } }
                    AndroidView(
                        { SurfaceView(it).also(current::setVideoSurfaceView) },
                        // Unclipped, the surface clears the whole window and the chat shows through.
                        Modifier.aspectRatio(shows.ratio).clipToBounds().testTag("video"),
                    )
                }
            } else if (!missing && trouble == null && started) {
                CircularProgressIndicator()
            }
        }
    }
}

/** Reports whether a finger is on this, without taking the touch from what is inside. */
private fun Modifier.touching(changed: (Boolean) -> Unit) = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) changed(awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed })
    }
}

/** The controls lie on top of the picture, so that showing or hiding them does not move it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VideoScreen(
    name: String,
    size: Long,
    controls: Boolean,
    trouble: String?,
    playing: Boolean,
    position: Long,
    duration: Long,
    seekable: Boolean,
    blocked: Boolean,
    onTap: () -> Unit,
    onPlayPause: () -> Unit,
    onSeek: (Long) -> Unit,
    onOpenElsewhere: () -> Unit,
    actions: PhotoActions,
    onClose: () -> Unit,
    onHeld: (Boolean) -> Unit = {},
    onStartOver: () -> Unit = {},
    picture: @Composable () -> Unit,
) {
    val tap by rememberUpdatedState(onTap)
    val focus = LocalFocusManager.current
    // Selecting text gives its container the focus.
    var topFocus by remember { mutableStateOf(false) }
    var bottomFocus by remember { mutableStateOf(false) }
    var topTouch by remember { mutableStateOf(false) }
    var bottomTouch by remember { mutableStateOf(false) }
    val selecting = controls && (topFocus || bottomFocus)
    val held = selecting || controls && (topTouch || bottomTouch)
    val report by rememberUpdatedState(onHeld)
    LaunchedEffect(held) { report(held) }
    val selected by rememberUpdatedState(selecting)
    val scrim = Color.Black.copy(alpha = 0.65f)
    val insets = WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout)
    var dragged by remember { mutableStateOf<Float?>(null) }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Box(
            // A tap beside selected text lets it go, as elsewhere, before it does anything else.
            Modifier.fillMaxSize().pointerInput(Unit) {
                detectTapGestures { if (selected) focus.clearFocus() else tap() }
            },
            contentAlignment = Alignment.Center,
        ) { picture() }
        // What still plays is left in view; only its trouble is named, under the title.
        if (trouble != null && !blocked) {
            Text(
                trouble,
                Modifier.align(Alignment.TopCenter).fillMaxWidth()
                    .windowInsetsPadding(insets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    .padding(top = 76.dp).background(scrim).padding(12.dp),
                color = Color.White, textAlign = TextAlign.Center,
            )
        }
        if (trouble != null && blocked) {
            Column(
                Modifier.align(Alignment.Center).fillMaxWidth().background(scrim).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(trouble, color = Color.White, textAlign = TextAlign.Center)
                Button(onOpenElsewhere, Modifier.padding(top = 12.dp)) { Label("Open in another app") }
                Button(actions.onSave, Modifier.padding(top = 8.dp)) { Label("Save") }
            }
        }
        if (!controls) return@Box
        Row(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().background(scrim)
                .onFocusChanged { topFocus = it.hasFocus }.touching { topTouch = it }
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
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(scrim)
                .onFocusChanged { bottomFocus = it.hasFocus }.touching { bottomTouch = it }
                .windowInsetsPadding(insets.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)),
        ) {
            Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onPlayPause, Modifier.size(48.dp)) {
                    Icon(
                        if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                        if (playing) "Pause" else "Play", tint = Color.White,
                    )
                }
                IconButton(onClick = onStartOver, Modifier.size(48.dp), enabled = seekable) {
                    Icon(Icons.Default.Replay, "Start over", tint = Color.White)
                }
                val at = dragged?.let { (it * duration).toLong() } ?: position
                Text(formatDuration(at), color = Color.White, style = MaterialTheme.typography.labelSmall)
                Slider(
                    dragged ?: if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f,
                    { dragged = it },
                    Modifier.weight(1f).padding(horizontal = 8.dp).semantics { contentDescription = "Position in video" },
                    enabled = seekable && duration > 0,
                    onValueChangeFinished = {
                        dragged?.let { onSeek((it * duration).toLong()) }
                        dragged = null
                    },
                )
                Text(formatDuration(duration), color = Color.White, style = MaterialTheme.typography.labelSmall)
            }
            Row(Modifier.fillMaxWidth()) {
                Control("Reply", Icons.AutoMirrored.Filled.Reply, actions.onReply)
                Control("Save", Icons.Default.Download, actions.onSave)
                Control("Open in another app", Icons.AutoMirrored.Filled.OpenInNew, onOpenElsewhere)
                Control("Info", Icons.Default.Info, actions.onInfo)
                Control("Delete from this device", Icons.Default.Delete, actions.onDelete)
            }
        }
    }
}
