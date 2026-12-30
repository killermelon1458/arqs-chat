package us.voidpoint.arqs.chat.runtime.outbound

import us.voidpoint.arqs.chat.core.outbound.Dispatch
import us.voidpoint.arqs.chat.core.outbound.GROUP_ACK_KEY
import us.voidpoint.arqs.chat.core.outbound.GROUP_EVENT_KEY
import java.util.UUID
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.Evidence
import us.voidpoint.arqs.chat.contract.SendStatus
import us.voidpoint.arqs.chat.core.outbound.OutboundItem
import us.voidpoint.arqs.chat.core.outbound.OutboundKind
import us.voidpoint.arqs.chat.core.outbound.OutboundMessage
import us.voidpoint.arqs.chat.core.outbound.OutboundPacket
import us.voidpoint.arqs.chat.core.outbound.OutboundPath
import us.voidpoint.arqs.chat.core.outbound.OutboundState
import us.voidpoint.arqs.chat.core.outbound.OutboundStore
import us.voidpoint.arqs.chat.core.outbound.PacketOrigin
import us.voidpoint.arqs.chat.core.outbound.PathResult
import us.voidpoint.arqs.chat.core.outbound.ReceiptProgress
import us.voidpoint.arqs.chat.core.outbound.ReceiptRequest
import us.voidpoint.arqs.chat.core.outbound.ReplyIntent
import us.voidpoint.arqs.chat.core.ports.isFileFrame
import us.voidpoint.arqs.chat.runtime.files.LocalFiles
import us.voidpoint.arqs.chat.runtime.groups.saveDelivery
import us.voidpoint.arqs.chat.runtime.reactions.GROUP_REACTION_KEY
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.Direction
import us.voidpoint.arqs.chat.runtime.storage.Evidence as StoredEvidence
import us.voidpoint.arqs.chat.runtime.storage.GroupState
import us.voidpoint.arqs.chat.runtime.storage.IncomingMessage
import us.voidpoint.arqs.chat.runtime.storage.MessageEntity
import us.voidpoint.arqs.chat.runtime.storage.MessageInsertion
import us.voidpoint.arqs.chat.runtime.storage.OutboxAttemptEntity
import us.voidpoint.arqs.chat.runtime.storage.OutboxItemEntity
import us.voidpoint.arqs.chat.runtime.storage.OutboxKind
import us.voidpoint.arqs.chat.runtime.storage.OutboxState
import us.voidpoint.arqs.chat.runtime.storage.ReceiptKind
import us.voidpoint.arqs.chat.runtime.storage.ReceiptState
import us.voidpoint.arqs.chat.runtime.storage.RouteState
import us.voidpoint.arqs.chat.runtime.storage.SendStatus as StoredStatus
import us.voidpoint.arqs.chat.runtime.storage.ServerState
import us.voidpoint.arqs.chat.runtime.storage.Trust

/**
 * [OutboundStore] over the shared Room database. [localIdentity] is the local full identity in
 * hex, the sender scope of every outgoing message. Calls block; keep them off the main thread.
 */
