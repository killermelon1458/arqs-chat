package us.voidpoint.arqs.chat.runtime.platform

import android.content.Context
import us.voidpoint.arqs.chat.contract.DownloadLimits

/**
 * The automatic download settings, and which downloads started by themselves or were confirmed for
 * mobile data. Chats are named by conversation ID. A transfer is named by its relationship,
 * direction and message ID, since two people can use the same message ID.
 */
interface DownloadStore {
    fun global(): DownloadLimits
    fun chats(): Map<String, DownloadLimits>
    /** For groups without their own. */
    var groups: DownloadLimits
    /** Null [limits] removes a chat's own; the global ones are never removed. */
    fun save(conversation: String?, limits: DownloadLimits?)
    fun automatic(message: String): Boolean
    fun confirmed(message: String): Boolean
    fun markAutomatic(message: String)
    fun markConfirmed(message: String)
    /** A download not yet accepted that starts by itself once the network allows it. */
    fun waiting(message: String): Boolean
    fun setWaiting(message: String, waiting: Boolean)
    /** A file was seen, or said to be, before it had fully arrived; the receipt for it comes later. */
    fun readPending(message: String): Boolean
    fun setReadPending(message: String, pending: Boolean)
    /** Whether the other device was last told that this send waits for Wi-Fi. */
    fun announced(message: String): Boolean
    fun setAnnounced(message: String, waiting: Boolean)
    /** The features contacts were last told this app has, so that an update tells them again. */
    var advertised: String?

    fun limits(conversation: String, group: Boolean = false): DownloadLimits =
        chats()[conversation] ?: if (group) groups else global()
}

/** Downloads nothing by itself unless told otherwise, as tests expect. */
class MemoryDownloadStore(private var all: DownloadLimits = DownloadLimits(DownloadLimits.NEVER, DownloadLimits.NEVER)) :
    DownloadStore {
    @Volatile override var groups: DownloadLimits = all
    private val own = HashMap<String, DownloadLimits>()
    private val automatic = HashSet<String>()
    private val confirmed = HashSet<String>()
    private val waiting = HashSet<String>()
    private val announced = HashSet<String>()
    private val readPending = HashSet<String>()
    @Synchronized override fun readPending(message: String) = message in readPending
    @Synchronized override fun setReadPending(message: String, pending: Boolean) {
        if (pending) readPending += message else readPending -= message
    }
    override var advertised: String? = null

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
    @Synchronized override fun waiting(message: String) = message in waiting
    @Synchronized override fun setWaiting(message: String, waiting: Boolean) {
        if (waiting) this.waiting += message else this.waiting -= message
    }
    @Synchronized override fun announced(message: String) = message in announced
    @Synchronized override fun setAnnounced(message: String, waiting: Boolean) {
        if (waiting) announced += message else announced -= message
    }
}

class PreferenceDownloadStore(context: Context) : DownloadStore {
    private val preferences = context.applicationContext.getSharedPreferences("arqs-chat-downloads", Context.MODE_PRIVATE)

    private fun read(text: String?): DownloadLimits? {
        val parts = text?.split(' ') ?: return null
        return DownloadLimits(parts.getOrNull(0)?.toLongOrNull() ?: return null, parts.getOrNull(1)?.toLongOrNull() ?: return null)
    }

    override fun global() = read(preferences.getString(GLOBAL, null)) ?: DownloadLimits()

    override var groups: DownloadLimits
        get() = read(preferences.getString(GROUPS, null))
            ?: DownloadLimits(DownloadLimits.DEFAULT_GROUP, DownloadLimits.DEFAULT_GROUP)
        set(value) = preferences.edit().putString(GROUPS, "${value.wifi} ${value.mobile}").apply()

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

    override var advertised: String?
        get() = preferences.getString("features", null)
        set(value) = preferences.edit().putString("features", value).apply()

    override fun waiting(message: String) = preferences.contains(WAITING + message)
    override fun setWaiting(message: String, waiting: Boolean) = set(WAITING + message, waiting)
    override fun readPending(message: String) = preferences.contains(READ + message)
    override fun setReadPending(message: String, pending: Boolean) = set(READ + message, pending)
    override fun announced(message: String) = preferences.contains(ANNOUNCED + message)
    override fun setAnnounced(message: String, waiting: Boolean) = set(ANNOUNCED + message, waiting)

    private fun set(key: String, on: Boolean) =
        preferences.edit().apply { if (on) putBoolean(key, true) else remove(key) }.apply()

    private companion object {
        const val WAITING = "waiting:"
        const val READ = "read:"
        const val ANNOUNCED = "told:"
        const val GLOBAL = "global"
        const val GROUPS = "groups"
        const val CHAT = "chat:"
        const val AUTOMATIC = "auto:"
        const val CONFIRMED = "mobile:"
    }
}
