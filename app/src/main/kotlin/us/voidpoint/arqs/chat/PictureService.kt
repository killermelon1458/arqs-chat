package us.voidpoint.arqs.chat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import us.voidpoint.arqs.chat.runtime.platform.AndroidNotificationSink
import us.voidpoint.arqs.chat.ui.LargeState
import us.voidpoint.arqs.chat.ui.PhotoKey

/**
 * Keeps the app running while a very large picture is made ready, whatever the delivery setting. The tap that asked
 * for it starts this, and it ends with the work. Its notifications name neither the picture nor a person.
 */
class PictureService : Service() {
    private val scope = MainScope()
    private var work: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val pictures get() = (application as ChatApplication).largePictures

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTIFICATION, notification())
        } catch (_: RuntimeException) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == CANCEL) pictures?.cancelAll()
        if (work?.isActive != true) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "arqs-chat:picture").apply { acquire(MAX_MS) }
            work = scope.launch {
                while (pictures?.working == true) {
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
                    delay(1_000)
                }
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Preparing very large pictures", NotificationManager.IMPORTANCE_LOW),
        )
        val percent = pictures?.states?.value?.values?.firstNotNullOfOrNull { (it as? LargeState.Preparing)?.fraction }?.let { (it * 100).toInt() }
        val cancel = PendingIntent.getService(
            this, 0, Intent(this, PictureService::class.java).setAction(CANCEL), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle("Preparing a picture")
            .setContentText(percent?.let { "$it%" })
            .setProgress(100, percent ?: 0, percent == null)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(Notification.Action.Builder(null, "Cancel", cancel).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "picture"
        private const val READY_CHANNEL = "picture-ready"
        /** Distinct from the other notifications; see [TransferService], [PlaybackService] and [PairingService]. */
        private const val NOTIFICATION = 8
        private const val READY = 9
        private const val MAX_MS = 60 * 60_000L
        private const val CANCEL = "us.voidpoint.arqs.chat.picture.CANCEL"

        fun start(context: Context) {
            // Refused, it goes on for as long as the app is open.
            runCatching { context.startForegroundService(Intent(context, PictureService::class.java)) }
        }

        fun ready(context: Context, key: PhotoKey) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(READY_CHANNEL, "Picture ready", NotificationManager.IMPORTANCE_DEFAULT))
            val intent = Intent(context, NotificationOpen::class.java)
                .putExtra(AndroidNotificationSink.EXTRA_CONVERSATION_ID, key.conversation.value.toString())
                .putExtra(NotificationOpen.PICTURE, "${key.message.value}/${key.direction.name}")
            manager.notify(
                READY,
                Notification.Builder(context, READY_CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_menu_gallery)
                    .setContentTitle("Picture ready")
                    .setContentText("Tap to view it.")
                    .setAutoCancel(true)
                    .setContentIntent(
                        PendingIntent.getActivity(context, READY, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE),
                    )
                    .build(),
            )
        }

        fun clearReady(context: Context) = context.getSystemService(NotificationManager::class.java).cancel(READY)
    }
}
