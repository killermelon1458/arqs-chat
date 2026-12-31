package us.voidpoint.arqs.chat.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import us.voidpoint.arqs.chat.Playback
import us.voidpoint.arqs.chat.ui.logic.*

/** The player of an audio message inside its bubble. */
@Composable
fun AudioPlayer(model: AppViewModel, clip: Clip) {
    val context = LocalContext.current
    val playback = remember(context) { Playback.of(context) }
    val scope = rememberCoroutineScope()
    val key = PhotoKey(clip.conversation, clip.message, clip.direction)
    val length by produceState(model.videos.peek(key)?.durationMs, key) { value = model.videos.get(key)?.durationMs }
    val loaded = playback.current == clip
    val view = playback.view
    val position = if (loaded) view.position else playback.positions.at(clip.key)
    val duration = (if (loaded && view.duration > 0) view.duration else length) ?: 0

    /** [play] starts it; without, it is only put in the player to be moved in. */
    fun load(play: Boolean, then: () -> Unit = {}) {
        scope.launch {
            val file = model.engine.file(clip.conversation, clip.message, clip.direction)
            if (file == null) {
                model.message = "This file is no longer stored here."
            } else {
                playback.load(clip, file, play)
                then()
            }
        }
    }
    AudioControls(
        playing = loaded && view.wanted,
        position = position,
        duration = duration,
        failed = loaded && view.failed,
        onPlayPause = { if (loaded) playback.toggle() else load(play = true) },
        onSeek = { to -> if (loaded) playback.seek(to) else load(play = false) { playback.seek(to) } },
        onStartOver = { if (loaded) playback.startOver() else load(play = false) { playback.startOver() } },
    )
}

@Composable
fun AudioControls(
    playing: Boolean,
    position: Long,
    duration: Long,
    failed: Boolean,
    onPlayPause: () -> Unit,
    onSeek: (Long) -> Unit,
    onStartOver: () -> Unit,
) {
    var dragged by remember { mutableStateOf<Float?>(null) }
    Column(Modifier.width(260.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onPlayPause, Modifier.size(48.dp)) {
                Icon(
                    if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                    if (playing) "Pause" else "Play",
                )
            }
            Slider(
                dragged ?: if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f,
                { dragged = it },
                Modifier.weight(1f).semantics { contentDescription = "Position in audio" },
                enabled = duration > 0 && !failed,
                // Material's own is too close to the message bubbles.
                colors = SliderDefaults.colors(inactiveTrackColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)),
                onValueChangeFinished = {
                    dragged?.let { onSeek((it * duration).toLong()) }
                    dragged = null
                },
            )
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val at = dragged?.let { (it * duration).toLong() } ?: position
            Text(
                formatDuration(at) + " / " + if (duration > 0) formatDuration(duration) else "–:––",
                Modifier.weight(1f).padding(start = 12.dp), style = MaterialTheme.typography.labelSmall,
            )
            if (position >= 1_000 && !failed) TextButton(onClick = onStartOver) { Label("Start over") }
        }
        if (failed) Text("This phone cannot play this audio.", style = MaterialTheme.typography.bodySmall)
    }
}
