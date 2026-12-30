package us.voidpoint.arqs.chat.runtime.groups

import kotlin.math.abs

/** Where [ClockGuard] keeps what it last trusted, across restarts of the app. */
interface ClockAnchorStore {
    var anchor: String?
}

class MemoryClockAnchorStore : ClockAnchorStore {
    override var anchor: String? = null
}

/**
 * Whether the wall clock may be used for something that cannot be taken back, such as ending a
 * pending group for everyone. It is compared with the time the device has been running: a clock that
 * moved against it is not used until it has stayed where it is for [SETTLE_MS], or moved back.
 * A doubt outlasts a restart of the device, and the clock must then settle again. A clock that was
 * right before the restart and is wrong after it cannot be noticed.
 */
class ClockGuard(
    private val wall: () -> Long,
    private val elapsed: () -> Long,
    private val boot: () -> Int,
    private val store: ClockAnchorStore,
) {
    @Synchronized
    fun steady(): Boolean {
        val running = elapsed()
        val offset = wall() - running
        val booted = boot()
        // boot, trusted offset, and while in doubt the new offset and since when it was seen.
        val saved = store.anchor?.split(' ')?.mapNotNull { it.toLongOrNull() }.orEmpty()
        if (saved.size >= 4 && saved[0] != booted.toLong()) {
            // Offsets of different starts cannot be compared, so there is none to return to.
            store.anchor = "$booted $NONE $offset $running"
            return false
        }
        if (saved.size < 2 || saved[0] != booted.toLong() || saved[1] != NONE && abs(offset - saved[1]) <= TOLERANCE_MS) {
            val next = "$booted $offset"
            if (saved.size != 2 || saved[0] != booted.toLong() || abs(offset - saved[1]) > DRIFT_MS) store.anchor = next
            return true
        }
        if (saved.size < 4 || abs(offset - saved[2]) > TOLERANCE_MS) {
            store.anchor = "$booted ${saved[1]} $offset $running"
            return false
        }
        if (running - saved[3] < SETTLE_MS) return false
        store.anchor = "$booted $offset"
        return true
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
        const val TOLERANCE_MS = 15L * 60 * 1000
        /** Smaller changes are not worth a write. */
        const val DRIFT_MS = 1000L
        const val SETTLE_MS = 24L * 3600 * 1000
    }
}
