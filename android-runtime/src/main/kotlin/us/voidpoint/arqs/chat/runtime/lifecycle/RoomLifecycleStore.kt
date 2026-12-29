package us.voidpoint.arqs.chat.runtime.lifecycle

import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.core.lifecycle.ActiveServer
import us.voidpoint.arqs.chat.core.lifecycle.CleanupJob
import us.voidpoint.arqs.chat.core.lifecycle.CleanupKind
import us.voidpoint.arqs.chat.core.lifecycle.HistoryEntry
import us.voidpoint.arqs.chat.core.lifecycle.LifecycleContact
import us.voidpoint.arqs.chat.core.lifecycle.LifecycleRoute
import us.voidpoint.arqs.chat.core.lifecycle.LifecycleStore
import us.voidpoint.arqs.chat.core.lifecycle.OwnName
import us.voidpoint.arqs.chat.runtime.storage.RouteEntity
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.CleanupState
import us.voidpoint.arqs.chat.runtime.storage.CleanupTaskEntity
import us.voidpoint.arqs.chat.runtime.storage.CleanupType
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.Direction
import us.voidpoint.arqs.chat.runtime.storage.EnrollmentStatus
import us.voidpoint.arqs.chat.runtime.storage.Evidence
import us.voidpoint.arqs.chat.runtime.storage.MessageTombstoneEntity
import us.voidpoint.arqs.chat.runtime.storage.OutboxState
import us.voidpoint.arqs.chat.runtime.storage.RouteState
import us.voidpoint.arqs.chat.runtime.storage.SendStatus
import us.voidpoint.arqs.chat.runtime.storage.ServerState
import us.voidpoint.arqs.chat.runtime.storage.Trust

private const val TARGET = "life."
private const val GIVEN_UP = "routes-given-up"

/** States in which the outbound workflow still acts on its own. */
private val SCHEDULED = setOf(OutboxState.Pending, OutboxState.Waiting, OutboxState.Sending)

/** [LifecycleStore] over the shared Room database. Calls block; keep them off the main thread. */
class RoomLifecycleStore(private val chat: ChatStore) : LifecycleStore {
    private val app get() = chat.installationDao()
    private val messages get() = chat.messageDao()
    private val outbox get() = chat.outboxDao()
    private val transport get() = chat.transportDao()

    override fun <T> transaction(block: () -> T): T = chat.inTransaction(block)

    override fun contact(id: String): LifecycleContact? = app.contact(id)?.toContact()

    override fun contacts(): List<LifecycleContact> = app.activeContacts().map { it.toContact() }

    // No DAO query finds removed rows or retired routes by owner, so these read the database directly.
    override fun contactsWithIdentity(identity: String): List<LifecycleContact> =
        ids("SELECT id FROM contact WHERE identityId = ? OR activeIdentityId = ? ORDER BY id", identity, identity)
            .mapNotNull(::contact)

    override fun setBlocked(contactId: String, blocked: Boolean, nowMs: Long) =
        update(contactId) { it.copy(blocked = blocked) }

    override fun revokeTrust(contactId: String, nowMs: Long) = update(contactId) { it.copy(trust = Trust.Revoked) }

    override fun retireContact(contactId: String, nowMs: Long) =
        update(contactId) { it.copy(activeIdentityId = null, retiredAtMs = nowMs, receivedAvatarRef = null, receivedAvatarRevision = 0) }

    override fun advanceContact(contactId: String, nowMs: Long) =
        update(contactId) { it.copy(updatedAtMs = maxOf(nowMs, it.updatedAtMs + 1)) }

    // Presentation changes leave updatedAtMs alone: it guards route and relationship binding.
    override fun setNickname(contactId: String, nickname: String?, nowMs: Long) =
        update(contactId) { it.copy(nickname = nickname) }

    override fun setMuted(contactId: String, muted: Boolean, nowMs: Long) {
        update(contactId) { it.copy(muted = muted) }
        app.conversationByContact(contactId)?.let { app.setMuted(it.id, muted, nowMs) }
    }

    override fun retireRoutes(contactId: String, nowMs: Long): List<String> {
        val ids = ids("SELECT id FROM route WHERE contactId = ? AND status NOT IN ('Revoked', 'Unrevocable') ORDER BY id", contactId)
        for (id in ids) setRoute(id, RouteState.CleanupPending, nowMs)
        return ids
    }

    /**
     * Retires a route that a new one replaced and schedules revocation of its link, and of no other.
     * Call inside the transaction that records the new route.
     */
    fun replaceRoute(routeId: String, nowMs: Long) {
        val row = transport.route(routeId) ?: return
        setRoute(routeId, RouteState.CleanupPending, nowMs)
        schedule(CleanupJob(CleanupKind.Link, row.contactId, routeId), nowMs)
    }

