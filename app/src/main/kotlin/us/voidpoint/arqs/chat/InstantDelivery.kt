package us.voidpoint.arqs.chat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/** The "Instant delivery" setting. Off unless the user turns it on. */
object InstantDelivery {
    private const val PREFERENCES = "arqs-chat-delivery"
    private const val ENABLED = "instant"

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun enabled(context: Context) = preferences(context).getBoolean(ENABLED, false)

    /** Whether the user has chosen either way, so that it is not offered again. */
    fun answered(context: Context) = preferences(context).contains(ENABLED)

    /** Records the choice without starting or stopping anything. */
    fun remember(context: Context, on: Boolean) = preferences(context).edit().putBoolean(ENABLED, on).apply()

    fun set(context: Context, on: Boolean) {
        remember(context, on)
        if (on) start(context)
        else context.stopService(Intent(context, InstantDeliveryService::class.java))
    }

    /** Refused by the system from some background states; the next visible start repeats it. */
    fun start(context: Context) {
        try {
            context.startForegroundService(Intent(context, InstantDeliveryService::class.java))
        } catch (_: RuntimeException) {
        }
    }
}

/**
 * Keeps the engine polling while the app is not visible. Its type is `specialUse`: unlike
 * `dataSync` it has no daily time limit on Android 15 and may be started after a restart. The wake
 * lock keeps the poll loop's timers running while the screen is off.
 */
class InstantDeliveryService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Required after startForegroundService even when the service then stops.
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION, notification())
            }
        } catch (_: RuntimeException) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!InstantDelivery.enabled(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "arqs-chat:instant")
                .apply { acquire() }
        }
        (application as ChatApplication).engine.setInstantDelivery(true)
        return START_STICKY
    }

    override fun onDestroy() {
        (application as ChatApplication).engine.setInstantDelivery(false)
        wakeLock?.release()
        wakeLock = null
        super.onDestroy()
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Instant delivery", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle("Instant delivery is on")
            .setContentText("Waiting for messages")
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .build()
    }

    private companion object {
        const val CHANNEL = "instant"
        /** Distinct from the message notifications, which use 1. */
        const val NOTIFICATION = 2
    }
}

/** Resumes instant delivery after a device restart or an app update. */
class InstantDeliveryRestarter : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        // Making the engine resumes an unfinished transfer while the system still allows a start.
        (context.applicationContext as ChatApplication).engine
        if (InstantDelivery.enabled(context)) InstantDelivery.start(context)
    }
}
