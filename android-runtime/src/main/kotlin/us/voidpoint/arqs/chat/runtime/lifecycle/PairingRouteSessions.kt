package us.voidpoint.arqs.chat.runtime.lifecycle

import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.core.lifecycle.RouteScope
import us.voidpoint.arqs.chat.core.lifecycle.RouteSessions
import us.voidpoint.arqs.chat.core.lifecycle.TrustRevoker
import us.voidpoint.arqs.chat.runtime.pairing.PairingCoordinator
import us.voidpoint.arqs.chat.runtime.pairing.PairingResult
import us.voidpoint.arqs.chat.runtime.pairing.PairingSession
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.e2ee.RelationshipId
import us.voidpoint.arqs.e2ee.store.RelationshipState

/**
 * [RouteSessions] over the public pairing API. An unreadable session row may belong to any scope,
 * so it keeps the work outstanding until it can be read or the user quarantines it; a quarantined
 * row cannot publish or route, and links it may own are left in place. Route-only repairs in the
 * scope are cancelled, which also releases any link their offer or redemption may have created.
 *
 * [coordinatorFor] returns the coordinator whose relay client belongs to that origin, so that a
 * retired server's links are revoked with its own credential; a null origin means the current one.
 */
class PairingRouteSessions(
    private val coordinatorFor: (origin: String?) -> PairingCoordinator?,
) : RouteSessions {
    override fun abandonRoutes(scope: RouteScope, disabledAtMs: Long): Boolean {
        val coordinator = coordinatorFor(null) ?: return false
        val recovery = coordinator.recoverPending()
        var done = recovery.unreadable.isEmpty()
        val covered = { it: PairingSession -> it.startedAtMs <= disabledAtMs && matches(it, scope) }
        if (!coordinator.disableRepairs(covered)) done = false
        for (session in recovery.routePending.filter { it.mode != PairingMode.RouteOnly && covered(it) }) {
            if (coordinator.keepIdentityOnly(session.id) !is PairingResult.Ok) done = false
        }
        return done
    }

    override suspend fun cleanUp(scope: RouteScope): Boolean {
        val recovery = coordinatorFor(null)?.recoverPending() ?: return false
        var done = recovery.unreadable.isEmpty()
        for (session in recovery.cleanupPending.filter { matches(it, scope) }) {
            // A retired origin has no coordinator of its own; the current one finishes it locally.
            val coordinator = coordinatorFor(session.origin) ?: coordinatorFor(null)
            if (coordinator?.retryCleanup(session.id) !is PairingResult.Ok) done = false
        }
        return done
    }

    private fun matches(session: PairingSession, scope: RouteScope) = when (scope) {
        is RouteScope.Relationship -> session.relationshipId?.toHex() == scope.relationshipId
        is RouteScope.Peer -> session.expectedPeerIdentityId == scope.identity
        is RouteScope.Origin -> session.origin == scope.origin
    }
}

/** [TrustRevoker] over the pinned E2EE engine. */
class E2eeTrustRevoker(private val e2ee: ChatE2ee) : TrustRevoker {
    override fun revoke(relationshipId: String) {
        e2ee.revokeRelationship(RelationshipId.fromHex(relationshipId))
    }

    override fun activeRelationships(identity: String): List<String> = e2ee.relationships()
        .filter { it.state == RelationshipState.ACTIVE && it.peerIdentityId.toHex() == identity }
        .map { it.relationshipId.toHex() }
}
