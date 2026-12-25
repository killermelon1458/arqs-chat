package us.voidpoint.arqs.chat.runtime.pairing

import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.RouteEntity
import us.voidpoint.arqs.chat.runtime.storage.RouteState

/**
 * SEAM, PAIR-R5 owner decision 5 (options A to D, pending): the previous link a new route replaced.
 *
 * Until the owner chooses, such a link is left exactly as it is. Its row is retired but keeps its
 * status, so it is never adopted again, nothing is sent or accepted on it, no job revokes it,
 * pairing cleanup treats it as referenced, and a repair back to its endpoint pair stops without
 * redeeming. Block, disconnect, remove and server switch take the row like any other and revoke it.
 * Retention, a deadline, confirmation by new traffic or revocation belong here.
 */
internal class ReplacedLinks(private val chat: ChatStore) {
    /** Call inside the transaction that records the replacing route. */
    fun retire(previous: RouteEntity, nowMs: Long) {
        chat.transportDao().retireRoute(previous.id, nowMs, nowMs)
    }

    /** True when the row holding [linkId] was only replaced, never disabled or found revoked. */
    fun holds(linkId: String): Boolean = chat.supportDatabase().query(
        "SELECT 1 FROM route WHERE linkId = ? AND activeKey IS NULL AND status = ? LIMIT 1",
        arrayOf<Any>(linkId, RouteState.Active.name),
    ).use { it.moveToFirst() }
}
