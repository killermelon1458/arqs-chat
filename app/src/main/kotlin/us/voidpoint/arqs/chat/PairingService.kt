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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import us.voidpoint.arqs.chat.runtime.engine.RoomChatEngine

/**
 * Keeps the app running from the approval of a pairing until the other phone has answered, or while a
 * link is being fixed, for some minutes at most. Without it both phones stop talking to the server as soon as their screens go off,
 * and the last step waits until someone turns them on.
 */
class PairingService : Service() {
    private val scope = MainScope()
    private var work: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val engine get() = (application as ChatApplication).engine

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "arqs-chat:pairing")
            .apply { setReferenceCounted(false) }.also { wakeLock = it }
        // It lets go by itself, whatever happens to this service.
        lock.acquire(MAX_MS)
        if (work?.isActive != true) {
            engine.setFinishingPairing(true)
            work = scope.launch {
                do {
                    waitForTheEnd()
                    // The own name still has to leave, which is what the other phone waits for.
                    delay(LINGER_MS)
                } while ((engine.unfinished.value ?: 0) > System.currentTimeMillis())
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun waitForTheEnd() {
        while (true) {
            val until = engine.unfinished.value ?: return
            val left = until - System.currentTimeMillis()
            if (left <= 0) return
            withTimeoutOrNull(left) { engine.unfinished.first { it != until } }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        engine.setFinishingPairing(false)
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Finishing a pairing", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle(if (engine.finishingPairing.value == null) "Fixing a link" else "Pairing is not finished yet")
            .setContentText("Open ARQS Chat on the other phone to finish.")
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val CHANNEL = "pairing"
        /** Distinct from the other notifications; see [TransferService] and [PlaybackService]. */
        private const val NOTIFICATION = 7
        private const val LINGER_MS = 20_000L
        private const val MAX_MS = 15 * 60_000L

        /** Call once, when the process's engine is made. The approval is given on screen, so it may start. */
        fun follow(context: Context, engine: RoomChatEngine) {
            val app = context.applicationContext
            CoroutineScope(Dispatchers.Main.immediate).launch {
                engine.loaded.first { it }
                engine.unfinished.map { it != null }.distinctUntilChanged().collect { waiting ->
                    if (!waiting) return@collect
                    try {
                        app.startForegroundService(Intent(app, PairingService::class.java))
                    } catch (_: RuntimeException) {
                        // Refused from the background; the next visible start or scheduled job goes on.
                    }
                }
            }
        }
    }
}
