package us.voidpoint.arqs.chat.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.BuildConfig
import us.voidpoint.arqs.chat.Playback
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.contract.Direction
import us.voidpoint.arqs.chat.contract.MessageId
import us.voidpoint.arqs.chat.ui.logic.Clip
import us.voidpoint.arqs.chat.ui.logic.formatDuration

const val VOICE_NAME = "Voice message.m4a"
const val VOICE_TYPE = "audio/mp4"

/** AAC in an MP4 file, which every supported Android version records and plays; about half a megabyte a minute. */
private const val BITS_PER_SECOND = 64_000
private const val SAMPLES_PER_SECOND = 44_100

/** Recording does not start with less room than this, and leaves this much. */
private const val SPARE_BYTES = 20L * 1024 * 1024

/**
 * Recordings that were not sent yet, one directory for each chat, so that they are still there when
 * the app was ended meanwhile. The name of a file is the ID it will be sent under.
 */
class VoiceFiles(context: Context) {
    private val root = File(context.applicationContext.noBackupFilesDir, "voice")

    fun create(conversation: ConversationId, id: UUID) =
        File(root, conversation.value.toString()).run { mkdirs(); File(this, "$id.m4a") }

    fun waiting(conversation: ConversationId): List<Pair<UUID, File>> =
        File(root, conversation.value.toString()).listFiles().orEmpty().sortedBy { it.lastModified() }.mapNotNull { file ->
            runCatching { UUID.fromString(file.nameWithoutExtension) }.getOrNull()?.let { it to file }
        }

    /** After a deletion, by the beginning of the keys of what was deleted; see [us.voidpoint.arqs.chat.ui.logic.Clip]. */
    fun forget(prefix: String) {
        if (prefix.isEmpty()) root.deleteRecursively()
        else if (prefix.indexOf('/') == prefix.length - 1) File(root, prefix.dropLast(1)).deleteRecursively()
    }
}

/** The length of a recording, or null when it holds no sound that can be played. */
internal fun recordedMs(file: File): Long? = runCatching {
    val reader = MediaMetadataRetriever()
    try {
        reader.setDataSource(file.path)
        reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 }
    } finally {
        reader.release()
    }
}.getOrNull()

class Recording(val conversation: ConversationId, val id: UUID, val file: File, val startedAt: Long)

/** The one recording of the app. Use on the main thread only. */
class VoiceRecorder(private val app: Context) {
    private val audio = app.getSystemService(AudioManager::class.java)
    private var recorder: MediaRecorder? = null
    private var focus: AudioFocusRequest? = null
    private var whenKept: (Recording) -> Unit = {}

    var current by mutableStateOf<Recording?>(null)
        private set

    /** Null when it records; otherwise what to tell the user. It also ends by itself, for a call for example. */
    fun start(conversation: ConversationId, maxBytes: Long, onKept: (Recording) -> Unit): String? {
        if (current != null) return null
        val files = VoiceFiles(app)
        val id = UUID.randomUUID()
        val file = files.create(conversation, id)
        val room = file.parentFile!!.usableSpace - SPARE_BYTES
        if (room <= 0) return "There is not enough free space to record."
        if (audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_IN_COMMUNICATION || !takeFocus()) {
            return "The microphone is in use, for example by a call."
        }
        @Suppress("DEPRECATION")
        val made = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(app) else MediaRecorder()
        val started = runCatching {
            made.setAudioSource(MediaRecorder.AudioSource.MIC)
            made.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            made.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            made.setAudioChannels(1)
            made.setAudioSamplingRate(SAMPLES_PER_SECOND)
            made.setAudioEncodingBitRate(BITS_PER_SECOND)
            made.setMaxFileSize(minOf(maxBytes, room))
            made.setOutputFile(file.path)
            made.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) stop()
            }
            made.setOnErrorListener { _, _, _ -> stop() }
            made.prepare()
            made.start()
        }
        if (started.isFailure) {
            made.release()
            file.delete()
            giveFocusBack()
            return "The microphone could not be used."
        }
        recorder = made
        whenKept = onKept
        current = Recording(conversation, id, file, SystemClock.elapsedRealtime())
        return null
    }

    /** Ends the recording and keeps it. */
    fun stop() {
        val recording = current ?: return
        // Throws when nothing was recorded yet. Then the file cannot be played, which is checked where it is kept.
        end()
        whenKept(recording)
    }

    fun discard() {
        val recording = current ?: return
        end()
        recording.file.delete()
    }

    private fun end() {
        runCatching { recorder?.stop() }
        recorder?.release()
        recorder = null
        current = null
        giveFocusBack()
    }

    /** Other sound pauses, and a call or another app that takes the sound ends the recording. */
    private fun takeFocus(): Boolean {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
            )
            .setOnAudioFocusChangeListener { change -> if (change < 0) stop() }
            .build()
        focus = request
        return (audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED).also { if (!it) focus = null }
    }

    private fun giveFocusBack() {
        focus?.let(audio::abandonAudioFocusRequest)
        focus = null
    }

    companion object {
        private var one: VoiceRecorder? = null

        fun of(context: Context) = one ?: VoiceRecorder(context.applicationContext).also { one = it }
    }
}

