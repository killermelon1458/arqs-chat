package us.voidpoint.arqs.chat

import android.os.Bundle
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import us.voidpoint.arqs.chat.contract.Command
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.contract.MessageId
import us.voidpoint.arqs.chat.files.transfer.TransferState as CoordinatorState
import us.voidpoint.arqs.chat.runtime.engine.RoomChatEngine
import us.voidpoint.arqs.chat.runtime.files.TransferItem
import us.voidpoint.arqs.chat.runtime.platform.AndroidNotificationSink
import us.voidpoint.arqs.chat.runtime.files.TransferActivity
import us.voidpoint.arqs.chat.ui.logic.Conditions
import us.voidpoint.arqs.chat.ui.logic.StallWatch
import us.voidpoint.arqs.chat.ui.logic.endingText

/** The latest background transfer stalls, kept so that they can be copied from Diagnostics. */
object TransferLog {
    private const val PREFERENCES = "arqs-chat-transfers"
    private const val LINES = "lines"
    private const val RUNNING = "running"
    private const val KEPT = 30
    private const val STEPS = "steps"
    private const val KEPT_STEPS = 80
    private const val FOLLOWED = "followed"

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    @Synchronized
    fun add(context: Context, line: String) {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val kept = (lines(context) + "$time $line").takeLast(KEPT)
        preferences(context).edit().putString(LINES, kept.joinToString("\n")).apply()
    }

    fun lines(context: Context): List<String> =
        preferences(context).getString(LINES, null)?.split('\n').orEmpty()

    /** The latest transfer steps with their times, kept apart so that they do not push out stalls. */
    @Synchronized
    fun step(context: Context, line: String) {
        val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val kept = (steps(context) + "$time $line").takeLast(KEPT_STEPS)
        preferences(context).edit().putString(STEPS, kept.joinToString("\n")).apply()
    }

    fun steps(context: Context): List<String> =
        preferences(context).getString(STEPS, null)?.split('\n').orEmpty()

    /** Set while a transfer is being held; still set at the next start if the app was killed. */
    fun running(context: Context, on: Boolean) = preferences(context).edit().putBoolean(RUNNING, on).apply()

    fun wasRunning(context: Context) = preferences(context).getBoolean(RUNNING, false)

    /** Transfers seen running, whose end has not been told yet. */
    fun followed(context: Context): Set<String> = preferences(context).getStringSet(FOLLOWED, null).orEmpty().toSet()

    fun follow(context: Context, ids: Set<String>) = preferences(context).edit().putStringSet(FOLLOWED, ids).apply()
}

/**
 * Keeps the app running while a file is being sent or received, whatever the delivery setting: the
 * service keeps the process, the wake lock its timers and the Wi-Fi lock the radio. It stops when
 * nothing has needed it for [LINGER_MS], which leaves time for the last confirmation to leave.
 */
