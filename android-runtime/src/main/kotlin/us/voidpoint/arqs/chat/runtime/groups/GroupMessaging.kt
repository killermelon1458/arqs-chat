package us.voidpoint.arqs.chat.runtime.groups

import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ChatError
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.MessageId
import us.voidpoint.arqs.chat.contract.NextAction
import us.voidpoint.arqs.chat.contract.OperationId
import us.voidpoint.arqs.chat.contract.SendText
import us.voidpoint.arqs.chat.core.outbound.FILE_CONTENT
import us.voidpoint.arqs.chat.core.outbound.OutboundEngine
import us.voidpoint.arqs.chat.core.outbound.TEXT_CONTENT
import us.voidpoint.arqs.chat.core.ports.ChatCodec
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.CodecError
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import us.voidpoint.arqs.chat.core.ports.GroupReply
import us.voidpoint.arqs.chat.files.FileNames
import us.voidpoint.arqs.chat.runtime.engine.acceptsGroupFiles
import us.voidpoint.arqs.chat.runtime.files.ChunkedTransfers
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.Direction
import us.voidpoint.arqs.chat.runtime.storage.Evidence
import us.voidpoint.arqs.chat.runtime.storage.FileTransferEntity
import us.voidpoint.arqs.chat.runtime.storage.GroupDeliveryEntity
import us.voidpoint.arqs.chat.runtime.storage.GroupEntity
import us.voidpoint.arqs.chat.runtime.storage.GroupEventEntity
import us.voidpoint.arqs.chat.runtime.storage.GroupMessageEntity
import us.voidpoint.arqs.chat.runtime.storage.GroupState
import us.voidpoint.arqs.chat.runtime.storage.IncomingMessage
import us.voidpoint.arqs.chat.runtime.storage.MessageEntity
import us.voidpoint.arqs.chat.runtime.storage.MessageInsertion
import us.voidpoint.arqs.chat.runtime.storage.MessageTombstoneEntity
import us.voidpoint.arqs.chat.runtime.storage.OutboxState
import us.voidpoint.arqs.chat.runtime.storage.ReceiptKind
import us.voidpoint.arqs.chat.runtime.storage.SendStatus
import us.voidpoint.arqs.chat.runtime.storage.armReply

/** The history line saying that a member left; its sender is that member. */
const val MEMBER_LEFT_CONTENT = "group.left"

/** Texts held until their group is active here. */
object HeldTextLimits {
    const val PER_SENDER_AND_GROUP = 32
    const val TOTAL = 128
    const val BYTES = 1024 * 1024
    const val RETENTION_MS = 7L * 24 * 3600 * 1000
}

private val OVER = setOf(GroupState.Left, GroupState.Declined, GroupState.Cancelled, GroupState.Expired)
private val TEXT_LIMITS = CodecLimits(maxBytes = 131_072, maxDepth = 4)
private val DECODE_LIMITS = CodecLimits(maxBytes = 262_144, maxDepth = 8)

/**
 * Messages of groups. The history row of a group message is keyed by this installation, its sender
 * and its ID, as a direct one is. Each recipient of an own message has a [GroupDeliveryEntity] and
 * an ordinary outbox item on the direct conversation with that member.
 */
