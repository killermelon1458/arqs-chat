package us.voidpoint.arqs.chat.runtime.platform

import android.content.Context
import us.voidpoint.arqs.chat.contract.DownloadLimits

/**
 * The automatic download settings, and which downloads started by themselves or were confirmed for
 * mobile data. Chats are named by conversation ID and downloads by message ID.
 */
interface DownloadStore {
    fun global(): DownloadLimits
    fun chats(): Map<String, DownloadLimits>
    /** Null [limits] removes a chat's own; the global ones are never removed. */
    fun save(conversation: String?, limits: DownloadLimits?)
    fun automatic(message: String): Boolean
    fun confirmed(message: String): Boolean
    fun markAutomatic(message: String)
    fun markConfirmed(message: String)

    fun limits(conversation: String): DownloadLimits = chats()[conversation] ?: global()
}

/** Downloads nothing by itself unless told otherwise, as tests expect. */
class MemoryDownloadStore(private var all: DownloadLimits = DownloadLimits(DownloadLimits.NEVER, DownloadLimits.NEVER)) :
    DownloadStore {
    private val own = HashMap<String, DownloadLimits>()
    private val automatic = HashSet<String>()
    private val confirmed = HashSet<String>()

    @Synchronized override fun global() = all
    @Synchronized override fun chats(): Map<String, DownloadLimits> = HashMap(own)
    @Synchronized override fun save(conversation: String?, limits: DownloadLimits?) {
        when {
            conversation == null -> all = limits ?: return
            limits == null -> own -= conversation
            else -> own[conversation] = limits
        }
    }
    @Synchronized override fun automatic(message: String) = message in automatic
    @Synchronized override fun confirmed(message: String) = message in confirmed
    @Synchronized override fun markAutomatic(message: String) { automatic += message }
    @Synchronized override fun markConfirmed(message: String) { confirmed += message }
}

class PreferenceDownloadStore(context: Context) : DownloadStore {
    private val preferences = context.applicationContext.getSharedPreferences("arqs-chat-downloads", Context.MODE_PRIVATE)

    private fun read(text: String?): DownloadLimits? {
        val parts = text?.split(' ') ?: return null
        return DownloadLimits(parts.getOrNull(0)?.toLongOrNull() ?: return null, parts.getOrNull(1)?.toLongOrNull() ?: return null)
    }

    override fun global() = read(preferences.getString(GLOBAL, null)) ?: DownloadLimits()

    override fun chats(): Map<String, DownloadLimits> = preferences.all.keys.filter { it.startsWith(CHAT) }
        .mapNotNull { key -> read(preferences.getString(key, null))?.let { key.removePrefix(CHAT) to it } }
        .toMap()

    override fun save(conversation: String?, limits: DownloadLimits?) {
        val key = conversation?.let { CHAT + it } ?: GLOBAL
        val edit = preferences.edit()
        if (limits != null) edit.putString(key, "${limits.wifi} ${limits.mobile}") else if (conversation != null) edit.remove(key)
        edit.apply()
    }

    override fun automatic(message: String) = preferences.contains(AUTOMATIC + message)
    override fun confirmed(message: String) = preferences.contains(CONFIRMED + message)
    override fun markAutomatic(message: String) = preferences.edit().putBoolean(AUTOMATIC + message, true).apply()
    override fun markConfirmed(message: String) = preferences.edit().putBoolean(CONFIRMED + message, true).apply()

    private companion object {
        const val GLOBAL = "global"
        const val CHAT = "chat:"
        const val AUTOMATIC = "auto:"
        const val CONFIRMED = "mobile:"
    }
}