class RoomOutboundStore(
    private val chat: ChatStore,
    private val localIdentity: () -> String,
    /** Keeps file payloads and their envelopes out of rows; rows hold references instead. */
    private val files: LocalFiles? = null,
    /** False while group chats are switched off. */
    private val groups: () -> Boolean = { true },
) : OutboundStore {
    private val app get() = chat.installationDao()
    private val messages get() = chat.messageDao()
    private val outbox get() = chat.outboxDao()
    private val transport get() = chat.transportDao()

    override fun dispatch(item: OutboundItem): Dispatch = when (item.kind) {
        OutboundKind.Message -> entity(item.recipient, UUID.fromString(item.key))
            ?.takeIf { it.direction == Direction.Outgoing }?.let { Dispatch.Send }
            ?: chat.groupDao().delivery(item.recipient, item.key)?.let { delivery ->
                when {
                    !groups() -> Dispatch.Hold
                    delivery.gone -> Dispatch.End
                    else -> groupDispatch(delivery.groupId, item.recipient)
                }
            } ?: Dispatch.Send
        OutboundKind.Receipt -> groupOf(item.recipient, item.key.substringAfterLast(':'))
            ?.let { if (!groups()) Dispatch.Hold else groupDispatch(it, item.recipient) }
            ?: Dispatch.Send
        OutboundKind.Control -> when {
            item.key.startsWith(GROUP_EVENT_KEY) || item.key.startsWith(GROUP_ACK_KEY) ->
                if (groups()) Dispatch.Send else Dispatch.Hold
            item.key.startsWith(GROUP_REACTION_KEY) -> if (!groups()) Dispatch.Hold else
                groupDispatch(item.key.removePrefix(GROUP_REACTION_KEY).substringBefore(':'), item.recipient)
            // An offer or an acceptance still waiting when the transfer ended is not said any more.
            item.key.startsWith("offer:") || item.key.startsWith("accept:") -> {
                val id = item.key.substringAfter(':').substringBeforeLast('#')
                val state = chat.transferDao().transfer(item.relationshipId, id)?.state
                if (state == "Cancelled" || state == "Failed") Dispatch.End else Dispatch.Send
            }
            else -> Dispatch.Send
        }
        else -> Dispatch.Send
    }

    /** The group of a message from [sender], also once it is deleted here: its deletion record names the chat. */
    private fun groupOf(sender: String, messageId: String): String? =
        chat.groupDao().message(sender, messageId)?.groupId
            ?: messages.tombstone(localIdentity(), sender, messageId)
                ?.let { chat.groupDao().byConversation(it.conversationId)?.groupId }

    /** A group's messages and receipts go only while it is active, between members still in it. */
    private fun groupDispatch(groupId: String, recipient: String): Dispatch {
        val dao = chat.groupDao()
        val group = dao.group(groupId) ?: return Dispatch.End
        if (group.state != GroupState.Active) return Dispatch.End
        val members = dao.members(groupId)
        if (members.none { it.fingerprint == recipient && it.exit == null }) return Dispatch.End
        // While another member's trust is in question nothing of the group is written to anyone.
        val inQuestion = members.filter { it.exit == null && it.fingerprint != group.localIdentity }.any {
            val contact = app.contactByActiveIdentity(it.fingerprint)
            contact == null || contact.blocked || contact.retiredAtMs != null || contact.trust != Trust.Verified
        }
        return if (inQuestion) Dispatch.Hold else Dispatch.Send
    }

    override fun sendsReadReceipts(): Boolean = chat.installation()?.sendReadReceipts != false

    override fun <T> transaction(block: () -> T): T = chat.inTransaction(block)

    override fun path(conversationId: UUID): PathResult {
        val contact = app.conversation(conversationId.toString())?.let { app.contact(it.contactId) }
            ?: return permanent(ErrorCode.Invalid)
        val identity = contact.activeIdentityId
        if (identity == null || contact.retiredAtMs != null) return permanent(ErrorCode.RouteUnavailable)
        if (contact.blocked) return permanent(ErrorCode.Blocked)
        if (contact.trust == Trust.ReplacementRequired) return permanent(ErrorCode.ReplacementRequired)
        if (contact.trust != Trust.Verified) return permanent(ErrorCode.VerificationRequired)
        val relationship = contact.relationshipId ?: return permanent(ErrorCode.VerificationRequired)
        val route = transport.activeRoute(contact.id) ?: return permanent(ErrorCode.RouteUnavailable)
        if (route.status == RouteState.Pending) return PathResult.Unavailable(ErrorCode.RouteUnavailable, false)
        val missing = route.status == RouteState.Unavailable
        if (route.status != RouteState.Active && !missing) return permanent(ErrorCode.RouteUnavailable)
        val server = transport.server(route.serverId)
        if (server?.activeKey == null) return permanent(ErrorCode.RouteUnavailable)
        if (server.enrollmentState != ServerState.Active) {
            return PathResult.Unavailable(ErrorCode.Temporary, false)
        }
        val from = uuid(route.localEndpoint) ?: return permanent(ErrorCode.RouteUnavailable)
        val to = uuid(route.remoteEndpoint) ?: return permanent(ErrorCode.RouteUnavailable)
        val path = OutboundPath(identity, relationship, route.id, route.generation, from, to)
        return if (missing) PathResult.Unavailable(ErrorCode.RouteUnavailable, false, path) else PathResult.Ready(path)
    }

    /**
     * A recipient's copy of a group message is a message of its own here: it has its own evidence
     * and status, and travels on the member's direct conversation.
     */
    private fun groupCopy(recipient: String, id: UUID): OutboundMessage? {
        val delivery = chat.groupDao().delivery(recipient, id.toString()) ?: return null
        if (delivery.localIdentity != localIdentity()) return null
        val row = messages.message(delivery.localIdentity, delivery.localIdentity, delivery.messageId) ?: return null
        val conversation = outbox.outboxDedupe(recipient, OutboundKind.Message.name, id.toString())?.conversationId
            ?: app.contactByActiveIdentity(recipient)?.conversationId ?: return null
        return OutboundMessage(
            id = id,
            conversationId = UUID.fromString(conversation),
            recipient = recipient,
            text = row.content,
            replyTo = row.replyToId?.let(UUID::fromString),
            digest = row.contentDigest,
            evidence = Evidence.valueOf(delivery.evidence.name),
            status = delivery.sendStatus?.let { SendStatus.valueOf(it.name) },
            retryable = delivery.retryable,
            failure = delivery.failureReason,
            createdAtMs = row.acceptedAtMs,
            updatedAtMs = delivery.updatedAtMs,
            contentType = row.contentType,
        )
    }

    override fun message(recipient: String, id: UUID): OutboundMessage? =
        entity(recipient, id)?.takeIf { it.direction == Direction.Outgoing }?.let {
            OutboundMessage(
                id = id,
                conversationId = UUID.fromString(it.conversationId),
                recipient = recipient,
                text = it.content,
                replyTo = it.replyToId?.let(UUID::fromString),
                digest = it.contentDigest,
                evidence = Evidence.valueOf(it.evidence.name),
                status = it.sendStatus?.let { status -> SendStatus.valueOf(status.name) },
                retryable = it.retryable,
                failure = it.failureReason,
                createdAtMs = it.acceptedAtMs,
                updatedAtMs = it.updatedAtMs,
                contentType = it.contentType,
            )
        } ?: groupCopy(recipient, id)

    override fun isDeleted(recipient: String, id: UUID): Boolean =
        messages.tombstone(recipient, localIdentity(), id.toString()) != null

    override fun insertMessage(message: OutboundMessage) {
        val inserted = chat.insertMessageIfAbsent(
            message.recipient,
            IncomingMessage(
                messageId = message.id.toString(),
                conversationId = message.conversationId.toString(),
                senderIdentityId = localIdentity(),
                direction = Direction.Outgoing,
                contentType = message.contentType,
                content = message.text,
                contentDigest = message.digest,
                replyToId = message.replyTo?.toString(),
                senderTimestampMs = message.createdAtMs,
                evidence = StoredEvidence.valueOf(message.evidence.name),
                sendStatus = message.status?.let { StoredStatus.valueOf(it.name) },
                retryable = message.retryable,
                failureReason = message.failure,
                acceptedAtMs = message.createdAtMs,
                updatedAtMs = message.updatedAtMs,
            ),
        )
        check(inserted is MessageInsertion.Inserted) { "Outgoing message was not admitted" }
        app.conversation(message.conversationId.toString())?.let {
            app.updateConversation(it.copy(lastMessageAtMs = message.createdAtMs, updatedAtMs = message.createdAtMs))
        }
    }

    /** Writes attempt state only; identity, content and ordering are immutable. */
    override fun updateMessage(message: OutboundMessage) {
        val current = entity(message.recipient, message.id) ?: run {
            val delivery = chat.groupDao().delivery(message.recipient, message.id.toString()) ?: return
            chat.saveDelivery(
                delivery.copy(
                    evidence = StoredEvidence.valueOf(message.evidence.name),
                    sendStatus = message.status?.let { StoredStatus.valueOf(it.name) },
                    retryable = message.retryable && !delivery.gone,
                    failureReason = message.failure,
                    updatedAtMs = message.updatedAtMs,
                ),
            )
            return
        }
        messages.updateMessage(
            current.copy(
                evidence = StoredEvidence.valueOf(message.evidence.name),
                sendStatus = message.status?.let { StoredStatus.valueOf(it.name) },
                retryable = message.retryable,
                failureReason = message.failure,
                updatedAtMs = message.updatedAtMs,
            ),
        )
    }

    override fun item(id: String): OutboundItem? = outbox.outbox(id)?.toItem()

    override fun itemByKey(recipient: String, kind: OutboundKind, key: String): OutboundItem? =
        outbox.outboxDedupe(recipient, kind.name, key)?.toItem()

    override fun items(recipient: String, kind: OutboundKind): List<OutboundItem> =
        outbox.outboxFor(recipient, kind.name).map { it.toItem() }

    override fun insertItem(item: OutboundItem) {
        val row = item.toEntity()
        val payload = item.payload
        outbox.insertOutbox(
            if (files != null && payload != null && isFileFrame(payload)) {
                row.copy(payload = files.reference(payload))
            } else {
                row
            },
        )
    }

    /** A payload never changes, so a row keeps its stored form until the payload is dropped. */
    override fun updateItem(item: OutboundItem) {
        val row = item.toEntity()
        val stored = outbox.outbox(item.id)?.payload
        check(outbox.updateOutbox(if (row.payload == null) row else row.copy(payload = stored)) == 1)
    }

    override fun resendable(
        recipient: String, relationshipId: String, maxRepeats: Int, repeatedBefore: Long, limit: Int,
    ): List<String> =
        outbox.resendable(recipient, relationshipId, GROUP_EVENT_KEY, maxRepeats, repeatedBefore, limit)

    override fun runnable(nowMs: Long, limit: Int): List<String> =
        outbox.runnable(nowMs, limit).map { it.id }

    override fun earlierText(item: OutboundItem): String? {
        val earlier = outbox.earlierTexts(item.recipient, item.id, item.createdAtMs).ifEmpty { return null }
        fun group(key: String) = chat.groupDao().delivery(item.recipient, key)?.groupId
        val group = group(item.key)
        return earlier.firstOrNull { group(it.key) == group }?.id
    }

    /** Works on the raw row, so a row that cannot be mapped still leaves the due window. */
    override fun postpone(itemId: String, nowMs: Long, untilMs: Long) {
        val row = outbox.outbox(itemId) ?: return
        val next = row.nextAttemptAtMs
        if (next != null && next > nowMs) return
        outbox.updateOutbox(row.copy(nextAttemptAtMs = untilMs, lastError = "internal-error", updatedAtMs = nowMs))
    }

    override fun packets(itemId: String): List<OutboundPacket> = outbox.attempts(itemId).map {
        OutboundPacket(
            itemId = it.outboxId,
            number = it.attemptNumber,
            packetId = UUID.fromString(it.packetId),
            envelope = resolve(it.envelope) ?: ByteArray(0),
            request = it.serializedSubmission,
            origin = PacketOrigin.valueOf(it.origin),
            requestedTtlSeconds = it.requestedTtlSeconds,
            createdAtMs = it.submittedAtMs,
            lastSubmittedAtMs = it.lastSubmittedAtMs,
            retryCount = it.retryCount,
            retryDeadlineMs = it.retryDeadlineMs,
            nextRetryAtMs = it.nextRetryAtMs,
            accepted = it.acceptanceEvidence != null,
            serverExpiresAtMs = it.serverExpiresAtMs,
            errorCode = it.errorCode,
            terminal = it.terminal,
            rateTimesMs = times(it.rateTimesMs),
        )
    }

    override fun insertPacket(packet: OutboundPacket) {
        val row = packet.toEntity()
        val payload = outbox.outbox(packet.itemId)?.payload
        outbox.insertAttempt(
            if (files != null && payload != null && files.isReference(payload)) {
                row.copy(envelope = files.reference(packet.envelope))
            } else {
                row
            },
        )
    }

    override fun updatePacket(packet: OutboundPacket) {
        val stored = checkNotNull(outbox.attempt(packet.itemId, packet.number))
        check(outbox.updateAttempt(packet.toEntity().copy(envelope = stored.envelope)) == 1)
    }

    override fun rateTimesSince(sinceMs: Long): List<Long> =
        outbox.rateTimes(sinceMs).flatMap { times(it) }.filter { it > sinceMs }

    override fun pendingReceipts(nowMs: Long, limit: Int): List<ReceiptRequest> =
        outbox.pendingReceipts(nowMs, limit).mapNotNull {
            val conversationId = uuid(it.conversationId)
            val target = uuid(it.targetMessageId)
            if (conversationId == null || target == null) {
                setReceipt(it.id, ReceiptProgress.Failed, null, ErrorCode.Invalid.name)
                return@mapNotNull null
            }
            // A receipt for a group message says which group it was in.
            val group = groupOf(it.recipientIdentityId, it.targetMessageId)
            ReceiptRequest(
                groupId = group,
                id = it.id,
                recipient = it.recipientIdentityId,
                conversationId = conversationId,
                targetMessageId = target,
                intent = ReplyIntent.valueOf(it.kind.name),
                createdAtMs = it.createdAtMs,
            )
        }

    override fun setReceipt(id: String, progress: ReceiptProgress, nextAttemptAtMs: Long?, reason: String?) {
        val intent = outbox.receiptIntent(id) ?: return
        outbox.updateReceiptIntent(
            intent.copy(
                state = ReceiptState.valueOf(progress.name),
                nextAttemptAtMs = nextAttemptAtMs,
                lastError = reason,
            ),
        )
    }

    override fun settleReceipt(
        recipient: String, intent: ReplyIntent, targetMessageId: UUID, progress: ReceiptProgress,
    ) {
        val kind = ReceiptKind.valueOf(intent.name)
        val row = outbox.receiptIntentFor(recipient, kind.name, targetMessageId.toString()) ?: return
        if (row.state == ReceiptState.Sending) setReceipt(row.id, progress, null, null)
    }

    /**
     * Null when the file behind a reference is gone. That is expected for the envelope of a
     * finished item; an unfinished one is then failed by the engine.
     */
    private fun resolve(value: ByteArray): ByteArray? = if (files == null) value else files.resolve(value)

    private fun entity(recipient: String, id: UUID): MessageEntity? =
        messages.message(recipient, localIdentity(), id.toString())

    private fun permanent(code: ErrorCode) = PathResult.Unavailable(code, true)

    private fun uuid(value: String): UUID? =
        try { UUID.fromString(value) } catch (_: IllegalArgumentException) { null }

    private fun times(value: String): List<Long> =
        if (value.isEmpty()) emptyList() else value.split(',').mapNotNull { it.toLongOrNull() }

    private fun OutboxItemEntity.toItem() = OutboundItem(
        id = id,
        kind = OutboundKind.valueOf(kind.name),
        conversationId = UUID.fromString(checkNotNull(conversationId)),
        recipient = checkNotNull(recipientIdentityId),
        routeId = checkNotNull(routeId),
        relationshipId = checkNotNull(relationshipId),
        generation = generation,
        key = dedupeKey,
        payload = payload?.let(::resolve),
        state = OutboundState.valueOf(state.name),
        submissions = attemptCount,
        nextAttemptAtMs = nextAttemptAtMs,
        lastError = lastError,
        terminalReason = terminalReason,
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
        postExpiryCount = postExpiryCount,
        lastPostExpiryAtMs = lastPostExpiryAtMs,
    )

    private fun OutboundItem.toEntity() = OutboxItemEntity(
        id = id,
        kind = OutboxKind.valueOf(kind.name),
        conversationId = conversationId.toString(),
        recipientIdentityId = recipient,
        routeId = routeId,
        relationshipId = relationshipId,
        generation = generation,
        dedupeKey = key,
        payload = payload,
        contentDigest = null,
        state = OutboxState.valueOf(state.name),
        attemptCount = submissions,
        nextAttemptAtMs = nextAttemptAtMs,
        lastError = lastError,
        terminalReason = terminalReason,
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
        postExpiryCount = postExpiryCount,
        lastPostExpiryAtMs = lastPostExpiryAtMs,
    )

    private fun OutboundPacket.toEntity() = OutboxAttemptEntity(
        outboxId = itemId,
        attemptNumber = number,
        packetId = packetId.toString(),
        envelope = envelope,
        serializedSubmission = request,
        submittedAtMs = createdAtMs,
        acceptanceEvidence = if (accepted) StoredEvidence.ServerAccepted else null,
        errorCode = errorCode,
        errorMessage = null,
        terminal = terminal,
        origin = origin.name,
        requestedTtlSeconds = requestedTtlSeconds,
        serverExpiresAtMs = serverExpiresAtMs,
        retryCount = retryCount,
        retryDeadlineMs = retryDeadlineMs,
        nextRetryAtMs = nextRetryAtMs,
        lastSubmittedAtMs = lastSubmittedAtMs,
        rateTimesMs = rateTimesMs.joinToString(","),
    )
}
