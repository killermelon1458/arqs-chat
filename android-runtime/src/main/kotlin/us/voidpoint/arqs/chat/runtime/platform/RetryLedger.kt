package us.voidpoint.arqs.chat.runtime.platform

import android.content.Context

/** [attempts] made and the earliest time of the next one; [NEVER] waits for the user. */
data class Deferral(val attempts: Int, val timeMs: Long) {
    companion object {
        const val NEVER: Long = Long.MAX_VALUE
    }
}

/**
 * Pacing of route and pairing-cleanup work, which has no storage row of its own. Must survive
 * restarts. Keys name local session or link IDs and must not be backed up.
 */
interface RetryLedger {
    fun get(key: String): Deferral?
    fun put(key: String, value: Deferral)
    fun remove(key: String)
    fun keys(): Set<String>
}

class PreferenceRetryLedger(context: Context) : RetryLedger {
    private val preferences = context.getSharedPreferences("arqs-chat-retries", Context.MODE_PRIVATE)

    override fun get(key: String): Deferral? = preferences.getString(key, null)?.let {
        val attempts = it.substringBefore(',').toIntOrNull() ?: return null
        val time = it.substringAfter(',').toLongOrNull() ?: return null
        Deferral(attempts, time)
    }

    override fun put(key: String, value: Deferral) {
        preferences.edit().putString(key, "${value.attempts},${value.timeMs}").commit()
    }

    override fun remove(key: String) {
        preferences.edit().remove(key).commit()
    }

    override fun keys(): Set<String> = preferences.all.keys.toSet()
}
