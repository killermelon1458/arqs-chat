package us.voidpoint.arqs.chat.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import us.voidpoint.arqs.chat.InstantDelivery
import us.voidpoint.arqs.chat.runtime.platform.AndroidNotificationSink

private const val BATTERY_NOTE =
    "Keeps a connection open so messages arrive while the screen is off. Uses more battery and more data, and shows a " +
        "permanent notification."
private const val DELAY_NOTE =
    "Instant delivery is off, so messages may be delayed: while the app is closed they are checked about every " +
        "15 minutes, and Android can delay that much longer."
private const val NOTIFICATIONS_OFF = "Notifications are off. You will not be told about new messages."

/** False when the app or its message channel may not post. */
fun notificationsAllowed(context: Context): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java)
    return manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(AndroidNotificationSink.CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
}

private fun ignoresBatteryOptimization(context: Context) =
    context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

private fun Context.activity(): Activity? =
    generateSequence(this) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()

/** Reads [read] again each time the screen resumes, such as after a system settings screen. */
@Composable
private fun rememberOnResume(read: (Context) -> Boolean): State<Boolean> {
    val context = LocalContext.current
    val state = remember { mutableStateOf(read(context)) }
    LifecycleResumeEffect(Unit) {
        state.value = read(context)
        onPauseOrDispose {}
    }
    return state
}

/**
 * Asks for the notification permission. Where the system no longer shows its prompt, or none
 * exists, the notification settings are opened instead if [openSettingsIfRefused].
 */
@Composable
fun rememberNotificationRequest(openSettingsIfRefused: Boolean = true): () -> Unit {
    val context = LocalContext.current
    var couldExplain by remember { mutableStateOf(false) }
    fun explain() = Build.VERSION.SDK_INT >= 33 &&
        context.activity()?.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS) == true
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // No rationale before or after a refusal means that no prompt was shown.
        if (!granted && openSettingsIfRefused && !couldExplain && !explain()) openNotificationSettings(context)
    }
    return {
        val permission = Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (permission) {
            couldExplain = explain()
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else if (openSettingsIfRefused) {
            openNotificationSettings(context)
        }
    }
}

/** The delivery choices of first setup. The permission is asked for when setup is confirmed. */
@Composable
fun SetupDelivery(instant: Boolean, onInstant: (Boolean) -> Unit) {
    Heading("Notifications")
    Note("After setup is confirmed, allow notifications to be told about new messages.")
    SwitchRow("Instant delivery", instant, onChange = onInstant)
    Note(BATTERY_NOTE)
    if (!instant) Note(DELAY_NOTE)
}

@Composable
fun DeliverySettings() {
    val context = LocalContext.current
    val allowed by rememberOnResume(::notificationsAllowed)
    val exempt by rememberOnResume(::ignoresBatteryOptimization)
    var instant by remember { mutableStateOf(InstantDelivery.enabled(context)) }
    val request = rememberNotificationRequest()
    if (!allowed) Notice(NOTIFICATIONS_OFF, "Allow notifications", request)
    TextButton(onClick = { openNotificationSettings(context) }) { Label("Notification settings") }
    SwitchRow("Instant delivery", instant) {
        instant = it
        InstantDelivery.set(context, it)
    }
    Note(BATTERY_NOTE)
    if (!instant) {
        Note(DELAY_NOTE)
    } else if (!exempt) {
        Note("If messages still arrive late with the screen off, stop Android from optimizing this app's battery use.")
        WideOutlinedButton("Allow unrestricted battery use") { requestBatteryExemption(context) }
    }
}

/** On the chat list: the warning while notifications are off, then one offer of instant delivery. */
@Composable
fun DeliveryNotices() {
    val context = LocalContext.current
    val allowed by rememberOnResume(::notificationsAllowed)
    var answered by remember { mutableStateOf(InstantDelivery.answered(context)) }
    val request = rememberNotificationRequest()
    if (!allowed) {
        Notice(NOTIFICATIONS_OFF, "Allow notifications", request)
    } else if (!answered) {
        Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text("Turn on instant delivery? $BATTERY_NOTE")
                Row {
                    TextButton(onClick = { InstantDelivery.set(context, true); answered = true }) { Label("Turn on") }
                    TextButton(onClick = { InstantDelivery.set(context, false); answered = true }) { Label("Not now") }
                }
            }
        }
    }
}

/** The system's own confirmation; the general list where a device lacks it. */
@SuppressLint("BatteryLife")
private fun requestBatteryExemption(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", context.packageName, null)),
        )
    } catch (_: ActivityNotFoundException) {
        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }
}