    /**
     * Saves a link that was verified but may not be used, as a retired route of the account that
     * holds it, so that it is revoked with that account's credential. Call inside a transaction,
     * for a link that has no route row.
     */
    fun condemnLink(contactId: String, serverId: Int, linkId: String, local: String, remote: String, nowMs: Long) {
        val id = chat.newId()
        transport.insertRoute(
            RouteEntity(
                id = id, linkId = linkId, contactId = contactId, serverId = serverId, localEndpoint = local,
                remoteEndpoint = remote, status = RouteState.CleanupPending,
                generation = transport.latestRouteGeneration(contactId)?.let { it + 1 } ?: 0L, activeKey = null,
                createdAtMs = nowMs, updatedAtMs = nowMs, retiredAtMs = nowMs,
            ),
        )
        schedule(CleanupJob(CleanupKind.Link, contactId, id), nowMs)
    }

    override fun routeMissing(linkId: String, nowMs: Long): String? =
        moveCurrent(linkId, RouteState.Active, RouteState.Unavailable, nowMs)

    override fun routeReturned(linkId: String, nowMs: Long): String? =
        moveCurrent(linkId, RouteState.Unavailable, RouteState.Active, nowMs)?.also { contactId ->
            app.contact(contactId)?.activeIdentityId?.let(outbox::releaseWaitingForLink)
        }

    /** Changes a route that is still the contact's current one, and nothing else about it. */
    private fun moveCurrent(linkId: String, from: RouteState, to: RouteState, nowMs: Long): String? {
        val id = ids("SELECT id FROM route WHERE linkId = ? AND activeKey IS NOT NULL", linkId).firstOrNull()
            ?: return null
        val row = transport.route(id)?.takeIf { it.status == from } ?: return null
        transport.updateRoute(row.copy(status = to, updatedAtMs = nowMs))
        return row.contactId
    }

    override fun route(routeId: String): LifecycleRoute? = transport.route(routeId)?.let {
        LifecycleRoute(it.id, it.linkId, it.serverId, it.activeKey != null)
    }

    override fun markLinkRevoked(routeId: String, nowMs: Long) {
        if (transport.route(routeId)?.activeKey == null) setRoute(routeId, RouteState.Revoked, nowMs)
    }

    override fun haltMessages(recipient: String, reason: ErrorCode, nowMs: Long) {
        val local = mutableMapOf<String, String>()
        for (item in outbox.outboxFor(recipient, "Message")) {
            // An accepted but unreceipted file is failed too.
            val unreceiptedFile = item.payload?.firstOrNull() == 0.toByte() &&
                item.state != OutboxState.Terminal && item.state != OutboxState.Failed
            if (item.state !in SCHEDULED && !unreceiptedFile) continue
            outbox.updateOutbox(
                item.copy(
                    state = OutboxState.Failed, nextAttemptAtMs = null, lastError = reason.name, updatedAtMs = nowMs,
                ),
            )
            item.conversationId?.let { local[item.dedupeKey] = it }
        }
        for (conversationId in local.values.toSet()) {
            val halted = messages.unconfirmedOutgoing(conversationId).filter {
                it.recipientIdentityId == recipient && it.messageId in local
            }
            for (row in halted) {
                messages.updateMessage(
                    row.copy(
                        sendStatus = SendStatus.Failed, retryable = true, failureReason = reason.name,
                        updatedAtMs = maxOf(row.updatedAtMs, nowMs),
                    ),
                )
            }
        }
    }

    override fun history(conversationId: String): List<HistoryEntry> = messages.historyKeys(conversationId).map {
        HistoryEntry(
            it.recipientIdentityId, it.senderIdentityId, it.messageId, it.direction == Direction.Outgoing, it.localOrder,
        )
    }

    override fun erase(conversationId: String, entry: HistoryEntry, nowMs: Long) {
        if (messages.tombstone(entry.recipient, entry.sender, entry.messageId) == null) {
            messages.insertTombstone(
                MessageTombstoneEntity(
                    entry.recipient, entry.sender, entry.messageId, conversationId, nowMs, "local", null,
                ),
            )
        }
        messages.deleteMessage(entry.recipient, entry.sender, entry.messageId)
        // Its file is swept once this transaction has committed.
        chat.fileDao().delete(entry.recipient, entry.sender, entry.messageId)
    }

    override fun refreshConversation(conversationId: String, clearDraft: Boolean, nowMs: Long) {
        val conversation = app.conversation(conversationId) ?: return
        val rows = messages.historyKeys(conversationId)
        app.updateConversation(
            conversation.copy(
                draft = if (clearDraft) null else conversation.draft,
                draftReplyToId = if (clearDraft) null else conversation.draftReplyToId,
                unreadCount = minOf(conversation.unreadCount, rows.count { it.direction == Direction.Incoming }),
                lastMessageAtMs = rows.lastOrNull()?.acceptedAtMs,
                updatedAtMs = nowMs,
            ),
        )
    }

    override fun ownName(): OwnName? = app.installation()?.let { OwnName(it.displayName, it.displayNameRevision) }

