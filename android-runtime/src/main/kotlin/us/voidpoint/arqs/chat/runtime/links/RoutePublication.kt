package us.voidpoint.arqs.chat.runtime.links

import java.util.UUID
import us.voidpoint.arqs.chat.runtime.lifecycle.RoomLifecycleStore
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.RouteEntity
import us.voidpoint.arqs.chat.runtime.storage.RouteState

/**
 * Makes a verified link the contact's route and schedules revocation of the one it replaces, and of
 * no other. False when the server at [origin] is no longer in use. Call inside a transaction.
 */
internal fun ChatStore.publishRoute(
    origin: String, contactId: String, linkId: UUID, local: UUID, remote: UUID, nowMs: Long,
): Boolean {
    val transport = transportDao()
    val server = transport.activeServer()?.takeIf { it.origin == origin } ?: return false
    val previous = transport.activeRoute(contactId)
    if (previous != null && previous.linkId == linkId.toString() && previous.serverId == server.id &&
        previous.localEndpoint == local.toString() && previous.remoteEndpoint == remote.toString()
    ) {
        RoomLifecycleStore(this).routeReturned(previous.linkId, nowMs)
        return true
    }
    if (previous != null) {
        if (previous.linkId == linkId.toString()) transport.retireRoute(previous.id, nowMs, nowMs)
        else RoomLifecycleStore(this).replaceRoute(previous.id, nowMs)
    }
    transport.insertRoute(
        RouteEntity(
            id = newId(), linkId = linkId.toString(), contactId = contactId, serverId = server.id,
            localEndpoint = local.toString(), remoteEndpoint = remote.toString(), status = RouteState.Active,
            generation = transport.latestRouteGeneration(contactId)?.let { it + 1 } ?: 0L, activeKey = contactId,
            createdAtMs = nowMs, updatedAtMs = nowMs, retiredAtMs = null,
        ),
    )
    installationDao().contact(contactId)?.activeIdentityId?.let(outboxDao()::releaseWaitingForLink)
    return true
}