class GroupMessaging internal constructor(
    private val chat: ChatStore,
    private val engine: OutboundEngine,
    private val nowMs: () -> Long,
    private val codec: ChatCodec,
    private val trust: GroupTrust,
    /** The transfers of files; null in a build without files in groups. */
    private val files: ChunkedTransfers? = null,
) {
    /** This build has files in groups. */
    val sendsFiles: Boolean get() = files != null

    private val dao get() = chat.groupDao()
    private val messages get() = chat.messageDao()

    // Sending

    /** Why nothing can be written to this group now, or null. A missing route does not count. */
    internal fun blocker(group: GroupEntity): ErrorCode? {
        if (group.state != GroupState.Active) return ErrorCode.Cancelled
        val others = recipients(group)
        if (others.isEmpty()) return ErrorCode.Cancelled
        val untrusted = others.firstOrNull { trust.trusted(it) == null } ?: return null
        return if (trust.blocked(untrusted)) ErrorCode.Blocked else ErrorCode.VerificationRequired
    }

    /** One history row and one delivery for each other member, committed together. */
    fun send(local: String, action: SendText): Admission<MessageId> = chat.inTransaction {
        val group = own(local, action.conversation.value.toString()) ?: return@inTransaction rejected(ErrorCode.Invalid)
        if (action.text.isBlank()) return@inTransaction rejected(ErrorCode.Invalid)
        val replyTo = action.replyTo?.value
        val reply = replyTo?.let {
            GroupReply(action.replySender ?: return@inTransaction rejected(ErrorCode.Invalid), it)
        }
        val id = action.requestId
        messages.message(local, local, id.toString())?.let {
            val same = it.conversationId == group.conversationId && it.content == action.text &&
                it.replyToId == reply?.messageId?.toString() &&
                dao.message(local, id.toString())?.replySender == reply?.sender
            return@inTransaction if (same) Admission.Accepted(MessageId(id)) else rejected(ErrorCode.Invalid)
        }
        if (messages.tombstone(local, local, id.toString()) != null) return@inTransaction rejected(ErrorCode.Invalid)
        blocker(group)?.let { return@inTransaction rejected(it) }
        val now = nowMs()
        val event = ChatEvent(id, Instant.ofEpochMilli(now), ChatContent.GroupText(group.groupId, action.text, reply))
        val bytes = when (val encoded = codec.encode(event, TEXT_LIMITS)) {
            is CodecResult.Value -> encoded.value
            is CodecResult.Rejected -> return@inTransaction rejected(
                if (encoded.error == CodecError.Oversize) ErrorCode.Oversize else ErrorCode.Invalid,
            )
        }
        val inserted = chat.insertMessageIfAbsent(
            local,
            IncomingMessage(
                messageId = id.toString(), conversationId = group.conversationId, senderIdentityId = local,
                direction = Direction.Outgoing, contentType = TEXT_CONTENT, content = action.text,
                contentDigest = hex(bytes), replyToId = reply?.messageId?.toString(), senderTimestampMs = now,
                evidence = Evidence.Queued, sendStatus = SendStatus.Queued, retryable = false, failureReason = null,
                acceptedAtMs = now, updatedAtMs = now,
            ),
        )
        check(inserted is MessageInsertion.Inserted)
        dao.save(GroupMessageEntity(local, id.toString(), local, group.groupId, reply?.sender, bytes))
        for (member in recipients(group)) {
            val delivery = GroupDeliveryEntity(
                member, id.toString(), local, group.groupId, Evidence.Queued, SendStatus.Queued, false, null, false, now,
            )
            dao.save(delivery)
            queue(delivery, bytes)
        }
        chat.summarize(local, id.toString())
        dropPayload(local, id.toString())
        dao.update(group.copy(lastMessageAtMs = now, updatedAtMs = now))
        Admission.Accepted(MessageId(id))
    }

    /**
     * The history row of a file and a delivery for each other member, or for those in [only], inside
     * the caller's transaction. The transfers themselves carry it.
     */
    internal fun openFile(
        local: String, conversationId: String, id: UUID, name: String, sha256: String, only: Set<String>?,
    ): Admission<MessageId> {
        val group = own(local, conversationId) ?: return rejected(ErrorCode.Invalid)
        blocker(group)?.let { return rejected(it) }
        if (messages.message(local, local, id.toString()) != null || messages.tombstone(local, local, id.toString()) != null) {
            return rejected(ErrorCode.Invalid)
        }
        val members = recipients(group).filter { only == null || it in only }
        if (members.none(::takesFiles)) return rejected(ErrorCode.Unsupported)
        val now = nowMs()
        val inserted = chat.insertMessageIfAbsent(
            local,
            IncomingMessage(
                messageId = id.toString(), conversationId = group.conversationId, senderIdentityId = local,
                direction = Direction.Outgoing, contentType = FILE_CONTENT, content = name, contentDigest = sha256,
                replyToId = null, senderTimestampMs = now, evidence = Evidence.Queued, sendStatus = SendStatus.Sending,
                retryable = false, failureReason = null, acceptedAtMs = now, updatedAtMs = now,
            ),
        )
        if (inserted !is MessageInsertion.Inserted) return rejected(ErrorCode.Invalid)
        dao.save(GroupMessageEntity(local, id.toString(), local, group.groupId, null, null))
        for (member in members) {
            val able = takesFiles(member)
            dao.save(
                GroupDeliveryEntity(
                    member, id.toString(), local, group.groupId, Evidence.Queued,
                    if (able) SendStatus.Sending else SendStatus.Failed, false,
                    ErrorCode.Unsupported.name.takeUnless { able }, false, now,
                    transferId = UUID.randomUUID().toString().takeIf { able },
                ),
            )
        }
        chat.summarize(local, id.toString())
        dao.update(checkNotNull(dao.group(group.groupId)).copy(lastMessageAtMs = now, updatedAtMs = now))
        return Admission.Accepted(MessageId(id))
    }

    private fun takesFiles(member: String) = trust.trusted(member)?.acceptsGroupFiles() == true

    /** True when a file could be sent to this group now. */
    internal fun canSendFiles(group: GroupEntity) =
        files != null && blocker(group) == null && recipients(group).any(::takesFiles)

    /** Gives one copy its outbox item, or records why it has none. True when it has one. */
    private fun queue(delivery: GroupDeliveryEntity, bytes: ByteArray): Boolean {
        val contact = trust.trusted(delivery.member)
        val result = contact?.let {
            engine.queueCopy(UUID.fromString(it.conversationId), UUID.fromString(delivery.messageId), bytes)
        }
        val now = nowMs()
        if (result is Admission.Accepted) {
            // The outbox keeps the status from here on; only an earlier reason for waiting goes.
            val current = dao.delivery(delivery.member, delivery.messageId) ?: return true
            chat.saveDelivery(
                current.copy(sendStatus = SendStatus.Queued, retryable = false, failureReason = null, updatedAtMs = now),
            )
            return true
        }
        val error = (result as? Admission.Rejected)?.error
        // Without a way to send, only the user sends it later. A passing condition is waited out.
        val failed = error?.nextAction == NextAction.RestoreRoute
        chat.saveDelivery(
            delivery.copy(
                sendStatus = if (failed) SendStatus.Failed else SendStatus.Waiting,
                retryable = failed,
                failureReason = (error?.code ?: ErrorCode.VerificationRequired).name,
                updatedAtMs = now,
            ),
        )
        return false
    }

    /**
     * Queues what waited for a passing condition, takes over failures the outbox recorded without
     * the history row, and drops stored bytes once every copy has its own.
     */
    internal fun pump(local: String) = chat.inTransaction {
        for (delivery in dao.openDeliveries(local)) {
            val item = item(delivery)
            if (item == null) {
                val bytes = dao.message(local, delivery.messageId)?.payload ?: continue
                val group = dao.group(delivery.groupId) ?: continue
                if (delivery.sendStatus == SendStatus.Waiting && group.state == GroupState.Active) queue(delivery, bytes)
            } else if (item.state == OutboxState.Failed && delivery.sendStatus != SendStatus.Failed) {
                chat.saveDelivery(
                    delivery.copy(
                        sendStatus = SendStatus.Failed, retryable = true, failureReason = item.lastError,
                        updatedAtMs = nowMs(),
                    ),
                )
            }
        }
        dao.unsentMessages(local).forEach { dropPayload(local, it.messageId) }
    }

    /** The user's retry: only copies that are not confirmed, and only those that stopped. */
    suspend fun retry(local: String, conversationId: String, messageId: UUID): Admission<OperationId> {
        var none: Admission.Rejected = rejected(ErrorCode.Invalid)
        val work = chat.inTransaction {
            val group = own(local, conversationId) ?: return@inTransaction emptyList()
            val message = dao.message(local, messageId.toString())
            if (message == null || message.groupId != group.groupId) return@inTransaction emptyList()
            blocker(group)?.let { none = rejected(it); return@inTransaction emptyList() }
            dao.deliveries(local, messageId.toString())
                .filter { !it.gone && it.evidence < Evidence.PeerAccepted }
                .map { it.member }
        }
        var sent = false
        for (member in work) {
            // Sending to the one before took time: the group, the member and the message are read again.
            var path: Pair<UUID, Boolean>? = null
            chat.inTransaction {
                val copy = stillOwed(local, conversationId, member, messageId) ?: return@inTransaction
                val contact = trust.trusted(member) ?: return@inTransaction
                val queued = item(copy.first) != null
                if (queued) {
                    path = UUID.fromString(contact.conversationId) to copy.first.retryable
                } else {
                    val payload = copy.second ?: return@inTransaction
                    if (queue(copy.first, payload)) sent = true else none = rejected(ErrorCode.RouteUnavailable)
                }
            }
            val (conversation, retryable) = path ?: continue
            if (!retryable && !engine.unconfirmed(conversation, messageId)) continue
            when (val result = engine.retry(conversation, messageId)) {
                is Admission.Accepted -> sent = true
                is Admission.Rejected -> none = result
            }
        }
        return if (sent) Admission.Accepted(OperationId(UUID.randomUUID())) else none
    }

    /** The copy of an own message for [member] if it may still be sent, with the stored bytes. */
    private fun stillOwed(
        local: String, conversationId: String, member: String, messageId: UUID,
    ): Pair<GroupDeliveryEntity, ByteArray?>? {
        val id = messageId.toString()
        val group = own(local, conversationId) ?: return null
        if (blocker(group) != null || member !in recipients(group)) return null
        if (messages.message(local, local, id) == null) return null
        val message = dao.message(local, id)?.takeIf { it.groupId == group.groupId } ?: return null
        val delivery = dao.delivery(member, id)
            ?.takeIf { it.localIdentity == local && !it.gone && it.evidence < Evidence.PeerAccepted } ?: return null
        return delivery to message.payload
    }

    /** True when a copy is with the server, was never confirmed and will not arrive by itself. */
    fun unconfirmed(local: String, messageId: UUID): Boolean =
        dao.deliveries(local, messageId.toString()).any { delivery ->
            !delivery.gone && delivery.evidence < Evidence.PeerAccepted &&
                trust.trusted(delivery.member)?.let {
                    engine.unconfirmed(UUID.fromString(it.conversationId), messageId)
                } == true
        }

    /**
     * Ends the copies of this group that are not confirmed: those to [member], who is gone, or with
     * null all of them, because this user leaves.
     */
    internal fun end(groupId: String, member: String?) {
        for (delivery in dao.deliveriesOfGroup(groupId)) {
            if (member != null && delivery.member != member || delivery.evidence >= Evidence.PeerAccepted) continue
            engine.endCopy(delivery.member, UUID.fromString(delivery.messageId))
            val unsent = member == null && delivery.evidence == Evidence.Queued
            chat.saveDelivery(
                delivery.copy(
                    sendStatus = if (unsent) SendStatus.Failed else SendStatus.Settled,
                    retryable = false,
                    failureReason = ErrorCode.Cancelled.name.takeIf { unsent },
                    gone = delivery.gone || member != null,
                    updatedAtMs = nowMs(),
                ),
            )
            dropPayload(delivery.localIdentity, delivery.messageId)
        }
    }

    /** The line "left the group" in the history. */
    internal fun addLeftLine(group: GroupEntity, member: String) {
        val now = nowMs()
        messages.insertMessage(
            MessageEntity(
                messageId = UUID.randomUUID().toString(), conversationId = group.conversationId,
                recipientIdentityId = group.localIdentity, senderIdentityId = member, direction = Direction.Incoming,
                contentType = MEMBER_LEFT_CONTENT, content = "", contentDigest = "", replyToId = null,
                senderTimestampMs = now, evidence = Evidence.Read, sendStatus = null, retryable = false,
                failureReason = null, acceptedAtMs = now, updatedAtMs = now,
            ),
        )
    }

    // Receiving

    /** A text of the paired, verified contact [sender], inside its acceptance transaction. */
    internal fun receive(
        local: String, sender: String, event: ChatEvent, text: ChatContent.GroupText, payload: ByteArray,
    ) = receive(local, sender, event, text.groupId, payload) { deliver(it, sender, event, text, hex(payload)) }

    /** As a text, but nothing is confirmed before all of the file has arrived. */
    internal fun receive(
        local: String, sender: String, event: ChatEvent, offer: ChatContent.FileOffer, payload: ByteArray,
    ) {
        if (files == null) return
        receive(local, sender, event, offer.group?.groupId ?: return, payload) { offered(it, sender, event, offer, hex(payload)) }
    }

    private fun receive(
        local: String, sender: String, event: ChatEvent, groupId: String, payload: ByteArray, show: (GroupEntity) -> Unit,
    ) {
        val group = dao.group(groupId) ?: return hold(local, sender, event, groupId, payload)
        if (group.localIdentity != local || sender !in group.members.split(',')) return
        when (group.state) {
            GroupState.Active -> show(group)
            GroupState.Invited, GroupState.Accepted -> hold(local, sender, event, groupId, payload)
            else -> Unit
        }
    }

    /**
     * The history row of a file that a member offers. It belongs to this group for good: an ID that
     * this chat, or the direct chat with that person, has used already is not taken again.
     */
    private fun offered(
        group: GroupEntity, sender: String, event: ChatEvent, offer: ChatContent.FileOffer, digest: String,
    ) {
        val local = group.localIdentity
        val id = (offer.group ?: return).messageId.toString()
        val relationship = trust.trusted(sender)?.relationshipId ?: return
        if (sender !in recipients(group)) return
        if (messages.tombstone(local, sender, id) != null || messages.dedup(local, sender, id) != null) return
        if (files!!.offerSettled(relationship, offer.transferId) || !files.roomForOffer(relationship)) return
        if (chat.fileDao().sharing(group.conversationId, id) > 0) return
        val name = FileNames.sanitize(offer.name)
        val now = nowMs()
        val inserted = chat.insertMessageIfAbsent(
            local,
            IncomingMessage(
                messageId = id, conversationId = group.conversationId, senderIdentityId = sender,
                direction = Direction.Incoming, contentType = FILE_CONTENT, content = name, contentDigest = digest,
                replyToId = null, senderTimestampMs = millis(event.createdAt), evidence = Evidence.PeerAccepted,
                sendStatus = null, retryable = false, failureReason = null, acceptedAtMs = now, updatedAtMs = now,
            ),
        )
        if (inserted !is MessageInsertion.Inserted) return
        dao.save(GroupMessageEntity(sender, id, local, group.groupId, null, null))
        val current = checkNotNull(dao.group(group.groupId))
        dao.update(current.copy(unreadCount = current.unreadCount + 1, lastMessageAtMs = now, updatedAtMs = now))
        chat.fileDao().save(
            FileTransferEntity(
                local, sender, id, group.conversationId, relationship, name, FileNames.mediaType(offer.mediaType),
                offer.size, "", null, null, now, offer.transferId.toString(),
            ),
        )
    }

    private fun deliver(
        group: GroupEntity, sender: String, event: ChatEvent, text: ChatContent.GroupText, digest: String,
    ) {
        val local = group.localIdentity
        val id = event.id.toString()
        val now = nowMs()
        val time = event.createdAt
        val insertion = chat.insertMessageIfAbsent(
            local,
            IncomingMessage(
                messageId = id, conversationId = group.conversationId, senderIdentityId = sender,
                direction = Direction.Incoming, contentType = TEXT_CONTENT, content = text.text,
                contentDigest = digest, replyToId = text.replyTo?.messageId?.toString(),
                senderTimestampMs = millis(time), evidence = Evidence.PeerAccepted, sendStatus = null,
                retryable = false, failureReason = null, acceptedAtMs = now, updatedAtMs = now,
            ),
        )
        when (insertion) {
            is MessageInsertion.Inserted -> {
                dao.save(GroupMessageEntity(sender, id, local, group.groupId, text.replyTo?.sender, null))
                val current = checkNotNull(dao.group(group.groupId))
                dao.update(current.copy(unreadCount = current.unreadCount + 1, lastMessageAtMs = now, updatedAtMs = now))
            }
            MessageInsertion.Duplicate -> Unit
            is MessageInsertion.Tombstoned, is MessageInsertion.Conflict, MessageInsertion.Reserved -> return
        }
        armReceipt(group, sender, id)
    }

    /** A delivery receipt, unless its reader has left. */
    private fun armReceipt(group: GroupEntity, sender: String, messageId: String) {
        if (sender !in recipients(group)) return
        val contact = trust.trusted(sender) ?: return
        chat.armReply(ReceiptKind.Delivered, sender, messageId, contact.conversationId, nowMs())
    }

    /** Keeps a text that may not be shown yet: nothing is visible and no receipt is sent. */
    private fun hold(local: String, sender: String, event: ChatEvent, groupId: String, payload: ByteArray) {
        val eventId = event.id.toString()
        if (dao.event(sender, eventId) != null) return
        val held = dao.heldTexts(local)
        if (held.size >= HeldTextLimits.TOTAL ||
            held.count { it.senderIdentityId == sender && it.groupId == groupId } >= HeldTextLimits.PER_SENDER_AND_GROUP ||
            held.sumOf { it.payload!!.size } + payload.size > HeldTextLimits.BYTES
        ) return trust.refuse()
        val now = nowMs()
        dao.save(
            GroupEventEntity(
                sender, eventId, local, groupId, hex(payload), payload, now, now + HeldTextLimits.RETENTION_MS,
                isText = true,
            ),
        )
    }

    /** Shows what was held, once the group is active here. */
    internal fun release(groupId: String) {
        for (held in dao.heldTexts(dao.group(groupId)?.localIdentity ?: return)) {
            val group = dao.group(groupId) ?: return
            if (held.groupId != groupId || group.state != GroupState.Active) continue
            val sender = held.senderIdentityId
            if (nowMs() >= held.expiresAtMs) {
                // Too old to show, whether or not upkeep has run. Kept until the clock can be trusted.
                if (trust.steady()) {
                    dao.save(held.copy(payload = null))
                    trust.refuse()
                }
                continue
            }
            val member = sender in group.members.split(',')
            // Trust in question is waited out, until the text expires.
            if (member && trust.trusted(sender) == null) continue
            val event = decode(held.payload!!)
            val offer = event?.content as? ChatContent.FileOffer
            // A file that finds no room now is shown once there is some.
            if (member && offer != null && files != null &&
                trust.trusted(sender)?.relationshipId?.let(files::roomForOffer) == false
            ) continue
            dao.save(held.copy(payload = null))
            if (!member) continue
            if (offer != null && files != null) {
                offered(group, sender, event, offer, held.digest)
                trust.trusted(sender)?.relationshipId?.let { files.refuseLater(it, offer.transferId, offer.group ?: return@let) }
            }
            val text = event?.content as? ChatContent.GroupText ?: continue
            deliver(group, sender, event, text, held.digest)
        }
    }

    /** Gives up held texts of a group that will not show them. [counted] as a loss to report. */
    internal fun drop(local: String, groupId: String, counted: Boolean) {
        for (held in dao.heldTexts(local)) {
            if (held.groupId != groupId) continue
            dao.save(held.copy(payload = null))
            if (counted) trust.refuse()
        }
    }

    internal fun expire(local: String) {
        val now = nowMs()
        for (held in dao.heldTexts(local)) {
            if (now < held.expiresAtMs) continue
            dao.save(held.copy(payload = null))
            trust.refuse()
        }
    }

    internal fun nextDeadlineMs(local: String): Long? = dao.heldTexts(local).minOfOrNull { it.expiresAtMs }

    /** A receipt counts only for an own message of that group that [sender] was to get. */
    internal fun receipt(local: String, sender: String, receipt: ChatContent.GroupReceipt) {
        val id = receipt.forMessageId.toString()
        val message = dao.message(local, id) ?: return
        if (message.groupId != receipt.groupId) return
        val delivery = dao.delivery(sender, id) ?: return
        if (delivery.localIdentity != local) return
        val read = receipt.kind == ChatContent.Receipt.Kind.Read
        // A file is neither delivered nor read before all of it has arrived there.
        val relationship = trust.trusted(sender)?.relationshipId
        val transfer = delivery.transferId?.let(UUID::fromString)
        if (relationship != null && transfer != null && files?.holdReceipt(relationship, transfer, read) == true) return
        if (engine.onDeliveryReceipt(sender, receipt.forMessageId, read) && delivery.gone) {
            // It had arrived after all.
            dao.delivery(sender, id)?.let { chat.saveDelivery(it.copy(gone = false)) }
        }
    }

    /** The same envelope again: its delivery receipt may have been lost. */
    internal fun duplicate(local: String, sender: String, event: ChatEvent, text: ChatContent.GroupText, digest: String) {
        val group = dao.group(text.groupId) ?: return
        if (group.localIdentity != local || group.state != GroupState.Active) return
        val id = event.id.toString()
        if (messages.tombstone(local, sender, id) != null || messages.dedup(local, sender, id)?.contentDigest != digest) {
            return
        }
        armReceipt(group, sender, id)
    }

    // Reading and local changes

    /**
     * [orders] names the rows that were on screen: two members can use the same ID. Without it an
     * ID that more than one unread row has marks none of them.
     */
    fun markShown(
        local: String, conversationId: String, shown: Set<UUID>, orders: Set<Long> = emptySet(),
    ): Boolean = chat.inTransaction {
        val group = own(local, conversationId) ?: return@inTransaction false
        val send = chat.installation()?.sendReadReceipts == true
        val ids = shown.mapTo(HashSet()) { it.toString() }
        val unread = messages.unreadIncoming(conversationId)
        val shared = unread.groupBy { it.messageId }.filterValues { it.size > 1 }.keys
        var read = 0
        var armed = false
        for (row in unread) {
            if (row.messageId !in ids) continue
            if (if (orders.isEmpty()) row.messageId in shared else row.localOrder !in orders) continue
            val now = maxOf(nowMs(), row.updatedAtMs)
            chat.recordEvidence(row.localOrder, Evidence.Read, now)
            read++
            // Nothing is told to a member who left, nor by someone who did.
            if (!send || group.state != GroupState.Active || row.senderIdentityId !in recipients(group)) continue
            val contact = trust.trusted(row.senderIdentityId) ?: continue
            val file = chat.fileDao().file(local, row.senderIdentityId, row.messageId)
            if (file != null && file.localName == null) {
                file.transferId?.let { files?.shownEarly(file.relationshipId, UUID.fromString(it)) }
                continue
            }
            chat.recordReceiptIntentIfAbsent(
                chat.newId(), row.senderIdentityId, ReceiptKind.Read, row.messageId, contact.conversationId, now,
            )
            armed = true
        }
        // A file seen while it was arriving is receipted when it is seen complete.
        if (send && files != null && group.state == GroupState.Active) for (id in ids) {
            val file = chat.fileDao().inConversation(conversationId, id, Direction.Incoming) ?: continue
            if (file.localName == null || file.senderIdentityId !in recipients(group)) continue
            val contact = trust.trusted(file.senderIdentityId) ?: continue
            if (!files.takeShownEarly(file.relationshipId, UUID.fromString(file.transferId ?: continue))) continue
            chat.recordReceiptIntentIfAbsent(
                chat.newId(), file.senderIdentityId, ReceiptKind.Read, id, contact.conversationId, nowMs(),
            )
            armed = true
        }
        if (read > 0) dao.update(group.copy(unreadCount = unread.size - read, updatedAtMs = nowMs()))
        armed
    }

    /**
     * Local deletion of one message, named by its ID and history row, or with a null [messageId] of
     * the whole history and draft. The group and the record of who is in it stay.
     */
    fun delete(local: String, conversationId: String, messageId: UUID?, order: Long?): Admission<Unit> =
        chat.inTransaction {
            val group = own(local, conversationId) ?: return@inTransaction rejected(ErrorCode.Invalid)
            if (messageId != null && order == null) return@inTransaction rejected(ErrorCode.Invalid)
            val now = nowMs()
            for (row in messages.history(conversationId)) {
                if (messageId != null && (row.messageId != messageId.toString() || row.localOrder != order)) continue
                val recipient = row.recipientIdentityId
                val sender = row.senderIdentityId
                if (messages.tombstone(recipient, sender, row.messageId) == null) {
                    messages.insertTombstone(
                        MessageTombstoneEntity(recipient, sender, row.messageId, conversationId, now, "local", null),
                    )
                }
                if (row.direction == Direction.Outgoing) {
                    for (delivery in dao.deliveries(local, row.messageId)) {
                        engine.endCopy(delivery.member, UUID.fromString(row.messageId))
                    }
                    dao.deleteDeliveries(local, row.messageId)
                }
                dao.deleteMessage(sender, row.messageId)
                // Its transfers end with it, and the sweep removes the file itself.
                chat.fileDao().delete(recipient, sender, row.messageId)
                chat.reactionDao().delete(conversationId, sender, row.messageId)
                messages.deleteMessage(recipient, sender, row.messageId)
            }
            val left = messages.history(conversationId)
            dao.update(
                group.copy(
                    draft = group.draft.takeIf { messageId != null },
                    draftReplyTo = group.draftReplyTo.takeIf { messageId != null },
                    unreadCount = messages.unreadIncoming(conversationId).size,
                    lastMessageAtMs = left.lastOrNull()?.acceptedAtMs,
                    updatedAtMs = now,
                ),
            )
            Admission.Accepted(Unit)
        }

    /** Only a group that is over. Its history goes; what keeps it from returning stays. */
    fun deleteGroup(local: String, conversationId: String): Admission<Unit> = chat.inTransaction {
        val group = own(local, conversationId) ?: return@inTransaction rejected(ErrorCode.Invalid)
        if (group.state !in OVER) return@inTransaction rejected(ErrorCode.Invalid)
        delete(local, conversationId, null, null)
        dao.update(checkNotNull(dao.group(group.groupId)).copy(hidden = true, unreadCount = 0))
        Admission.Accepted(Unit)
    }

    /** [reply] is the quoted sender and message. */
    fun saveDraft(local: String, conversationId: String, text: String?, reply: Pair<String, UUID>?): Admission<Unit> =
        chat.inTransaction {
            val group = own(local, conversationId) ?: return@inTransaction rejected(ErrorCode.Invalid)
            dao.update(
                group.copy(
                    draft = text?.ifEmpty { null },
                    draftReplyTo = reply?.let { "${it.first}:${it.second}" },
                    updatedAtMs = nowMs(),
                ),
            )
            Admission.Accepted(Unit)
        }

    fun setMuted(local: String, conversationId: String, muted: Boolean): Admission<Unit> = chat.inTransaction {
        val group = own(local, conversationId) ?: return@inTransaction rejected(ErrorCode.Invalid)
        dao.update(group.copy(muted = muted, updatedAtMs = nowMs()))
        Admission.Accepted(Unit)
    }

    // Shared

    private fun own(local: String, conversationId: String): GroupEntity? =
        dao.byConversation(conversationId)?.takeIf { it.localIdentity == local }

    /** The members other than this user who have not left. */
    internal fun recipients(group: GroupEntity): List<String> = dao.members(group.groupId)
        .filter { it.exit == null && it.fingerprint != group.localIdentity }
        .map { it.fingerprint }

    private fun item(delivery: GroupDeliveryEntity) =
        chat.outboxDao().outboxDedupe(delivery.member, "Message", delivery.messageId)

    private fun dropPayload(local: String, messageId: String) {
        val message = dao.message(local, messageId) ?: return
        if (message.payload == null) return
        val needed = dao.deliveries(local, messageId).any {
            !it.gone && it.evidence < Evidence.PeerAccepted && item(it) == null &&
                (it.sendStatus == SendStatus.Waiting || it.retryable)
        }
        if (!needed) dao.save(message.copy(payload = null))
    }

    private fun decode(payload: ByteArray): ChatEvent? =
        (codec.decode(payload, DECODE_LIMITS) as? CodecResult.Value)?.value

    private fun hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Remote time is advisory and may be far outside the millisecond range. */
    private fun millis(time: Instant): Long {
        val limit = Long.MAX_VALUE / 1000 - 1
        return time.epochSecond.coerceIn(-limit, limit) * 1000 + time.nano / 1_000_000
    }

    private fun rejected(code: ErrorCode) = Admission.Rejected(ChatError(code, false, NextAction.None))
}
