package us.voidpoint.arqs.chat.ui.logic

import android.content.SharedPreferences
import us.voidpoint.arqs.chat.contract.*

/** One video or audio message, as the player knows it. */
data class Clip(
    val conversation: ConversationId,
    val message: MessageId,
    val direction: Direction,
    val order: Long,
    val name: String,
    /** What the chat calls the contact. */
    val chat: String,
    val video: Boolean,
) {
    /**
     * Begins with the conversation and then the local order, which is how a deletion names what it
     * removes. The other side chooses its message IDs, so an ID alone does not name a message.
     */
    val key: String get() = "${conversation.value}/$order/$direction/${message.value}"

    /** The same message, also after its chat was renamed. */
    override fun equals(other: Any?) = other is Clip && other.key == key
    override fun hashCode() = key.hashCode()
}

/** Below this a clip simply starts again. */
private const val LEAST_MS = 1_000L
/** This close to the end a clip counts as finished. */
private const val END_MS = 500L
private const val AT = "at:"

/** Where each clip was left, kept across restarts until the clip is deleted. */
class Positions(private val preferences: SharedPreferences) {
    fun at(key: String): Long = preferences.getLong(AT + key, 0)

    /** [duration] is zero or less while it is not known. A finished clip is forgotten. */
    fun keep(key: String, position: Long, duration: Long) {
        val finished = duration > 0 && position >= duration - END_MS
        if (position < LEAST_MS || finished) remove(key)
        else if (position != at(key)) preferences.edit().putLong(AT + key, position).apply()
    }

    fun remove(key: String) {
        if (preferences.contains(AT + key)) preferences.edit().remove(AT + key).apply()
    }

    /** Everything whose key begins with [prefix]; the empty prefix is everything. */
    fun removeAll(prefix: String) {
        val gone = preferences.all.keys.filter { it.startsWith(AT + prefix) }
        if (gone.isNotEmpty()) preferences.edit().apply { gone.forEach { remove(it) } }.apply()
    }
}

/**
 * The beginning of the keys of the clips that [command] deletes from this device, or null when it
 * deletes none. [conversationOf] gives a contact's conversation and is asked before the command.
 */
fun deletedClips(command: Command<*>, conversationOf: (ContactId) -> ConversationId?): String? = when (command) {
    is Command.ConfirmDelete -> when {
        command.message == null -> "${command.conversation.value}/"
        else -> command.order?.let { "${command.conversation.value}/$it/" }
    }
    is Command.ConfirmRemove ->
        if (command.deleteHistory) conversationOf(command.contact)?.let { "${it.value}/" } else null
    Command.ConfirmReset -> ""
    else -> null
}
