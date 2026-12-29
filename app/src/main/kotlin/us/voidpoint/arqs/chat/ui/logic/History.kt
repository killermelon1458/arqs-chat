package us.voidpoint.arqs.chat.ui.logic

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import us.voidpoint.arqs.chat.contract.*

const val PAGE_SIZE = 50

data class History(
    val messages: List<Message> = emptyList(),
    val older: Boolean = false,
    val loading: Boolean = true,
    val error: ChatError? = null,
)

/**
 * Observes [pages] chained pages, newest first. Each older page follows the live cursor of the page above it,
 * so arriving messages never open a gap between loaded pages.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun pagedHistory(engine: ChatEngine, id: ConversationId, pages: Int, before: Long? = null): Flow<History> {
    val head = engine.history(id, HistoryWindow(before, PAGE_SIZE))
    if (pages <= 1) return head.map(::history)
    val cursor = head.map { (it as? Load.Data)?.value?.nextBeforeOrder }.distinctUntilChanged()
    val rest = cursor.flatMapLatest { next ->
        if (next == null) flowOf<History?>(null) else pagedHistory(engine, id, pages - 1, next)
    }
    return combine(head, rest) { first, older ->
        val top = history(first)
        if (older == null) top else History(
            (top.messages + older.messages).distinctBy(::messageKey), older.older,
            top.loading || older.loading, top.error ?: older.error,
        )
    }
}

/** Unique within a conversation; an ID alone is not, because the peer may reuse one of ours. */
fun messageKey(message: Message): String =
    "${message.direction}:${message.id.value}" + message.sender?.let { ":$it" }.orEmpty()

private fun history(load: Load<MessagePage>): History = when (load) {
    Load.Loading -> History()
    is Load.Failed -> History(loading = false, error = load.error)
    is Load.Data -> History(load.value.messages, load.value.nextBeforeOrder != null, loading = false)
}

/**
 * Whether the list was at its newest end before [keys] (newest first) gained items above [previous], the
 * old newest one. The list keeps its place by key, so [firstVisible] has already moved past every item that
 * arrived together, which can be several after the screen was off.
 */
fun wasAtNewest(keys: List<String>, previous: String, firstVisible: Int): Boolean =
    firstVisible <= keys.indexOf(previous).coerceAtLeast(0) + 1
