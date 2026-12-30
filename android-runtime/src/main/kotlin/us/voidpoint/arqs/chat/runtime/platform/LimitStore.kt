package us.voidpoint.arqs.chat.runtime.platform

import android.content.Context
import us.voidpoint.arqs.chat.core.limits.LimitValues
import us.voidpoint.arqs.chat.core.limits.PacketCheck
import us.voidpoint.arqs.chat.core.limits.PacketCheckStore

/** The user's Advanced limit settings. A missing value means "use the default". */
interface LimitStore {
    fun load(): LimitValues
    fun save(values: LimitValues)
}

class MemoryLimitStore : LimitStore {
    @Volatile private var values = LimitValues()
    override fun load() = values
    override fun save(values: LimitValues) {
        this.values = values
    }
}

class PreferenceLimitStore(context: Context) : LimitStore {
    private val preferences = context.applicationContext.getSharedPreferences("server-limits", Context.MODE_PRIVATE)

    @Volatile private var values: LimitValues? = null

    override fun load(): LimitValues = values ?: LimitValues(
        packetBytes = preferences.getLong(PACKET, 0).takeIf { it > 0 },
        sendsPerWindow = preferences.getInt(SENDS, 0).takeIf { it > 0 },
    ).also { values = it }

    override fun save(values: LimitValues) {
        preferences.edit().putLong(PACKET, values.packetBytes ?: 0).putInt(SENDS, values.sendsPerWindow ?: 0).apply()
        this.values = values
    }

    private companion object {
        const val PACKET = "packetBytes"
        const val SENDS = "sendsPerWindow"
    }
}

class PreferencePacketCheckStore(context: Context) : PacketCheckStore {
    private val preferences = context.applicationContext.getSharedPreferences("server-packet-check", Context.MODE_PRIVATE)

    @Volatile private var value: PacketCheck? = null

    override var check: PacketCheck
        get() = value ?: PacketCheck(
            preferences.getLong(TAKEN, 0), preferences.getLong(REFUSED, 0).takeIf { it > 0 }, preferences.getLong(REFUSED_AT, 0),
        ).also { value = it }
        set(check) {
            preferences.edit().putLong(TAKEN, check.takenBytes).putLong(REFUSED, check.refusedBytes ?: 0)
                .putLong(REFUSED_AT, check.refusedAtMs).apply()
            value = check
        }

    private companion object {
        const val TAKEN = "taken"
        const val REFUSED = "refused"
        const val REFUSED_AT = "refusedAt"
    }
}
