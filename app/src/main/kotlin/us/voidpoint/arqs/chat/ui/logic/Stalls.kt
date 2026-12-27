package us.voidpoint.arqs.chat.ui.logic

import us.voidpoint.arqs.chat.runtime.files.TransferActivity

/** The device's state at one moment. It names no network, address or person. */
data class Conditions(
    val screenOn: Boolean,
    val instant: Boolean,
    /** "none", "Wi-Fi", "mobile" or "other". */
    val network: String,
    val doze: Boolean,
    val powerSave: Boolean,
    val unrestrictedBattery: Boolean,
    val backgroundRestricted: Boolean,
    /** Android's app standby bucket, or null before Android 9. */
    val standbyBucket: Int?,
    /** The category of the delivery failure that holds now, or null. */
    val problem: String?,
    val wifiLock: Boolean = false,
    /** How sending has gone and when the server last delivered something. */
    val traffic: String = "",
) {
    fun text(): String = buildString {
        append("screen ").append(if (screenOn) "on" else "off")
        append(", instant ").append(if (instant) "on" else "off")
        append(", network ").append(network)
        append(", Doze ").append(if (doze) "yes" else "no")
        append(", battery saver ").append(if (powerSave) "yes" else "no")
        append(", battery use ").append(if (unrestrictedBattery) "unrestricted" else "optimized")
        if (backgroundRestricted) append(", background restricted")
        standbyBucket?.let { append(", standby bucket ").append(it) }
        problem?.let { append(", failing: ").append(it) }
        append(", Wi-Fi lock ").append(if (wifiLock) "held" else "not held")
        if (traffic.isNotEmpty()) append(", ").append(traffic)
    }
}

/** No progress for this long is a stall. */
const val STALL_AFTER_MS = 60_000L

/** A tick this late means that the app was not run. Ticks are asked for far more often. */
const val SUSPENDED_AFTER_MS = 30_000L

/**
 * Notices a background transfer that stops advancing, from regular [tick]s. Times are milliseconds
 * since the device started, counting sleep. Returns what to record, which holds no names or content.
 */
class StallWatch {
    private var ticked: Long? = null
    private var moved: Long? = null
    private var movedAt = 0L
    private var stalled = false
    private var held = 0

    fun tick(now: Long, activity: TransferActivity, onScreen: Boolean, conditions: Conditions): List<String> {
        val records = mutableListOf<String>()
        fun record(what: String) {
            records += "sending ${activity.sending}, receiving ${activity.receiving}: $what [${conditions.text()}]"
        }
        val gap = ticked?.let { now - it } ?: 0
        ticked = now
        if (activity.held > held && !onScreen) record("one of the two devices stopped a transfer by itself")
        held = activity.held
        if (activity.sending + activity.receiving == 0) {
            moved = null
            stalled = false
            return records
        }
        if (gap >= SUSPENDED_AFTER_MS && !onScreen) {
            record("Android did not run the app for ${gap / 1000} s")
        }
        if (moved != activity.moved) {
            if (stalled) record("moving again after ${(now - movedAt) / 1000} s")
            stalled = false
            moved = activity.moved
            movedAt = now
        } else if (!stalled && !onScreen && now - movedAt >= STALL_AFTER_MS) {
            stalled = true
            val why = when {
                conditions.network == "none" -> "there is no network"
                conditions.problem != null -> "the server cannot be used"
                conditions.backgroundRestricted -> "Android restricts this app in the background"
                conditions.doze && !conditions.unrestrictedBattery -> "the device is in Doze"
                else -> "nothing is arriving, from the server or the other device"
            }
            record("no progress for ${(now - movedAt) / 1000} s, $why")
        }
        return records
    }
}