class TransferService : Service() {
    private val scope = MainScope()
    private var work: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val engine get() = (application as ChatApplication).engine
    /** What the notification says now, so that another start does not put the placeholder back. */
    private var current: Notification? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION, current ?: notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION, current ?: notification())
            }
        } catch (_: RuntimeException) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (work?.isActive != true) {
            hold()
            engine.setBackgroundTransfer(true)
            work = scope.launch { watch() }
        }
        when (intent?.action) {
            PAUSE -> scope.launch { pauseAll() }
            CANCEL -> scope.launch { cancel(intent) }
        }
        return START_STICKY
    }

    private suspend fun watch() {
        val engine = engine
        engine.loaded.first { it }
        val stalls = StallWatch()
        var idleSince: Long? = null
        var described: String? = null
        while (true) {
            val activity = engine.refreshTransferActivity()
            val now = SystemClock.elapsedRealtime()
            stalls.tick(now, activity, engine.onScreen, conditions(engine, activity)).forEach { TransferLog.add(this, it) }
            TransferLog.running(this, activity.running)
            val items = engine.transferItems()
            announce(this, engine, items)
            val moving = if (activity.running) items.filter { it.moving } else emptyList()
            val first = moving.firstOrNull()
            val description = "${activity.running} ${activity.offered} ${activity.held} ${activity.paused} ${first?.messageId} " +
                "${first?.name} ${first?.contact} ${percent(first)} ${moving.size}"
            if (description != described) {
                described = description
                current = notification(activity, moving)
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION, current)
            }
            if (activity.running) {
                idleSince = null
            } else if (now - (idleSince ?: now.also { idleSince = it }) >= LINGER_MS) {
                break
            }
            delay(TICK_MS)
        }
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        engine.setBackgroundTransfer(false)
        TransferLog.running(this, false)
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
        wifiLock?.release()
        wifiLock = null
        wakeLock?.release()
        wakeLock = null
        super.onDestroy()
    }

    private fun hold() {
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "arqs-chat:transfer")
                .apply { acquire() }
        }
        if (wifiLock == null) {
            // Deprecated, but it is what keeps Wi-Fi awake with the screen off before Android 14.
            @Suppress("DEPRECATION")
            val mode = WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = getSystemService(WifiManager::class.java)
                ?.createWifiLock(mode, "arqs-chat:transfer")
                ?.apply { acquire() }
        }
    }

    private suspend fun pauseAll() {
        for (item in engine.transferItems().filter { it.moving }) {
            engine.submit(Command.PauseFile(ConversationId(UUID.fromString(item.conversationId)), MessageId(item.messageId)))
        }
    }

    private suspend fun cancel(intent: Intent) {
        val conversation = intent.getStringExtra(CONVERSATION) ?: return
        val message = intent.getStringExtra(MESSAGE) ?: return
        engine.submit(
            Command.CancelFile(ConversationId(UUID.fromString(conversation)), MessageId(UUID.fromString(message))),
        )
    }

    private fun conditions(engine: RoomChatEngine, activity: TransferActivity): Conditions {
        val power = getSystemService(PowerManager::class.java)
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        return Conditions(
            screenOn = power.isInteractive,
            instant = InstantDelivery.enabled(this),
            network = when {
                capabilities == null -> "none"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
                else -> "other"
            },
            doze = power.isDeviceIdleMode,
            powerSave = power.isPowerSaveMode,
            unrestrictedBattery = power.isIgnoringBatteryOptimizations(packageName),
            backgroundRestricted = Build.VERSION.SDK_INT >= 28 &&
                getSystemService(ActivityManager::class.java).isBackgroundRestricted,
            standbyBucket = if (Build.VERSION.SDK_INT >= 28) {
                getSystemService(UsageStatsManager::class.java)?.appStandbyBucket
            } else {
                null
            },
            problem = engine.diagnostics.value.problem?.what,
            wifiLock = wifiLock?.isHeld == true,
            traffic = activity.uploads + (engine.diagnostics.value.lastReceivedAt?.let {
                ", last received ${(System.currentTimeMillis() - it.toEpochMilli()) / 1000} s ago"
            } ?: ""),
        )
    }

    private fun percent(item: TransferItem?) = ((item?.fraction ?: 0f) * 100).toInt()

    private fun action(label: String, action: String, item: TransferItem?): Notification.Action {
        val intent = Intent(this, TransferService::class.java).setAction(action)
        item?.let { intent.putExtra(CONVERSATION, it.conversationId).putExtra(MESSAGE, it.messageId.toString()) }
        val pending = PendingIntent.getService(
            this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Action.Builder(null, label, pending).build()
    }

    /** The first moving transfer with its progress; names only when the items carry them. */
    private fun notification(activity: TransferActivity? = null, moving: List<TransferItem> = emptyList()): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "File transfers", NotificationManager.IMPORTANCE_LOW),
        )
        val first = moving.firstOrNull()
        val title = when {
            first != null -> transferTitle(first)
            activity == null -> "Transferring a file"
            activity.offered > 0 -> "Waiting for a file to be accepted"
            activity.running -> "Preparing a file"
            activity.held + activity.paused > 0 -> "File transfer paused"
            else -> "Finishing a file transfer"
        }
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(
                if (first?.sending == false) android.R.drawable.stat_sys_download
                else android.R.drawable.stat_sys_upload,
            )
            .setContentTitle(title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(
                Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload)
                    .setContentTitle("Transferring a file").build(),
            )
            .setContentIntent(open(this, first?.conversationId))
        if (first != null) {
            val more = if (moving.size > 1) ", and ${moving.size - 1} more" else ""
            // Everything has moved; what is left is the check at the other end or here.
            val all = first.fraction >= 1f
            val state = if (!all) "${percent(first)}%" else endingText(first.sending)
            builder.setContentText(state + more)
                .setProgress(100, percent(first), all)
                .addAction(action("Pause", PAUSE, null))
                .addAction(action("Cancel", CANCEL, first))
        }
        return builder.build()
    }

    private fun transferTitle(item: TransferItem): String {
        val what = item.name ?: "a file"
        val verb = if (item.sending) "Sending $what" else "Receiving $what"
        return item.contact?.let { verb + (if (item.sending) " to " else " from ") + it } ?: verb
    }

    companion object {
        private const val CHANNEL = "transfer"
        /** Distinct from the message and instant delivery notifications. */
        private const val NOTIFICATION = 3
        private const val TICK_MS = 2_000L
        private const val LINGER_MS = 12_000L
        private const val PAUSE = "us.voidpoint.arqs.chat.transfer.PAUSE"
        private const val CANCEL = "us.voidpoint.arqs.chat.transfer.CANCEL"
        private const val CONVERSATION = "conversation"
        private const val MESSAGE = "message"
        private const val ENDED_CHANNEL = "transfer-ended"
        private const val ENDED = 4
        private const val DELAYED = 5
        private const val NEWS_MS = 2 * 60_000L

        private fun open(context: Context, conversationId: String?): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            conversationId?.let { intent.putExtra(AndroidNotificationSink.EXTRA_CONVERSATION_ID, it) }
            return PendingIntent.getActivity(
                context, conversationId?.hashCode() ?: 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Tells once how each transfer that was seen running ended, unless the app is on screen or
         * the user ended it. Notifications from a job are covered as well as from the service.
         */
        private suspend fun announce(context: Context, engine: RoomChatEngine, items: List<TransferItem>) {
            val before = TransferLog.followed(context)
            val byId = items.associateBy { it.messageId.toString() }
            val after = before.filterTo(HashSet()) { byId[it]?.state?.open == true }
            items.filter { it.moving }.forEach { after += it.messageId.toString() }
            if (after == before) return
            TransferLog.follow(context, after)
            if (engine.onScreen) return
            // An end found long afterwards, as after the app was stopped, is old news and is not told.
            val recent = System.currentTimeMillis() - NEWS_MS
            for (item in (before - after).mapNotNull { byId[it] }.filter { it.changedAtMs >= recent }) {
                val what = item.name ?: "A file"
                val person = item.contact
                val text = when {
                    item.state == CoordinatorState.Done ->
                        what + if (item.sending) " was sent" + (person?.let { " to $it" } ?: "")
                        else " was received" + (person?.let { " from $it" } ?: "")
                    item.state == CoordinatorState.Failed ->
                        what + if (item.sending) " could not be sent" else " could not be received"
                    item.cancelledByPeer -> "$what was cancelled by " + (person ?: "the other person")
                    else -> continue
                }
                val manager = context.getSystemService(NotificationManager::class.java)
                manager.createNotificationChannel(
                    NotificationChannel(ENDED_CHANNEL, "Finished and failed files", NotificationManager.IMPORTANCE_DEFAULT),
                )
                val generic = if (item.state == CoordinatorState.Done) "File transfer finished" else "File transfer stopped"
                manager.notify(
                    item.messageId.toString(), ENDED,
                    Notification.Builder(context, ENDED_CHANNEL)
                        .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                        .setContentTitle(text)
                        .setAutoCancel(true)
                        .addExtras(Bundle().apply { putString(CONVERSATION, item.conversationId) })
                        .setVisibility(Notification.VISIBILITY_PRIVATE)
                        .setPublicVersion(
                            Notification.Builder(context, ENDED_CHANNEL)
                                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                                .setContentTitle(generic).build(),
                        )
                        .setContentIntent(open(context, item.conversationId))
                        .build(),
                )
            }
        }

        /** Android stopped a download that had waited for Wi-Fi before it was done. */
        fun delayed(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(ENDED_CHANNEL, "Finished and failed files", NotificationManager.IMPORTANCE_DEFAULT),
            )
            manager.notify(
                DELAYED,
                Notification.Builder(context, ENDED_CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle("Android is delaying a download")
                    .setContentText("Open ARQS Chat to finish it now.")
                    .setAutoCancel(true)
                    .setContentIntent(open(context, null))
                    .build(),
            )
        }

        /** The user is looking at this chat, so what was told about its files is read. */
        fun clearEnded(context: Context, conversationId: String) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.activeNotifications
                .filter { it.id == ENDED && it.notification.extras.getString(CONVERSATION) == conversationId }
                .forEach { manager.cancel(it.tag, ENDED) }
        }

        /** Call once, when the process's engine is made: starts the service whenever it is needed. */
        fun follow(context: Context, engine: RoomChatEngine) {
            val app = context.applicationContext
            CoroutineScope(Dispatchers.Main.immediate).launch {
                engine.loaded.first { it }
                if (TransferLog.wasRunning(app)) {
                    TransferLog.running(app, false)
                    TransferLog.add(app, "the app was stopped while a transfer was running, and has started again")
                }
                var running = false
                engine.transferActivity.collect { activity ->
                    if (activity.running && !running) start(app)
                    running = activity.running
                    announce(app, engine, engine.transferItems())
                }
            }
        }

        /** Refused by the system from some background states; then only scheduled jobs move the file. */
        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, TransferService::class.java))
            } catch (_: RuntimeException) {
                TransferLog.add(
                    context,
                    "Android did not let the app keep a transfer running from the background; " +
                        "unrestricted battery use would allow it",
                )
            }
        }
    }
}
