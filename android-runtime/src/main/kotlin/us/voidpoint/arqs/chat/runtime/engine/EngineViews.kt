package us.voidpoint.arqs.chat.runtime.engine

import java.time.Instant
import java.util.UUID
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.contract.Cancelled
import us.voidpoint.arqs.chat.contract.GroupSupport
import us.voidpoint.arqs.chat.core.lifecycle.NamedContact
import us.voidpoint.arqs.chat.core.lifecycle.effectiveLabels
import us.voidpoint.arqs.chat.core.outbound.FILE_CONTENT
import us.voidpoint.arqs.chat.core.ports.GROUP_FEATURE
import us.voidpoint.arqs.chat.core.ports.GROUP_FILE_FEATURE
import us.voidpoint.arqs.chat.files.transfer.FlowState
import us.voidpoint.arqs.chat.files.transfer.TransferReason
import us.voidpoint.arqs.chat.files.transfer.TransferState as FileState
import us.voidpoint.arqs.chat.runtime.contacts.isRouteDisabled
import us.voidpoint.arqs.chat.runtime.groups.MEMBER_LEFT_CONTENT
import us.voidpoint.arqs.chat.runtime.lifecycle.RoomLifecycleStore
import us.voidpoint.arqs.chat.runtime.reactions.acceptsReactions
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.Direction as StoredDirection
import us.voidpoint.arqs.chat.runtime.storage.GroupDeliveryEntity
import us.voidpoint.arqs.chat.runtime.storage.MessageEntity
import us.voidpoint.arqs.chat.runtime.storage.ReceiptKind
import us.voidpoint.arqs.chat.runtime.storage.RouteState

private const val PREVIEW_CHARS = 200
private const val MAX_PAGE = 100

internal fun uuidOrNull(value: String?): UUID? =
    try { value?.let(UUID::fromString) } catch (_: IllegalArgumentException) { null }

