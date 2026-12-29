package us.voidpoint.arqs.chat

import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.ui.logic.Clip
import us.voidpoint.arqs.chat.ui.logic.Positions

private const val TICK_MS = 250L
private const val BACKGROUND = "background"
private const val CLOSE_ACTION = "close"

/** What the player shows now. */
class PlayerView {
    var playing by mutableStateOf(false)
    /** It plays, or will once it is ready. */
    var wanted by mutableStateOf(false)
    var position by mutableLongStateOf(0L)
    var duration by mutableLongStateOf(0L)
    var seekable by mutableStateOf(false)
    var ratio by mutableFloatStateOf(16f / 9f)
    var failed by mutableStateOf(false)
    var pictureUnplayable by mutableStateOf(false)
    var soundUnplayable by mutableStateOf(false)
}

/**
 * The one player of the process, so that only one thing plays at a time. It pauses for calls and
 * when headphones are disconnected, takes headset buttons through a media session while a clip is
 * loaded, and remembers where each clip was left. Use on the main thread only.
 */
class Playback private constructor(private val app: Context) {
    private val preferences = app.getSharedPreferences("arqs-chat-playback", Context.MODE_PRIVATE)
    val positions = Positions(preferences)
    private val main = Handler(Looper.getMainLooper())
    private var session: MediaSession? = null

    var current by mutableStateOf<Clip?>(null)
        private set
    var player by mutableStateOf<ExoPlayer?>(null)
        private set
    var view by mutableStateOf(PlayerView())
        private set

    /** The "Keep playing in the background" setting. */
    var background by mutableStateOf(preferences.getBoolean(BACKGROUND, false))
        private set

    /** Whether names may be shown outside the app: the notification previews setting. */
    var showNames = false
        set(value) {
            if (field == value) return
            field = value
            report()
            PlaybackService.update(app, this)
        }

    fun keepInBackground(on: Boolean) {
        preferences.edit().putBoolean(BACKGROUND, on).apply()
        background = on
        if (on) PlaybackService.update(app, this) else stop()
    }

    /** Puts [clip] in the player at the place it was left, unless it is there already. */
    fun load(clip: Clip, file: File, play: Boolean) {
        if (current == clip && (player != null || view.failed)) return
        stop()
        val shows = PlayerView()
        view = shows
        current = clip
        val made = runCatching { newPlayer(file, shows) }.getOrNull()
        if (made == null) {
            shows.failed = true
            return
        }
        player = made
        session = newSession()
        val from = positions.at(clip.key)
        shows.position = from
        made.seekTo(from)
        made.playWhenReady = play
        made.prepare()
        changed()
    }

    fun play() {
        val player = player ?: return
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        player.play()
    }

    fun pause() {
        player?.pause()
    }

    fun toggle() = if (view.wanted) pause() else play()

    fun seek(to: Long) {
        val player = player ?: return
        player.seekTo(to)
        view.position = to
        current?.let { positions.keep(it.key, to, player.duration) }
        report()
    }

    fun startOver() {
        seek(0)
        current?.let { positions.remove(it.key) }
    }

    fun stop() {
        save()
        main.removeCallbacks(tick)
        // Cleared first, so that nothing the old player still reports counts.
        val old = player
        player = null
        old?.release()
        session?.release()
        session = null
        current = null
        view = PlayerView()
        PlaybackService.update(app, this)
    }

    fun close(clip: Clip) {
        if (current == clip) stop()
    }

    /** The app is no longer on screen. */
    fun appHidden() {
        if (!background) stop()
    }

    /** The chat holding an audio player was left. */
    fun left(conversation: ConversationId) {
        val clip = current ?: return
        if (!background && !clip.video && clip.conversation == conversation) stop()
    }

    /** These clips are deleted from this device. */
    fun forget(prefix: String) {
        if (current?.key?.startsWith(prefix) == true) stop()
        positions.removeAll(prefix)
    }

    private fun save() {
        val clip = current ?: return
        val player = player ?: return
        // A file that fails keeps the place it had.
        if (view.failed || player.playerError != null) return
        if (player.playbackState == Player.STATE_ENDED) positions.remove(clip.key)
        else positions.keep(clip.key, player.currentPosition, player.duration)
    }

    private fun refresh() {
        val player = player ?: return
        view.position = player.currentPosition
        view.duration = player.duration.coerceAtLeast(0)
        view.seekable = player.isCurrentMediaItemSeekable
    }

    private val tick = object : Runnable {
        override fun run() {
            val before = view.position
            refresh()
            // Kept about once a second, so that a sudden end of the process loses little.
            if (before / 1000 != view.position / 1000) save()
            if (view.wanted) main.postDelayed(this, TICK_MS)
        }
    }

    /** Playing, pausing or finishing: what follows from it. */
    private fun changed() {
        val player = player ?: return
        view.wanted = player.playWhenReady && player.playbackState != Player.STATE_ENDED
        view.playing = player.isPlaying
        refresh()
        save()
        main.removeCallbacks(tick)
        if (view.wanted) main.postDelayed(tick, TICK_MS)
        report()
        PlaybackService.update(app, this)
    }

    /**
     * A player that reads this one file and nothing else: a progressive source over a file reader has
     * no way to a network, follows no playlist and loads no subtitles from outside.
     */
    private fun newPlayer(file: File, shows: PlayerView): ExoPlayer {
        val player = ExoPlayer.Builder(app, DefaultRenderersFactory(app).setEnableDecoderFallback(true)).build()
        val movie = current?.video == true
        player.setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(if (movie) C.AUDIO_CONTENT_TYPE_MOVIE else C.AUDIO_CONTENT_TYPE_MUSIC).build(),
            true,
        )
        player.setHandleAudioBecomingNoisy(true)
        player.setWakeMode(C.WAKE_MODE_LOCAL)
        player.trackSelectionParameters =
            player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) = changed()
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = changed()

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) player.pause()
                changed()
            }

            // A call or another app took the sound: stay paused until the user says otherwise.
            override fun onPlaybackSuppressionReasonChanged(reason: Int) {
                if (reason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS) player.pause()
            }

            override fun onPlayerError(error: PlaybackException) {
                shows.failed = true
                player.pause()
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

    private fun newSession() = MediaSession(app, "playback").apply {
        setCallback(object : MediaSession.Callback() {
            override fun onPlay() = play()
            override fun onPause() = pause()
            override fun onSeekTo(pos: Long) = seek(pos)
            override fun onStop() = this@Playback.stop()
            override fun onCustomAction(action: String, extras: android.os.Bundle?) {
                if (action == CLOSE_ACTION) this@Playback.stop()
            }
        }, main)
        isActive = true
    }

    /** The name shown outside the app and the line under it. */
    fun names(): Pair<String, String> {
        val clip = current
        val kind = if (clip?.video == true) "Video" else "Audio"
        return if (clip != null && showNames) clip.name to clip.chat else "ARQS Chat" to kind
    }

    val token: MediaSession.Token? get() = session?.sessionToken

    private fun report() {
        val session = session ?: return
        val (title, under) = names()
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, under)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, view.duration)
                .build(),
        )
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP,
                )
                .addCustomAction(CLOSE_ACTION, "Close", android.R.drawable.ic_menu_close_clear_cancel)
                .setState(
                    if (view.wanted) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    view.position, 1f,
                ).build(),
        )
    }

    companion object {
        @Volatile private var instance: Playback? = null

        fun of(context: Context): Playback {
            val app = context.applicationContext
            return instance?.takeIf { it.app === app } ?: Playback(app).also { instance = it }
        }
    }
}
