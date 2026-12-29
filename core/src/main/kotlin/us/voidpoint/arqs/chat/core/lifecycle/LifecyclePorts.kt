package us.voidpoint.arqs.chat.core.lifecycle

import us.voidpoint.arqs.chat.contract.ErrorCode

/** A contact row, retired or not. [identity] stays set after removal. */
data class LifecycleContact(
    val id: String,
    val identity: String,
    val relationshipId: String?,
    val conversationId: String,
    val peerName: String?,
    val nickname: String?,
    val blocked: Boolean,
    val retired: Boolean,
)

/** A route row. [active] means it is still the contact's usable or pending route. */
data class LifecycleRoute(val id: String, val linkId: String, val serverId: Int, val active: Boolean)

/** A history row, keyed as storage keys it. */
/** [order] is the row's own key, which no peer can choose. */
data class HistoryEntry(
    val recipient: String, val sender: String, val messageId: String, val outgoing: Boolean, val order: Long = 0,
)

data class OwnName(val name: String?, val revision: Long)

data class ActiveServer(val id: Int, val origin: String)

/** Declaration order is execution order: pending routes are given up before anything is revoked. */
enum class CleanupKind {
    /** Route-pending pairing sessions of one relationship. */
    RouteSessions,

    /** Route-pending pairing sessions of a peer, only while it stays blocked. */
    PeerSessions,

    /** Route-pending pairing sessions bound to a retired server origin. */
    ServerSessions,

    /** One relationship in the E2EE engine. */
    Relationship,

    /** Any active relationship with a peer, only while it stays blocked. */
    PeerRelationships,

    /** The relay link of one retired route row. */
    Link,

    /**
     * Not cleanup: the time during which an offered route repair keeps the peer's early traffic.
     * Due at its deadline, never shown, retried or counted as outstanding.
     */
    RepairWindow,
}

/** Durable work left after a local disable. Identified by [kind], [contactId] and [target]. */
data class CleanupJob(
    val kind: CleanupKind,
    val contactId: String,
    val target: String,
    val attempts: Int = 0,
    /** [PARKED] jobs wait for an explicit retry. */
    val nextAttemptAtMs: Long? = null,
    val error: String? = null,
    /**
     * For session jobs: the routes pending at the disable have been given up. Sessions that start
     * afterwards are never touched by this job.
     */
    val routesGivenUp: Boolean = false,
    /**
     * When the disable that last scheduled this job committed, as stored. A session job repeated
     * later gives up only sessions that had started by then.
     */
    val disabledAtMs: Long = Long.MAX_VALUE,
) {
    companion object {
        const val PARKED: Long = Long.MAX_VALUE

        /**
         * Durable ID of a job. The record outlives completion, so a [CleanupKind.RouteSessions] ID
         * is lasting evidence that the user disabled that contact's relationship.
         */
        fun storageId(kind: CleanupKind, contactId: String, target: String): String =
            "life:${kind.name}:$contactId:$target"
    }
}

/**
 * Durable lifecycle state. Every method is called inside [transaction], which commits all writes of
 * its block or none. No method may call the E2EE engine, the relay or pairing.
 */
interface LifecycleStore {
    fun <T> transaction(block: () -> T): T

    fun contact(id: String): LifecycleContact?

    /** Contacts that were not removed. */
    fun contacts(): List<LifecycleContact>

    /** Every row, removed ones included, that carries [identity]. */
    fun contactsWithIdentity(identity: String): List<LifecycleContact>

    fun setBlocked(contactId: String, blocked: Boolean, nowMs: Long)

    fun revokeTrust(contactId: String, nowMs: Long)

    /** Ends the usable relationship, keeping the row, its identity and its relationship ID. */
    fun retireContact(contactId: String, nowMs: Long)

    /**
     * Strictly advances the contact's update time, so that a route operation which started earlier
     * cannot be promoted.
     */
    fun advanceContact(contactId: String, nowMs: Long)

    fun setNickname(contactId: String, nickname: String?, nowMs: Long)

    fun setMuted(contactId: String, muted: Boolean, nowMs: Long)

    /**
     * Retires the contact's active route and marks every row whose link is not known to be revoked
     * as awaiting cleanup. Rows are kept. Returns the IDs awaiting cleanup.
     */
    fun retireRoutes(contactId: String, nowMs: Long): List<String>

    /** Marks the current route on [linkId] unavailable; its contact, or null if there was none. */
    fun routeMissing(linkId: String, nowMs: Long): String?
    /** Restores the current route on [linkId] if it was unavailable; its contact, or null. */
    fun routeReturned(linkId: String, nowMs: Long): String?

    fun route(routeId: String): LifecycleRoute?

    fun markLinkRevoked(routeId: String, nowMs: Long)

    /**
     * Stops automatic work on every unconfirmed outgoing message to [recipient] that is still
     * scheduled. The content and retry evidence are kept for explicit retry or abandonment.
     */
    fun haltMessages(recipient: String, reason: ErrorCode, nowMs: Long)

    fun history(conversationId: String): List<HistoryEntry>

    /** Removes one history row and records its tombstone. Deduplication markers stay. */
    fun erase(conversationId: String, entry: HistoryEntry, nowMs: Long)

    /** Recomputes conversation summary state after rows were erased. */
    fun refreshConversation(conversationId: String, clearDraft: Boolean, nowMs: Long)

    fun ownName(): OwnName?

    fun setOwnName(name: OwnName, nowMs: Long)

    fun activeServer(): ActiveServer?

    /** Retires the server record, keeping it and its credential reference for cleanup. */
    /** No link of this server's account can be revoked any more; none is tried again. */
    fun abandonLinks(serverId: Int, nowMs: Long)

    fun retireServer(serverId: Int, nowMs: Long)

    /** Inserts the job, or makes an existing one due again with nothing given up yet. */
    fun schedule(job: CleanupJob, nowMs: Long)

    /** Unfinished jobs, parked ones included. */
    fun jobs(): List<CleanupJob>

    fun updateJob(job: CleanupJob, nowMs: Long)

    fun completeJob(job: CleanupJob, nowMs: Long)
}

/** E2EE trust release. Blocking; throws when the outcome is not durable. */
interface TrustRevoker {
    /** Revoking an unknown or already revoked relationship succeeds. */
    fun revoke(relationshipId: String)

    fun activeRelationships(identity: String): List<String>
}

sealed interface RouteScope {
    data class Relationship(val relationshipId: String) : RouteScope
    data class Peer(val identity: String) : RouteScope
    data class Origin(val origin: String) : RouteScope
}

/** Pairing sessions that could still establish, or still own, a route. */
interface RouteSessions {
    /**
     * Local only: keeps the identity and gives up the route of the sessions that had started by
     * [disabledAtMs]; later ones are a new decision of the user. True when none of the former can
     * still promote.
     */
    fun abandonRoutes(scope: RouteScope, disabledAtMs: Long): Boolean

    /** Revokes links those sessions own. True when nothing is left. */
    suspend fun cleanUp(scope: RouteScope): Boolean
}