/** Read models over the shared database. All calls block. */
internal class EngineViews(
    private val chat: ChatStore,
    private val unconfirmed: (conversation: UUID, message: UUID) -> Boolean,
    private val waitsForWifi: (relationship: String, message: String, size: Long) -> Boolean = { _, _, _ -> false },
    /** The identity whose groups are shown; null in a build without them. */
    private val groupIdentity: () -> String? = { null },
    private val groupUnconfirmed: (local: String, message: UUID) -> Boolean = { _, _ -> false },
    /** This user's identity in a build that offers reactions; null hides them. */
    private val reactions: () -> String? = { null },
) {
    private val lifecycle = RoomLifecycleStore(chat)

    /** [awaitingRoute] are peer identities with a paired session that still needs its link. */
    fun conversations(awaitingRoute: Set<String>): List<ConversationSummary> {
        val contacts = chat.installationDao().activeContacts()
        val labels = labels(contacts)
        val cleanup = cleanupContacts()
        val local = reactions()
        return contacts.mapNotNull { contact ->
            val conversation = chat.installationDao().conversation(contact.conversationId) ?: return@mapNotNull null
            val contactId = uuidOrNull(contact.id) ?: return@mapNotNull null
            val conversationId = uuidOrNull(conversation.id) ?: return@mapNotNull null
            val last = chat.messageDao().pageBefore(conversation.id, Long.MAX_VALUE, 1).firstOrNull()
            ConversationSummary(
                id = ConversationId(conversationId),
                contact = ContactId(contactId),
                title = labels.getValue(contact.id),
                avatar = (contact.avatarRef ?: contact.receivedAvatarRef)?.let(::AvatarRef),
                preview = last?.content?.take(PREVIEW_CHARS),
                updatedAt = Instant.ofEpochMilli(conversation.lastMessageAtMs ?: contact.createdAtMs),
                unread = conversation.unreadCount,
                muted = contact.muted,
                trust = Trust.valueOf(contact.trust.name),
                route = route(contact, contact.id in cleanup, awaitingRoute),
                draft = draft(conversation.draft, conversation.draftReplyToId),
                outgoingEvidence = last?.takeIf { it.direction == StoredDirection.Outgoing }
                    ?.let { Evidence.valueOf(it.evidence.name) },
                acceptsFiles = contact.acceptsFiles(),
                groupSupport = contact.groupSupport(),
                canReact = local != null && contact.acceptsReactions(),
            )
        }
    }

    fun contact(id: ContactId, awaitingRoute: Set<String>): Load<ContactView> {
        val contact = chat.installationDao().contact(id.value.toString())
        val conversation = contact?.let { uuidOrNull(it.conversationId) }
        if (contact == null || contact.retiredAtMs != null || conversation == null) {
            return Load.Failed(ChatError(ErrorCode.Invalid, false, NextAction.None))
        }
        val serverId = chat.transportDao().activeRoute(contact.id)?.serverId
        val server = serverId?.let { chat.transportDao().server(it) } ?: chat.transportDao().activeServer()
        return Load.Data(
            ContactView(
                id = id,
                conversation = ConversationId(conversation),
                peerName = contact.peerName,
                nickname = contact.nickname,
                label = labels(chat.installationDao().activeContacts()).getValue(contact.id),
                avatar = (contact.avatarRef ?: contact.receivedAvatarRef)?.let(::AvatarRef),
                fingerprint = contact.identityId,
                trust = Trust.valueOf(contact.trust.name),
                route = route(contact, contact.id in cleanupContacts(), awaitingRoute),
                routeOrigin = server?.origin,
                blocked = contact.blocked,
                muted = contact.muted,
                ownChoice = contact.avatarRef != null,
            ),
        )
    }

    fun history(id: ConversationId, window: HistoryWindow): MessagePage {
        val conversation = id.value.toString()
        val limit = window.limit.coerceIn(1, MAX_PAGE)
        val rows = chat.messageDao().pageBefore(conversation, window.beforeOrder ?: Long.MAX_VALUE, limit + 1)
        val page = rows.take(limit)
        val group = chat.groupDao().byConversation(conversation)
        val names = group?.let { memberNames() }
        val reacted = reactions(conversation, page)
        return MessagePage(
            page.mapNotNull { row ->
                (if (group == null) message(row) else groupMessage(row, checkNotNull(names)))
                    ?.copy(reactions = reacted[row.senderIdentityId to row.messageId].orEmpty())
            },
            page.lastOrNull()?.localOrder?.takeIf { rows.size > limit },
        )
    }

    /** The reactions to the messages of [page], by author and ID. */
    private fun reactions(conversation: String, page: List<MessageEntity>): Map<Pair<String, String>, List<Reaction>> {
        val local = reactions() ?: return emptyMap()
        if (page.isEmpty()) return emptyMap()
        val rows = chat.reactionDao().shown(conversation, page.map { it.messageId }.distinct()).ifEmpty { return emptyMap() }
        val names = memberNames()
        return rows.groupBy({ it.author to it.messageId }) {
            val own = it.reactor == local
            Reaction(checkNotNull(it.emoji), if (own) "You" else names[it.reactor] ?: it.reactor.take(8), own)
        }
    }

    fun search(query: SearchQuery): SearchPage {
        val text = query.text.trim()
        if (text.isEmpty()) return SearchPage(emptyList(), null)
        val limit = query.limit.coerceIn(1, MAX_PAGE)
        val offset = query.after?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val pattern = "%" + text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        val hits = mutableListOf<SearchHit>()
        var rows = 0
        val groups = groupIdentity()
        chat.supportDatabase().query(
            "SELECT id, conversationId, content, localOrder FROM message WHERE content LIKE ? ESCAPE '\\' " +
                "AND (conversationId IN (SELECT conversationId FROM contact WHERE retiredAtMs IS NULL) " +
                "OR conversationId IN (SELECT conversationId FROM group_chat WHERE localIdentity = ?)) " +
                "ORDER BY localOrder DESC LIMIT ? OFFSET ?",
            arrayOf<Any>(pattern, groups ?: "", limit + 1, offset),
        ).use {
            while (it.moveToNext()) {
                if (++rows > limit) break
                val message = uuidOrNull(it.getString(0)) ?: continue
                val conversation = uuidOrNull(it.getString(1)) ?: continue
                hits += SearchHit(ConversationId(conversation), MessageId(message), it.getString(2).take(PREVIEW_CHARS), it.getLong(3))
            }
        }
        return SearchPage(hits, (offset + limit).toString().takeIf { rows > limit })
    }

    private fun message(row: MessageEntity): Message? {
        val id = uuidOrNull(row.messageId) ?: return null
        val outgoing = row.direction == StoredDirection.Outgoing
        val status = row.sendStatus?.takeIf { outgoing }?.let { SendStatus.valueOf(it.name) }
        return Message(
            id = MessageId(id),
            direction = if (outgoing) Direction.Outgoing else Direction.Incoming,
            text = row.content,
            order = row.localOrder,
            timestamp = Instant.ofEpochMilli(row.acceptedAtMs),
            reply = row.replyToId?.let { reply(row.conversationId, it) },
            evidence = if (outgoing) Evidence.valueOf(row.evidence.name) else null,
            sendStatus = status,
            retryable = row.retryable && (status == SendStatus.Failed || status == SendStatus.ConfirmationUnknown),
            unconfirmed = outgoing && row.contentType != FILE_CONTENT && status == SendStatus.Settled &&
                row.evidence.name == Evidence.ServerAccepted.name && unconfirmed(UUID.fromString(row.conversationId), id),
            error = if (status == SendStatus.Failed) failure(row.failureReason) else null,
            attachment = if (row.contentType == FILE_CONTENT) attachment(row) else null,
            writtenAt = if (outgoing) null else Instant.ofEpochMilli(row.senderTimestampMs),
        )
    }

    /** Full fingerprint to local label; the rest are shown by a fingerprint prefix. */
    private fun memberNames(): Map<String, String> {
        val contacts = chat.installationDao().activeContacts()
        val labels = labels(contacts)
        return contacts.mapNotNull { c -> c.activeIdentityId?.let { it to labels.getValue(c.id) } }.toMap()
    }

    /** A line of a group: its author by fingerprint, and each recipient of an own message. */
    private fun groupMessage(row: MessageEntity, names: Map<String, String>): Message? {
        val outgoing = row.direction == StoredDirection.Outgoing
        val dao = chat.groupDao()
        if (row.contentType == MEMBER_LEFT_CONTENT) {
            val id = uuidOrNull(row.messageId) ?: return null
            return Message(
                id = MessageId(id), direction = Direction.Incoming, text = "", order = row.localOrder,
                timestamp = Instant.ofEpochMilli(row.acceptedAtMs), reply = null, evidence = null, sendStatus = null,
                sender = row.senderIdentityId, notice = MessageNotice.MemberLeft,
            )
        }
        val quotedSender = dao.message(row.senderIdentityId, row.messageId)?.replySender
        val base = message(row.copy(replyToId = null)) ?: return null
        val isFile = outgoing && row.contentType == FILE_CONTENT
        val relationships = if (!isFile) emptyMap() else
            chat.installationDao().activeContacts().associate { it.activeIdentityId to it.relationshipId }
        val deliveries = if (!outgoing) emptyList() else {
            dao.deliveries(row.senderIdentityId, row.messageId).map {
                RecipientDelivery(
                    member = it.member,
                    label = names[it.member] ?: it.member.take(8),
                    evidence = Evidence.valueOf(it.evidence.name),
                    sendStatus = it.sendStatus?.let { s -> SendStatus.valueOf(s.name) },
                    leftBeforeArrival = it.gone && it.evidence.name != Evidence.PeerAccepted.name &&
                        it.evidence.name != Evidence.Read.name,
                    transfer = if (isFile) copy(it, relationships[it.member]) else null,
                    readAt = it.readAtMs?.let(Instant::ofEpochMilli),
                )
            }
        }
        return base.copy(
            reply = row.replyToId?.let { groupReply(row, quotedSender, it) },
            sender = row.senderIdentityId,
            deliveries = deliveries,
            attachment = if (!isFile) base.attachment else base.attachment?.copy(
                transfer = together(deliveries.filter { !it.leftBeforeArrival }.mapNotNull { it.transfer }),
            ),
            unconfirmed = outgoing && groupUnconfirmed(row.senderIdentityId, base.id.value),
        )
    }

    /** The quoted message of this group by exactly that author. */
    private fun groupReply(row: MessageEntity, sender: String?, target: String): Reply? {
        val id = uuidOrNull(target) ?: return null
        if (sender == null) return Reply(MessageId(id), null, ReplyAvailability.Missing)
        // Every row of a group is stored under this installation.
        val local = row.recipientIdentityId
        val quoted = chat.messageDao().message(local, sender, target)?.takeIf { it.conversationId == row.conversationId }
        val deleted = chat.messageDao().tombstone(local, sender, target)?.conversationId == row.conversationId
        val availability = when {
            quoted != null -> ReplyAvailability.Available
            deleted -> ReplyAvailability.Deleted
            else -> ReplyAvailability.Missing
        }
        return Reply(MessageId(id), quoted?.content?.take(PREVIEW_CHARS), availability, sender)
    }

    private fun attachment(row: MessageEntity): Attachment? {
        val file = chat.fileDao().file(row.recipientIdentityId, row.senderIdentityId, row.messageId) ?: return null
        // Outgoing rows carry the peer's refusal as their failure; incoming ones our own.
        val refusal = when {
            file.refusal == ReceiptKind.RefusedNoSpace.name || row.failureReason == "refused:no_space" ->
                FileRefusal.NoSpace
            file.refusal == ReceiptKind.RefusedQuota.name || row.failureReason == "refused:quota" ->
                FileRefusal.Quota
            else -> null
        }
        val transfer = transfer(file.relationshipId, file.transferId ?: file.messageId, row.direction == StoredDirection.Outgoing)
        return Attachment(file.name, file.mediaType, file.size, file.localName != null, refusal, transfer)
    }

    private fun transfer(relationship: String, message: String, sending: Boolean): TransferState? {
        val record = chat.transferDao().transfer(relationship, message)?.takeIf { it.sending == sending }
        return record?.let {
            val phase = when (FileState.valueOf(it.state)) {
                FileState.Offered -> TransferPhase.Offered
                FileState.Accepted, FileState.Active -> TransferPhase.Active
                FileState.Done -> TransferPhase.Done
                FileState.Failed -> TransferPhase.Failed
                FileState.Cancelled, FileState.Tombstone -> TransferPhase.Cancelled
            }
            val moved = if (it.sending) it.chunkSends else it.validatedCount.toLong()
            val fraction = if (phase == TransferPhase.Done) 1f else
                if (it.chunkCount > 0) (moved.toFloat() / it.chunkCount).coerceIn(0f, 1f) else 0f
            val hold = when {
                phase == TransferPhase.Offered && waitsForWifi(relationship, message, it.size) ->
                    TransferHold.WaitingForWifi
                phase == TransferPhase.Offered && !it.sending && it.ref != null -> TransferHold.Queued
                phase == TransferPhase.Offered && it.peerHold == FlowState.WaitingForWifi.name ->
                    TransferHold.TheyWaitForWifi
                phase != TransferPhase.Active -> null
                it.pausedByUser && it.peerHold == FlowState.Paused.name -> TransferHold.ByBoth
                it.pausedByUser -> TransferHold.ByYou
                waitsForWifi(relationship, message, it.size) -> TransferHold.WaitingForWifi
                it.stalledUntil != 0L -> TransferHold.Stalled
                it.peerHold == FlowState.Paused.name -> TransferHold.ByThem
                it.peerHold == FlowState.Stalled.name -> TransferHold.TheyStalled
                it.peerHold == FlowState.WaitingForWifi.name -> TransferHold.TheyWaitForWifi
                else -> null
            }
            val retryAt = it.stalledUntil.takeIf { _ -> hold == TransferHold.Stalled }?.let(Instant::ofEpochMilli)
            val cancelled = when (it.reason.takeIf { _ -> phase == TransferPhase.Cancelled }) {
                TransferReason.ByUser.name, TransferReason.Declined.name -> Cancelled.ByYou
                TransferReason.ByPeer.name -> Cancelled.ByThem
                TransferReason.ArrivedFirst.name -> Cancelled.ByYouTooLate
                else -> null
            }
            TransferState(phase, fraction, hold, retryAt, cancelled)
        }
    }

    /** One member's copy of an own file, with what only this side knows: its turn and an early pause. */
    private fun copy(delivery: GroupDeliveryEntity, relationship: String?): TransferState? {
        val state = relationship?.let { transfer(it, delivery.transferId ?: return null, sending = true) }
        return when {
            state == null -> if (delivery.failureReason == "TRANSFER_" + TransferReason.ByUser.name) {
                TransferState(TransferPhase.Cancelled, 0f, cancelled = Cancelled.ByYou)
            } else null
            state.phase != TransferPhase.Offered -> state
            delivery.paused -> state.copy(hold = TransferHold.ByYou)
            delivery.acceptedFrame != null -> state.copy(hold = TransferHold.Queued)
            else -> state
        }
    }

    /** What the bubble of an own group file says about all its copies together. */
    private fun together(copies: List<TransferState>): TransferState? {
        if (copies.isEmpty()) return null
        fun of(phase: TransferPhase) = copies.filter { it.phase == phase }
        val active = of(TransferPhase.Active)
        val offered = of(TransferPhase.Offered)
        val done = of(TransferPhase.Done)
        val phase = when {
            active.isNotEmpty() -> TransferPhase.Active
            offered.isNotEmpty() -> TransferPhase.Offered
            done.isNotEmpty() -> TransferPhase.Done
            of(TransferPhase.Failed).isNotEmpty() -> TransferPhase.Failed
            else -> TransferPhase.Cancelled
        }
        val open = active + offered
        return TransferState(
            phase,
            fraction = if (phase == TransferPhase.Done) 1f else (active + done).map { it.fraction }.ifEmpty { listOf(0f) }.average().toFloat(),
            hold = when {
                open.isNotEmpty() && open.all { it.hold == TransferHold.ByYou } -> TransferHold.ByYou
                active.isNotEmpty() && active.all { it.hold != null } -> active.first().hold
                else -> null
            },
            retryAt = active.firstNotNullOfOrNull { it.retryAt },
            cancelled = if (phase != TransferPhase.Cancelled) null else
                copies.firstOrNull { it.cancelled == Cancelled.ByThem }?.cancelled ?: copies.first().cancelled,
        )
    }

    private fun failure(reason: String?): ChatError {
        val code = ErrorCode.entries.firstOrNull { it.name == reason } ?: ErrorCode.TerminalSend
        return ChatError(code, true, NextAction.Retry)
    }

    /** The quoted message, unless the ID names none or more than one (the peer chooses its own IDs). */
    private fun reply(conversation: String, target: String): Reply? {
        val id = uuidOrNull(target) ?: return null
        val database = chat.supportDatabase()
        val texts = database.query(
            "SELECT content FROM message WHERE conversationId = ? AND id = ? LIMIT 2",
            arrayOf<Any>(conversation, target),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        val deleted = database.query(
            "SELECT 1 FROM message_tombstone WHERE conversationId = ? AND messageId = ? LIMIT 2",
            arrayOf<Any>(conversation, target),
        ).use { it.count }
        val text = texts.singleOrNull().takeIf { deleted == 0 }
        val availability = when {
            text != null -> ReplyAvailability.Available
            texts.isEmpty() && deleted == 1 -> ReplyAvailability.Deleted
            else -> ReplyAvailability.Missing
        }
        return Reply(MessageId(id), text?.take(PREVIEW_CHARS), availability)
    }

    private fun draft(text: String?, replyTo: String?): Draft? {
        val reply = uuidOrNull(replyTo)?.let(::MessageId)
        return if (text == null && reply == null) null else Draft(text.orEmpty(), reply)
    }

    /** One entry per identity: blocked, or removed and not yet cleaned up. */
    fun held(): List<HeldContact> {
        val cleanup = cleanupContacts()
        val dao = chat.installationDao()
        val listed = dao.blockedOrRemoved().filter { it.blocked || it.id in cleanup }
        val labels = labels((dao.activeContacts() + listed).distinctBy { it.id })
        return listed.groupBy { it.identityId }.values.mapNotNull { rows ->
            val pending = rows.firstOrNull { it.id in cleanup }
            val shown = pending ?: rows.first()
            val id = uuidOrNull(shown.id) ?: return@mapNotNull null
            HeldContact(
                ContactId(id), labels.getValue(shown.id), shown.identityId, rows.any { it.blocked }, pending != null,
            )
        }
    }

    private fun labels(contacts: List<ContactEntity>) =
        effectiveLabels(contacts.map { NamedContact(it.id, it.identityId, it.peerName, it.nickname) })

    private fun cleanupContacts(): Set<String> = lifecycle.transaction { lifecycle.jobs() }
        .mapTo(HashSet()) { it.contactId }

    private fun route(contact: ContactEntity, cleanup: Boolean, awaitingRoute: Set<String>): Route {
        chat.transportDao().activeRoute(contact.id)?.let {
            return when (it.status) {
                RouteState.Active -> Route.Active
                RouteState.Missing, RouteState.Pending -> Route.Pending
                RouteState.Unavailable -> Route.Unavailable
                else -> Route.Disconnected
            }
        }
        if (cleanup) return Route.CleanupPending
        if (contact.identityId in awaitingRoute) return Route.Pending
        val latest = chat.supportDatabase().query(
            "SELECT status FROM route WHERE contactId = ? ORDER BY generation DESC LIMIT 1",
            arrayOf<Any>(contact.id),
        ).use { if (it.moveToFirst()) it.getString(0) else null }
        return when {
            latest == RouteState.Revoked.name -> Route.Revoked
            latest != null -> Route.Disconnected
            contact.relationshipId?.let { chat.isRouteDisabled(contact.id, it) } == true -> Route.Disconnected
            else -> Route.Missing
        }
    }
}

internal fun ContactEntity.acceptsAvatar(): Boolean = features?.split(',')?.contains("avatar1") == true

internal fun ContactEntity.acceptsTransfers(): Boolean = features?.split(',')?.contains("tacr1") == true

internal fun ContactEntity.acceptsGroupFiles(): Boolean =
    acceptsTransfers() && features?.split(',')?.contains(GROUP_FILE_FEATURE) == true

internal fun ContactEntity.acceptsFiles(): Boolean = features?.split(',')?.contains("file1") == true

internal fun ContactEntity.groupSupport(): GroupSupport = when {
    features == null -> GroupSupport.Unknown
    features.split(',').contains(GROUP_FEATURE) -> GroupSupport.Yes
    else -> GroupSupport.No
}
