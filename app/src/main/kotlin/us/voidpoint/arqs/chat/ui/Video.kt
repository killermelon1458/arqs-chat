package us.voidpoint.arqs.chat.ui

import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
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
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import java.io.File
import kotlinx.coroutines.delay
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

/** What the player shows now. */
private class Playing {
    var playing by mutableStateOf(false)
    var position by mutableLongStateOf(0L)
    var duration by mutableLongStateOf(0L)
    var seekable by mutableStateOf(false)
    var ratio by mutableFloatStateOf(16f / 9f)
    var failed by mutableStateOf(false)
    var pictureUnplayable by mutableStateOf(false)
    var soundUnplayable by mutableStateOf(false)
}

/**
 * A player that reads this one file and nothing else: a progressive source over a file reader has no
 * way to a network, follows no playlist and loads no subtitles from outside.
 */
private fun newPlayer(context: android.content.Context, file: File, shows: Playing): ExoPlayer {
    val player = ExoPlayer.Builder(context, DefaultRenderersFactory(context).setEnableDecoderFallback(true)).build()
    player.setAudioAttributes(
        AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true,
    )
    player.setHandleAudioBecomingNoisy(true)
    player.trackSelectionParameters =
        player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
    player.addListener(object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            shows.playing = isPlaying
        }

        // A call or another app took the sound: stay paused until the user says otherwise.
        override fun onPlaybackSuppressionReasonChanged(reason: Int) {
            if (reason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS) player.pause()
        }

        override fun onPlayerError(error: PlaybackException) {
            shows.failed = true
        }

        override fun onTracksChanged(tracks: Tracks) {
            fun unplayable(type: Int) = tracks.containsType(type) && !tracks.isTypeSupported(type)
            shows.pictureUnplayable = unplayable(C.TRACK_TYPE_VIDEO)
            shows.soundUnplayable = unplayable(C.TRACK_TYPE_AUDIO)
        }

        override fun onVideoSizeChanged(size: VideoSize) {
            if (size.width > 0 && size.height > 0) {
                shows.ratio = size.width * size.pixelWidthHeightRatio / size.height
            }
        }
    })
    player.setMediaSource(
        ProgressiveMediaSource.Factory(FileDataSource.Factory())
            .createMediaSource(MediaItem.fromUri(Uri.fromFile(file))),
    )
    return player
}

private const val CONTROLS_MS = 5_000L

/** A media session for this player alone. [wanted] hears what a button asked for. */
private fun mediaButtons(context: android.content.Context, player: ExoPlayer, wanted: (Boolean) -> Unit): MediaSession {
    val session = MediaSession(context, "video")
    fun report() = session.setPlaybackState(
        PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)
            .setState(
                if (player.isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                player.currentPosition, 1f,
            ).build(),
    )
    session.setCallback(object : MediaSession.Callback() {
        override fun onPlay() {
            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
            wanted(true)
            player.play()
        }

        override fun onPause() {
            wanted(false)
            player.pause()
        }
    })
    player.addListener(object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            report()
        }
    })
    report()
    session.isActive = true
    return session
}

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
    var file by remember { mutableStateOf<File?>(null) }
    var missing by remember { mutableStateOf(false) }
    LaunchedEffect(messageKey(message)) {
        file = model.engine.file(conversation, message.id, message.direction)
        missing = file == null
    }
    Window(onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        var shown by rememberSaveable { mutableStateOf(true) }
        var position by rememberSaveable { mutableLongStateOf(0L) }
        var wanted by rememberSaveable { mutableStateOf(true) }
        val shows = remember { Playing() }
        var player by remember { mutableStateOf<ExoPlayer?>(null) }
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
                if (event == Lifecycle.Event.ON_STOP) {
                    // Coming back finds it paused where it was.
                    wanted = false
                    started = false
                }
            }
            owner.lifecycle.addObserver(observer)
            onDispose { owner.lifecycle.removeObserver(observer) }
        }
        val source = file
        if (started && source != null) {
            DisposableEffect(source) {
                val made = runCatching { newPlayer(context.applicationContext, source, shows) }.getOrNull()
                if (made == null) shows.failed = true
                made?.seekTo(position)
                made?.playWhenReady = wanted
                made?.prepare()
                player = made
                // Headphone and Bluetooth buttons reach the player through this while it is open.
                val session = made?.let { mediaButtons(context, it) { play -> wanted = play } }
                onDispose {
                    made?.let {
                        position = it.currentPosition
                        wanted = wanted && it.playWhenReady
                        it.release()
                    }
                    session?.release()
                    player = null
                    shows.playing = false
                }
            }
        }
        LaunchedEffect(player) {
            val current = player ?: return@LaunchedEffect
            while (true) {
                shows.position = current.currentPosition
                shows.duration = current.duration.coerceAtLeast(0)
                shows.seekable = current.isCurrentMediaItemSeekable
                delay(250)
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
            player?.pause()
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
                player?.let {
                    wanted = !it.playWhenReady || it.playbackState == Player.STATE_ENDED
                    if (it.playbackState == Player.STATE_ENDED) it.seekTo(0)
                    it.playWhenReady = wanted
                }
                shown = true
            },
            onSeek = {
                player?.seekTo(it)
                shows.position = it
                shown = true
            },
            onOpenElsewhere = openElsewhere,
            actions = actions,
            onClose = onClose,
        ) {
            val current = player
            if (current != null) {
                key(current) {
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