    override fun setOwnName(name: OwnName, nowMs: Long) {
        val current = checkNotNull(app.installation())
        app.updateInstallation(
            current.copy(displayName = name.name, displayNameRevision = name.revision, updatedAtMs = nowMs),
        )
    }

    override fun activeServer(): ActiveServer? = transport.activeServer()?.let { ActiveServer(it.id, it.origin) }

    override fun abandonLinks(serverId: Int, nowMs: Long) {
        val ids = ids("SELECT id FROM route WHERE serverId = ? AND status != 'Revoked' ORDER BY id", serverId.toString())
        for (id in ids) setRoute(id, RouteState.Unrevocable, nowMs)
    }

    override fun retireServer(serverId: Int, nowMs: Long) {
        transport.server(serverId)?.let {
            transport.updateServer(
                it.copy(
                    activeKey = null, enrollmentState = ServerState.Retired, retiredAtMs = nowMs, updatedAtMs = nowMs,
                ),
            )
        }
        app.installation()?.let {
            app.updateInstallation(
                it.copy(activeServerId = null, enrollmentStatus = EnrollmentStatus.Unconfigured, updatedAtMs = nowMs),
            )
        }
    }

    override fun schedule(job: CleanupJob, nowMs: Long) {
        val current = transport.cleanupTask(taskId(job))
        if (current != null) {
            transport.updateCleanupTask(
                // createdAtMs is the time of the disable that scheduled the job, so a repeat renews it.
                current.copy(
                    state = CleanupState.Pending, nextAttemptAtMs = null, terminalReason = null,
                    createdAtMs = nowMs, updatedAtMs = nowMs,
                ),
            )
            return
        }
        transport.insertCleanupTask(
            CleanupTaskEntity(
                id = taskId(job), type = type(job.kind), targetKind = TARGET + job.kind.name, targetId = job.target,
                state = CleanupState.Pending, attemptCount = 0, nextAttemptAtMs = null, lastError = null,
                terminalReason = null, createdAtMs = nowMs, updatedAtMs = nowMs,
            ),
        )
    }

    override fun jobs(): List<CleanupJob> = transport.dueCleanup(Long.MAX_VALUE, Int.MAX_VALUE).mapNotNull {
        if (!it.targetKind.startsWith(TARGET)) return@mapNotNull null
        val kind = CleanupKind.valueOf(it.targetKind.removePrefix(TARGET))
        val contactId = it.id.removePrefix(CleanupJob.storageId(kind, "", "").dropLast(1)).substringBefore(':')
        CleanupJob(
            kind, contactId, it.targetId, it.attemptCount, it.nextAttemptAtMs, it.lastError,
            routesGivenUp = it.terminalReason == GIVEN_UP, disabledAtMs = it.createdAtMs,
        )
    }

    override fun updateJob(job: CleanupJob, nowMs: Long) {
        val current = transport.cleanupTask(taskId(job)) ?: return
        transport.updateCleanupTask(
            current.copy(
                state = if (job.error == null) CleanupState.Pending else CleanupState.Failed,
                attemptCount = job.attempts, nextAttemptAtMs = job.nextAttemptAtMs, lastError = job.error,
                terminalReason = GIVEN_UP.takeIf { job.routesGivenUp },
                updatedAtMs = nowMs,
            ),
        )
    }

    override fun completeJob(job: CleanupJob, nowMs: Long) {
        val current = transport.cleanupTask(taskId(job)) ?: return
        transport.updateCleanupTask(
            current.copy(state = CleanupState.Done, nextAttemptAtMs = null, lastError = null, updatedAtMs = nowMs),
        )
    }

    private fun taskId(job: CleanupJob) = CleanupJob.storageId(job.kind, job.contactId, job.target)

    private fun type(kind: CleanupKind) = when (kind) {
        CleanupKind.Link -> CleanupType.RouteRetire
        CleanupKind.ServerSessions -> CleanupType.ServerRetire
        CleanupKind.RepairWindow -> CleanupType.Other
        else -> CleanupType.ContactRemove
    }

    private fun setRoute(routeId: String, status: RouteState, nowMs: Long) {
        val row = transport.route(routeId) ?: return
        transport.updateRoute(
            row.copy(status = status, activeKey = null, retiredAtMs = row.retiredAtMs ?: nowMs, updatedAtMs = nowMs),
        )
    }

    private fun update(contactId: String, change: (ContactEntity) -> ContactEntity) {
        app.contact(contactId)?.let { app.updateContact(change(it)) }
    }

    private fun ids(sql: String, vararg args: String): List<String> =
        chat.supportDatabase().query(sql, arrayOf<Any>(*args)).use { cursor ->
            generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toList()
        }

    private fun ContactEntity.toContact() = LifecycleContact(
        id = id, identity = identityId, relationshipId = relationshipId, conversationId = conversationId,
        peerName = peerName, nickname = nickname, blocked = blocked, retired = retiredAtMs != null,
    )
}
