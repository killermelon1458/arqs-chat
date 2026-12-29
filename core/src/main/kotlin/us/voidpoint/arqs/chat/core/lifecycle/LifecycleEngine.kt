package us.voidpoint.arqs.chat.core.lifecycle

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ChatError
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.NextAction
import us.voidpoint.arqs.chat.contract.OperationId
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult

/** A window deadline further ahead than its length means the clock was set back. */
private const val REPAIR_WINDOW_MAX_MS = 7L * 24 * 3600 * 1000

private val CLEANUP_DELAYS_MS = listOf(30_000L, 120_000L, 600_000L, 3_600_000L, 21_600_000L)

/**
 * Contact, history, profile and server lifecycle.
 *
 * Every operation that disables something commits the local marker, together with the jobs that
 * finish it, before any engine or relay call. Those operations block; call them off UI threads and
 * follow them with [runCleanup]. After a restart call [recover] or [runCleanup] before retrying any
 * pairing route, because a crash can leave a committed disable with its pending routes not yet
 * given up.
 */
class LifecycleEngine(
    private val store: LifecycleStore,
    private val trust: TrustRevoker,
    private val sessions: RouteSessions,
    /** The client bound to that server record's own origin and credential, or null. */
    private val transports: (serverId: Int) -> TransportPort?,
    /** `OutboundEngine.abandon`. */
    private val abandon: (recipient: String, messageId: UUID) -> Boolean,
    /** `OutboundEngine.queueProfile`. */
    private val queueProfile: suspend (conversationId: UUID, revision: Long, name: String?) -> Admission<Unit>,
    private val clock: () -> Long,
) {
    private val cleaning = Mutex()

    // Contact actions

    /** Gives up the route. Verified identity and history stay; nothing is resent automatically. */
    fun disconnect(contactId: String): Admission<OperationId> = local {
        val contact = store.contact(contactId) ?: return@local null
        disable(contact, ErrorCode.RouteUnavailable, revokeTrust = false)
        accepted()
    }

    /**
     * Blocking rejects the identity, revokes trust and links and stops sends. Unblocking only
     * lifts the marker: trust, route and stopped messages stay as they are.
     */
    fun setBlocked(contactId: String, blocked: Boolean): Admission<Unit> = local {
        val contact = store.contact(contactId) ?: return@local null
        val now = clock()
        for (row in store.contactsWithIdentity(contact.identity)) {
            if (!blocked) {
                if (row.blocked) store.setBlocked(row.id, false, now)
                continue
            }
            store.setBlocked(row.id, true, now)
            disable(row, ErrorCode.Blocked, revokeTrust = true)
        }
        if (blocked) {
            store.schedule(CleanupJob(CleanupKind.PeerSessions, contact.id, contact.identity), now)
            store.schedule(CleanupJob(CleanupKind.PeerRelationships, contact.id, contact.identity), now)
        }
        Admission.Accepted(Unit)
    }

    /** Ends the relationship. [deleteHistory] is the user's confirmed choice. */
    fun remove(contactId: String, deleteHistory: Boolean): Admission<OperationId> = local {
        val contact = store.contact(contactId) ?: return@local null
        disable(contact, ErrorCode.RouteUnavailable, revokeTrust = true)
        if (!contact.retired) store.retireContact(contact.id, clock())
        if (deleteHistory) erase(contact.conversationId, null)
        accepted()
    }

    /**
     * Local deletion of one message, named by its ID and row [order], or with a null [messageId] the
     * whole history and draft.
     * Trust and route are untouched, and pending delivery of deleted messages is abandoned.
     */
    fun deleteHistory(conversationId: String, messageId: String?, order: Long? = null): Admission<Unit> =
        store.transaction {
            if (messageId != null && order == null) return@transaction rejected(ErrorCode.Invalid)
            erase(conversationId, messageId, order)
            Admission.Accepted(Unit)
        }

    /**
     * The server no longer lists this link. That is not proof anyone revoked it, so the route is
     * kept and only sending pauses; trust is not affected.
     */
    fun linkMissing(linkId: String): Boolean = store.transaction {
        val now = clock()
        val contactId = store.routeMissing(linkId, now) ?: return@transaction false
        store.advanceContact(contactId, now)
        true
    }

    /** The same link, between the same endpoints, is listed again. A route the user retired stays so. */
    fun linkReturned(linkId: String): Boolean = store.transaction {
        val now = clock()
        val contactId = store.routeReturned(linkId, now) ?: return@transaction false
        store.advanceContact(contactId, now)
        true
    }

    fun setNickname(contactId: String, nickname: String?): Admission<Unit> = store.transaction {
        val contact = store.contact(contactId) ?: return@transaction rejected(ErrorCode.Invalid)
        val chosen = nickname?.trim()?.ifEmpty { null }
        if (chosen != null) {
            if (chosen.toByteArray().size > MAX_NAME_BYTES) return@transaction rejected(ErrorCode.Oversize)
            val others = store.contacts().map { NamedContact(it.id, it.identity, it.peerName, it.nickname) }
            if (nicknameTaken(others, contact.id, chosen)) {
                return@transaction rejected(ErrorCode.NicknameConflict)
            }
        }
        store.setNickname(contact.id, chosen, clock())
        Admission.Accepted(Unit)
    }

    fun setMuted(contactId: String, muted: Boolean): Admission<Unit> = store.transaction {
        val contact = store.contact(contactId) ?: return@transaction rejected(ErrorCode.Invalid)
        store.setMuted(contact.id, muted, clock())
        Admission.Accepted(Unit)
    }

    // Own profile

    /** Persists the name under the next revision. Follow with [publishOwnName]. */
    fun setOwnName(name: String): Admission<Unit> = store.transaction {
        val chosen = name.trim()
        if (chosen.isEmpty()) return@transaction rejected(ErrorCode.Invalid)
        if (chosen.toByteArray().size > MAX_NAME_BYTES) return@transaction rejected(ErrorCode.Oversize)
        val current = store.ownName() ?: return@transaction rejected(ErrorCode.SetupRequired)
        if (current.name != chosen) store.setOwnName(OwnName(chosen, current.revision + 1), clock())
        Admission.Accepted(Unit)
    }

    /**
     * Queues the current revision for every contact with a usable route. Safe to repeat; call
     * after a name change, at startup and after a route is established or repaired. Returns the
     * number of contacts that hold it.
     */
    suspend fun publishOwnName(): Int {
        val (current, contacts) = store.transaction { store.ownName() to store.contacts() }
        if (current == null) return 0
        var queued = 0
        for (contact in contacts) {
            if (contact.blocked) continue
            val conversation = uuid(contact.conversationId) ?: continue
            if (queueProfile(conversation, current.revision, current.name) is Admission.Accepted) queued++
        }
        return queued
    }

    // Server

    /**
     * Retires the configured server before another is enrolled. Identity, contacts and history
     * stay; every route is retired and nothing queued moves to a later route by itself.
     */
    fun switchServer(newOrigin: String, credentialLost: Boolean = false): Admission<OperationId> {
        var retired: String? = null
        val now = clock()
        val result: Admission<OperationId> = store.transaction {
            val server = store.activeServer() ?: return@transaction accepted()
            // With its credential lost, the same server is enrolled with anew, as a different one.
            if (!credentialLost && origin(server.origin) == origin(newOrigin)) {
                return@transaction rejected(ErrorCode.Invalid)
            }
            for (contact in store.contacts()) {
                disable(contact, ErrorCode.RouteUnavailable, revokeTrust = false, abandonSessions = false)
            }
            // Without the credential nothing at the old account can ever be removed. A queued job
            // for it would stay for good, and hold back new routes at the same address.
            if (credentialLost) {
                store.jobs().filter { it.kind == CleanupKind.Link && store.route(it.target)?.serverId == server.id }
                    .forEach { store.completeJob(it, now) }
                store.abandonLinks(server.id, now)
            } else {
                store.schedule(CleanupJob(CleanupKind.ServerSessions, "", server.origin), now)
            }
            store.retireServer(server.id, now)
            retired = server.origin
            accepted()
        }
        retired?.let {
            recover()
            if (credentialLost) sessions.abandonRoutes(RouteScope.Origin(it), now)
        }
        return result
    }

    // Cleanup

    /**
     * Gives up pending routes recorded by committed disables. Local only and idempotent; also run
     * by each disabling operation and by [runCleanup].
     */
    fun recover() {
        val now = clock()
        for (job in store.transaction { store.jobs() }.sortedBy { it.kind }) {
            if (job.routesGivenUp) continue
            val scope = store.transaction { sessionScope(job) } ?: continue
            val given = try {
                sessions.abandonRoutes(scope, job.disabledAtMs)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false // the job stays due and this is repeated
            }
            if (given) store.transaction { store.updateJob(job.copy(routesGivenUp = true), now) }
        }
    }

    /** Runs due jobs. Returns the number still outstanding, including parked ones. */
    suspend fun runCleanup(): Int = cleaning.withLock {
        recover()
        val now = clock()
        store.transaction {
            for (job in store.jobs()) {
                if (job.kind == CleanupKind.RepairWindow && (job.nextAttemptAtMs ?: 0) > now + REPAIR_WINDOW_MAX_MS) {
                    store.updateJob(job.copy(nextAttemptAtMs = now + REPAIR_WINDOW_MAX_MS), now)
                }
            }
        }
        val due = store.transaction { store.jobs() }
            .filter { (it.nextAttemptAtMs ?: 0) <= now }
            .sortedBy { it.kind }
        for (job in due) {
            val outcome = try {
                attempt(job)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Outcome.Retry(null)
            }
            store.transaction {
                val at = clock()
                when (outcome) {
                    Outcome.Done -> store.completeJob(job, at)
                    is Outcome.Retry -> {
                        val delay = CLEANUP_DELAYS_MS[minOf(job.attempts, CLEANUP_DELAYS_MS.lastIndex)]
                        val hinted = (outcome.afterSeconds ?: 0).coerceIn(0, 31_536_000) * 1_000
                        store.updateJob(
                            job.copy(
                                attempts = job.attempts + 1, nextAttemptAtMs = at + maxOf(delay, hinted),
                                error = "pending",
                            ),
                            at,
                        )
                    }
                    is Outcome.Parked -> store.updateJob(
                        job.copy(
                            attempts = job.attempts + 1, nextAttemptAtMs = CleanupJob.PARKED,
                            error = outcome.error,
                        ),
                        at,
                    )
                }
            }
        }
        store.transaction { cleanupJobs().size }
    }

    /** Outstanding remote or engine cleanup for a contact; nothing here is confirmed remotely. */
    fun pendingCleanup(contactId: String): List<CleanupJob> =
        store.transaction { cleanupJobs().filter { it.contactId == contactId } }

    /** Explicit user retry, including parked jobs. */
    suspend fun retryCleanup(contactId: String): Admission<OperationId> {
        store.transaction {
            val now = clock()
            cleanupJobs().filter { it.contactId == contactId }
                .forEach { store.updateJob(it.copy(nextAttemptAtMs = null), now) }
        }
        runCleanup()
        return if (pendingCleanup(contactId).isEmpty()) accepted()
        else Admission.Rejected(ChatError(ErrorCode.CleanupPending, true, NextAction.Retry))
    }

    // Internals

    private sealed interface Outcome {
        data object Done : Outcome
        data class Retry(val afterSeconds: Long?) : Outcome
        data class Parked(val error: String) : Outcome
    }

    private suspend fun attempt(job: CleanupJob): Outcome = when (job.kind) {
        CleanupKind.RouteSessions, CleanupKind.PeerSessions, CleanupKind.ServerSessions -> {
            val scope = store.transaction { sessionScope(job) }
            // [recover] ran first; a job it could not finish there is retried.
            if (scope == null || (job.routesGivenUp && sessions.cleanUp(scope))) Outcome.Done
            else Outcome.Retry(null)
        }
        CleanupKind.Relationship -> {
            trust.revoke(job.target)
            Outcome.Done
        }
        CleanupKind.PeerRelationships -> {
            for (id in trust.activeRelationships(job.target)) {
                // Checked per relationship: an unblock and re-pair must not be undone later.
                if (!store.transaction { blocked(job.target) }) break
                trust.revoke(id)
            }
            Outcome.Done
        }
        CleanupKind.Link -> revokeLink(job)
        CleanupKind.RepairWindow -> Outcome.Done // due means its deadline passed
    }

    private suspend fun revokeLink(job: CleanupJob): Outcome {
        val route = store.transaction {
            val route = store.route(job.target)
            // A link ID has one route row, so an inactive row means nothing else uses the link.
            route?.takeUnless { it.active }
        } ?: return Outcome.Done
        val link = uuid(route.linkId) ?: return Outcome.Parked(ErrorCode.Invalid.name)
        val transport = transports(route.serverId) ?: return Outcome.Retry(null)
        val result = transport.revokeLink(link)
        if (result is TransportResult.Failed && result.kind != TransportFailure.NotFound) {
            return when (result.kind) {
                TransportFailure.Temporary, TransportFailure.Uncertain, TransportFailure.RateLimited ->
                    Outcome.Retry(result.retryAfterSeconds)
                else -> Outcome.Parked(result.kind.name)
            }
        }
        store.transaction { store.markLinkRevoked(route.id, clock()) }
        return Outcome.Done
    }

    /** Call inside a transaction. */
    private fun cleanupJobs() = store.jobs().filter { it.kind != CleanupKind.RepairWindow }

    /** Null for jobs that are not about sessions, or whose block has been lifted. */
    private fun sessionScope(job: CleanupJob): RouteScope? = when (job.kind) {
        CleanupKind.RouteSessions -> RouteScope.Relationship(job.target)
        CleanupKind.PeerSessions -> RouteScope.Peer(job.target).takeIf { blocked(job.target) }
        CleanupKind.ServerSessions -> RouteScope.Origin(job.target)
        else -> null
    }

    private fun blocked(identity: String) = store.contactsWithIdentity(identity).any { it.blocked }

    /** Commits [block] and then gives up pending routes. Null from [block] means unknown contact. */
    private fun <T> local(block: () -> Admission<T>?): Admission<T> {
        val result = store.transaction(block) ?: return rejected(ErrorCode.Invalid)
        recover()
        return result
    }

    /** Call inside a transaction. */
    private fun disable(
        contact: LifecycleContact,
        reason: ErrorCode,
        revokeTrust: Boolean,
        abandonSessions: Boolean = true,
    ) {
        val now = clock()
        for (route in store.retireRoutes(contact.id, now)) {
            store.schedule(CleanupJob(CleanupKind.Link, contact.id, route), now)
        }
        contact.relationshipId?.let {
            if (abandonSessions) store.schedule(CleanupJob(CleanupKind.RouteSessions, contact.id, it), now)
            if (revokeTrust) store.schedule(CleanupJob(CleanupKind.Relationship, contact.id, it), now)
        }
        if (revokeTrust) store.revokeTrust(contact.id, now)
        // Later and retained packets then follow the disconnect rules.
        store.jobs().filter { it.kind == CleanupKind.RepairWindow && it.contactId == contact.id }
            .forEach { store.completeJob(it, now) }
        store.haltMessages(contact.identity, reason, now)
        store.advanceContact(contact.id, now)
    }

    /** Call inside a transaction. */
    private fun erase(conversationId: String, messageId: String?, order: Long? = null) {
        val now = clock()
        for (entry in store.history(conversationId)) {
            if (messageId != null && (entry.messageId != messageId || entry.order != order)) continue
            // Erased first, so that abandonment also drops the payload of a delivered message.
            store.erase(conversationId, entry, now)
            if (entry.outgoing) uuid(entry.messageId)?.let { abandon(entry.recipient, it) }
        }
        store.refreshConversation(conversationId, clearDraft = messageId == null, now)
    }

    private fun origin(value: String) = value.trim().trimEnd('/').lowercase()

    private fun uuid(value: String): UUID? =
        try { UUID.fromString(value) } catch (_: IllegalArgumentException) { null }

    private fun accepted(): Admission<OperationId> = Admission.Accepted(OperationId(UUID.randomUUID()))

    private fun rejected(code: ErrorCode) = Admission.Rejected(ChatError(code, false, NextAction.None))
}
