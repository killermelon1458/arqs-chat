package us.voidpoint.arqs.chat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder

/**
 * Android's media controls in the notification and on the lock screen, and a foreground service
 * while something plays. Used only with "Keep playing in the background" on. A paused notification
 * can be swiped away, which stops playback.
 */
class PlaybackService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = this
        val playback = Playback.of(this)
        // Required after a foreground start, also when the service then stops at once.
        foreground(playback)
        when (intent?.action) {
            TOGGLE -> playback.toggle()
            CLOSE -> playback.stop()
        }
        show(playback)
        return START_NOT_STICKY
    }

    /** Swiping the app away from the recent apps stops playback. Transfers and delivery go on. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Playback.of(this).stop()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        if (running === this) running = null
        super.onDestroy()
    }

    private fun foreground(playback: Playback) {
        createChannel(this)
        // Refused from some background states; the notification is then only updated.
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION, notification(this, playback), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION, notification(this, playback))
            }
        }
        if (started.isFailure) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(this, playback))
        }
    }

    private fun show(playback: Playback) {
        val manager = getSystemService(NotificationManager::class.java)
        if (playback.current == null || !playback.background) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            manager.cancel(NOTIFICATION)
            running = null
            stopSelf()
        } else if (playback.view.wanted) {
            foreground(playback)
        } else {
            stopForeground(STOP_FOREGROUND_DETACH)
            manager.notify(NOTIFICATION, notification(this, playback))
        }
    }

    companion object {
        const val CHANNEL = "playback"
        /** Distinct from the other notifications. */
        const val NOTIFICATION = 4
        const val TOGGLE = "us.voidpoint.arqs.chat.playback.TOGGLE"
        const val CLOSE = "us.voidpoint.arqs.chat.playback.CLOSE"

        private var running: PlaybackService? = null

        /** Makes the notification match what the player does. */
        fun update(context: Context, playback: Playback) {
            running?.let { return it.show(playback) }
            val manager = context.getSystemService(NotificationManager::class.java)
            val shown = manager.activeNotifications.any { it.id == NOTIFICATION }
            when {
                playback.current == null || !playback.background -> if (shown) manager.cancel(NOTIFICATION)
                playback.view.wanted -> try {
                    context.startForegroundService(Intent(context, PlaybackService::class.java))
                } catch (_: RuntimeException) {
                    if (shown) manager.notify(NOTIFICATION, notification(context, playback))
                }
                shown -> manager.notify(NOTIFICATION, notification(context, playback))
            }
        }

        private fun createChannel(context: Context) =
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Playback", NotificationManager.IMPORTANCE_LOW),
            )

        private fun notification(context: Context, playback: Playback): Notification {
            createChannel(context)
            val (title, under) = playback.names()
            val playing = playback.view.wanted
            fun service(action: String, start: Boolean = false): PendingIntent {
                val intent = Intent(context, PlaybackService::class.java).setAction(action)
                val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                return if (start) PendingIntent.getForegroundService(context, 1, intent, flags)
                else PendingIntent.getService(context, 0, intent, flags)
            }
            fun action(icon: Int, label: String, intent: PendingIntent) =
                Notification.Action.Builder(Icon.createWithResource(context, icon), label, intent).build()
            val open = PendingIntent.getActivity(
                context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
            val style = Notification.MediaStyle().setShowActionsInCompactView(0, 1)
            playback.token?.let(style::setMediaSession)
            return Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(title)
                .setContentText(under)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .setDeleteIntent(service(CLOSE))
                .addAction(
                    if (playing) action(android.R.drawable.ic_media_pause, "Pause", service(TOGGLE))
                    else action(android.R.drawable.ic_media_play, "Play", service(TOGGLE, start = true)),
                )
                .addAction(action(android.R.drawable.ic_menu_close_clear_cancel, "Close", service(CLOSE)))
                .setStyle(style)
                .build()
        }
    }
}
