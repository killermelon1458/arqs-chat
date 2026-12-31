package us.voidpoint.arqs.chat.ui.logic

import java.time.ZoneId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import us.voidpoint.arqs.chat.contract.Direction
import us.voidpoint.arqs.chat.contract.Message

/** What goes beside a message bubble: nothing, room that keeps a group aligned, or the sender's picture. */
enum class PictureSlot { None, Space, Picture }

/**
 * [messages] are newest first. The picture goes on the newest message of each run from one person; a day
 * separator also ends a run. Contacts always have one (initials without a picture), the owner only when set.
 */
fun pictureSlot(
    messages: List<Message>,
    index: Int,
    ownPicture: Boolean,
    zone: ZoneId = ZoneId.systemDefault(),
): PictureSlot {
    val message = messages[index]
    if (message.direction == Direction.Outgoing && !ownPicture) return PictureSlot.None
    val newer = messages.getOrNull(index - 1)
    val last = newer == null || newer.direction != message.direction ||
        startsDay(message.timestamp, newer.timestamp, zone)
    return if (last) PictureSlot.Picture else PictureSlot.Space
}

/**
 * Keeps the [limit] most recently used loaded values and loads each key once. Failures are not kept.
 * [peek] and [get] are for one thread, the UI's.
 */
class LoadCache<K : Any, V : Any>(private val limit: Int, private val load: suspend (K) -> V?) {
    private val values = LinkedHashMap<K, V>(16, .75f, true)
    private val loading = Mutex()

    fun peek(key: K): V? = values[key]

    fun forget(key: K) { values.remove(key) }

    suspend fun get(key: K): V? = values[key] ?: loading.withLock {
        values[key] ?: load(key)?.also {
            values[key] = it
            if (values.size > limit) values.remove(values.keys.first())
        }
    }
}