/** The microphone of a message box. */
class VoiceControls(
    /** When the recording under way began, by [SystemClock.elapsedRealtime]; null while there is none. */
    val since: Long?,
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    val onDiscard: () -> Unit,
)

/**
 * Recording for the message box of [conversation]; null in a build without it. A finished recording
 * waits in the box like a chosen file. It ends, and is kept, when the chat or the app is left.
 */
@Composable
fun rememberVoice(model: AppViewModel, conversation: ConversationId, enabled: Boolean = BuildConfig.VOICE): VoiceControls? {
    if (!enabled) return null
    val context = LocalContext.current
    val app = context.applicationContext
    val recorder = remember(app) { VoiceRecorder.of(app) }
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    suspend fun keep(id: UUID, file: File, tellShort: Boolean) {
        val length = withContext(Dispatchers.IO) { recordedMs(file).also { if (it == null) file.delete() } }
        if (length == null) {
            if (tellShort) model.message = "That recording was too short."
        } else if (!model.isAttached(conversation, id)) {
            model.attach(conversation, voiceAttachment(conversation, id, file, length))
        }
    }

    // What was recorded before the app was ended.
    LaunchedEffect(conversation) {
        for ((id, file) in withContext(Dispatchers.IO) { VoiceFiles(app).waiting(conversation) }) {
            if (recorder.current?.id != id && !model.isAttached(conversation, id)) keep(id, file, tellShort = false)
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { recorder.stop() }
    DisposableEffect(conversation) { onDispose { recorder.stop() } }

    fun begin() {
        scope.launch {
            val allowance = model.fileAllowance(conversation, VOICE_NAME, VOICE_TYPE) ?: return@launch
            if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
            Playback.of(app).pause()
            // Kept in the model's scope: this one ends with the chat, which is one of the ways a recording ends.
            recorder.start(conversation, allowance.maxBytes) { made ->
                model.keepRecording { keep(made.id, made.file, tellShort = true) }
            }?.let { model.message = it }
        }
    }

    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) begin()
        else model.message = "ARQS Chat may not use the microphone. You can allow it in Android's settings for this app."
    }
    return VoiceControls(
        recorder.current?.takeIf { it.conversation == conversation }?.startedAt,
        onStart = {
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) begin()
            else ask.launch(Manifest.permission.RECORD_AUDIO)
        },
        onStop = recorder::stop,
        onDiscard = recorder::discard,
    )
}

internal fun voiceAttachment(conversation: ConversationId, id: UUID, file: File, length: Long) = PendingAttachment(
    id, false, VOICE_NAME, VOICE_TYPE, file.length(), source = file, voice = Voice(conversation, length),
)

/** What the message box needs to play a recording before it is sent. */
class Voice(val conversation: ConversationId, val lengthMs: Long)

/** In place of the message box while recording. */
@Composable
fun RecordingBar(since: Long, onStop: () -> Unit, onDiscard: () -> Unit) {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    val time by produceState(0L, since) {
        while (true) {
            value = SystemClock.elapsedRealtime() - since
            delay(250)
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onDiscard, Modifier.size(56.dp)) { Icon(Icons.Default.Delete, "Delete recording") }
        Row(
            Modifier.weight(1f).semantics(mergeDescendants = true) { contentDescription = "Recording" },
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(12.dp).background(MaterialTheme.colorScheme.error, CircleShape))
            Text(formatDuration(time), style = MaterialTheme.typography.titleMedium)
        }
        FilledIconButton(onStop, Modifier.size(56.dp)) { Icon(Icons.Default.Stop, "Stop recording") }
    }
}

/** Plays a recording that waits in the message box. */
@Composable
internal fun VoicePreview(attachment: PendingAttachment, voice: Voice) {
    val context = LocalContext.current
    val playback = remember(context) { Playback.of(context) }
    val clip = remember(attachment.id) {
        Clip(voice.conversation, MessageId(attachment.id), Direction.Outgoing, 0, VOICE_NAME, "", video = false)
    }
    // Sent or deleted: the file goes, and the message has a player of its own.
    DisposableEffect(clip) {
        onDispose {
            playback.close(clip)
            playback.positions.remove(clip.key)
        }
    }
    val loaded = playback.current == clip
    val playing = loaded && playback.view.wanted
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(
            { if (loaded) playback.toggle() else attachment.source?.let { playback.load(clip, it, play = true) } },
            Modifier.size(48.dp),
        ) {
            if (playing) Icon(Icons.Default.Pause, "Pause recording") else Icon(Icons.Default.PlayArrow, "Play recording")
        }
        val length = formatDuration(voice.lengthMs)
        Text(if (loaded) "${formatDuration(playback.view.position)} / $length" else "Voice message, $length")
    }
}
