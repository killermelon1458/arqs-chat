package us.voidpoint.arqs.chat.runtime.groups

import java.time.Instant
import java.util.UUID
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ChatError
import us.voidpoint.arqs.chat.contract.ContactId
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.contract.Draft
import us.voidpoint.arqs.chat.contract.Evidence
import us.voidpoint.arqs.chat.contract.MessageId
import us.voidpoint.arqs.chat.runtime.storage.Direction
import us.voidpoint.arqs.chat.runtime.platform.GroupNotice
import us.voidpoint.arqs.chat.runtime.platform.GroupNotices
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.GroupAnswer
import us.voidpoint.arqs.chat.contract.GroupMemberView
import us.voidpoint.arqs.chat.contract.GroupRequirement
import us.voidpoint.arqs.chat.contract.GroupView
import us.voidpoint.arqs.chat.contract.NextAction
import us.voidpoint.arqs.chat.core.lifecycle.NamedContact
import us.voidpoint.arqs.chat.core.lifecycle.effectiveLabels
import us.voidpoint.arqs.chat.core.outbound.GROUP_ACK_KEY
import us.voidpoint.arqs.chat.core.outbound.GROUP_EVENT_KEY
import us.voidpoint.arqs.chat.core.outbound.OutboundEngine
import us.voidpoint.arqs.chat.core.ports.ChatCodec
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import us.voidpoint.arqs.chat.core.ports.GROUP_CONTROL_MAX_BYTES
import us.voidpoint.arqs.chat.core.ports.GROUP_FEATURE
import us.voidpoint.arqs.chat.core.ports.GROUP_MAX_MEMBERS
import us.voidpoint.arqs.chat.core.ports.GROUP_MIN_MEMBERS
import us.voidpoint.arqs.chat.core.ports.GROUP_NAME_MAX_BYTES
import us.voidpoint.arqs.chat.core.ports.GroupDescriptor
import us.voidpoint.arqs.chat.core.ports.MemberName
import us.voidpoint.arqs.chat.core.wire.createChatCodec
import us.voidpoint.arqs.chat.runtime.reactions.acceptsReactions
import us.voidpoint.arqs.chat.runtime.files.ChunkedTransfers
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.GroupDecision
import us.voidpoint.arqs.chat.runtime.storage.GroupEntity
import us.voidpoint.arqs.chat.runtime.storage.GroupEventEntity
import us.voidpoint.arqs.chat.runtime.storage.GroupExit
import us.voidpoint.arqs.chat.runtime.storage.GroupMemberEntity
import us.voidpoint.arqs.chat.runtime.storage.GroupOutboundEntity
import us.voidpoint.arqs.chat.runtime.storage.GroupOutboundKind
import us.voidpoint.arqs.chat.runtime.storage.GroupOutboundState
import us.voidpoint.arqs.chat.runtime.storage.GroupState
import us.voidpoint.arqs.chat.runtime.storage.Trust
import us.voidpoint.arqs.chat.contract.GroupState as ViewState

/** The limits of the group specification, and two stricter ones against one noisy contact. */
object GroupLimits {
    const val SETUP_MS = 7L * 24 * 3600 * 1000
    /** An event nobody acknowledged is given up after this. */
    const val OUTBOUND_MS = 14L * 24 * 3600 * 1000
    const val MAX_PENDING = 32
    const val MAX_PENDING_PER_CREATOR = 8
    const val MAX_STAGED_GROUPS = 32
    const val MAX_STAGED_GROUPS_PER_SENDER = 8
    const val MAX_STAGED_BYTES = 256 * 1024
    /** Events remembered from one member of one group; more are ignored. */
    const val MAX_EVENTS_PER_MEMBER = 32
}

/** Whom this device still trusts, and the record of what it had to refuse. */
internal interface GroupTrust {
    /** The published contact whose trust still holds for [fingerprint], or null. */
    fun trusted(fingerprint: String): ContactEntity?
    fun blocked(fingerprint: String): Boolean
    fun refuse()
    fun steady(): Boolean
}

private val SETUP = setOf(GroupState.Invited, GroupState.Accepted)
private const val PREVIEW_CHARS = 200
private const val DOUBT_RECHECK_MS = 15L * 60 * 1000
private val CODEC_LIMITS = CodecLimits(maxBytes = GROUP_CONTROL_MAX_BYTES, maxDepth = 4)
private val UNWANTED = Regex("[\\p{Cc}\\u061C\\u200B\\u200E\\u200F\\u2028-\\u202E\\u2060\\u2066-\\u2069\\uFEFF]")

/** A group or member name as stored: no control or reordering characters, and trimmed. */
internal fun cleanName(name: String?): String? = name?.replace(UNWANTED, "")?.trim()?.ifEmpty { null }

private fun fits(name: String) = name.toByteArray().size <= GROUP_NAME_MAX_BYTES

private fun cut(name: String): String {
    var end = name.length
    while (!fits(name.substring(0, end))) end--
    if (end > 0 && Character.isHighSurrogate(name[end - 1])) end--
    return name.substring(0, end).trimEnd()
}

/**
 * Group membership: creation, invitations, answers, ends and expiry. Every change is one database
 * transaction that also records what is owed to the other members; [pump] hands that to the
 * outbox. Nothing here creates a contact, pairs, or touches a route. [local] is always the full
 * fingerprint of the current identity. Calls block.
 */
class GroupCoordinator(
    private val chat: ChatStore,
    private val engine: OutboundEngine,
    private val nowMs: () -> Long,
    /** While false nothing is offered or applied, and received group events have no effect. */
    val enabled: Boolean,
    private val codec: ChatCodec = createChatCodec(),
    /** False while the wall clock is in doubt: nothing is then expired for good. */
    private val steadyClock: () -> Boolean = { true },
    /** This build offers reactions. */
    private val reactions: Boolean = false,
    /** Carries files; null in a build without files in groups. */
    files: ChunkedTransfers? = null,
) {
    private val dao get() = chat.groupDao()
    private val app get() = chat.installationDao()

    private val trust = object : GroupTrust {
        override fun trusted(fingerprint: String) = this@GroupCoordinator.trusted(fingerprint)
        override fun blocked(fingerprint: String) = this@GroupCoordinator.blocked(fingerprint)
        override fun refuse() = this@GroupCoordinator.refuse()
        override fun steady() = steadyClock()
    }

    /** Sending, receiving and reading the messages of groups. */
    val messages = GroupMessaging(chat, engine, nowMs, codec, trust, files)

    // User actions

    fun create(local: String, requestId: UUID, contactIds: List<String>, name: String?): Admission<ConversationId> {
        if (!enabled) return rejected(ErrorCode.Unsupported)
        val suggested = cleanName(name)
        if (suggested != null && !fits(suggested)) return rejected(ErrorCode.Oversize)
        return chat.inTransaction {
            val contacts = contactIds.map { app.contact(it) ?: return@inTransaction rejected(ErrorCode.Invalid) }
            val peers = contacts.map {
                it.activeIdentityId ?: return@inTransaction rejected(ErrorCode.VerificationRequired)
            }
            dao.byRequest(requestId.toString())?.let {
                val same = it.localIdentity == local && it.members == (peers + local).sorted().joinToString(",")
                return@inTransaction if (same) {
                    Admission.Accepted(ConversationId(UUID.fromString(it.conversationId)))
                } else {
                    rejected(ErrorCode.Invalid)
                }
            }
            val size = peers.size + 1
            if (size !in GROUP_MIN_MEMBERS..GROUP_MAX_MEMBERS || (peers + local).toSet().size != size) {
                return@inTransaction rejected(ErrorCode.Invalid)
            }
            for (peer in peers) {
                val code = when (requirement(peer)) {
                    GroupRequirement.Ready -> continue
                    GroupRequirement.Blocked -> ErrorCode.Blocked
                    GroupRequirement.NotPaired -> ErrorCode.VerificationRequired
                    GroupRequirement.SupportUnknown, GroupRequirement.NeedsUpdate -> ErrorCode.Unsupported
                }
                return@inTransaction rejected(code)
            }
            if (dao.pending(local).size >= GroupLimits.MAX_PENDING) return@inTransaction rejected(ErrorCode.RateLimited)
            val group = checkNotNull(GroupDescriptor.create(local, peers + local))
            val names = contacts.mapNotNull { contact ->
                cleanName(contact.peerName)?.let { MemberName(contact.activeIdentityId!!, cut(it)) }
            }
            val now = nowMs()
            val entity = entity(local, group, suggested, GroupState.Accepted, requestId.toString(), now)
            dao.insert(entity)
            group.members.forEach {
                dao.save(GroupMemberEntity(group.groupId, it, null, GroupDecision.Accept.takeIf { _ -> it == local }, null, now))
            }
            owe(local, group.groupId, peers, GroupOutboundKind.Invite, ChatContent.GroupInvite(group, suggested, names))
            Admission.Accepted(ConversationId(UUID.fromString(entity.conversationId)))
        }
    }

    fun accept(local: String, conversationId: String): Admission<Unit> = action(local, conversationId) { group ->
        when (group.state) {
            GroupState.Accepted, GroupState.Active -> return@action done()
            GroupState.Invited -> Unit
            GroupState.Expired -> return@action rejected(ErrorCode.Expired)
            GroupState.Declined, GroupState.Cancelled, GroupState.Left -> return@action rejected(ErrorCode.Cancelled)
        }
        if (nowMs() >= group.deadlineMs) {
            if (!steadyClock()) return@action rejected(ErrorCode.Temporary)
            expire(group)
            return@action rejected(ErrorCode.Expired)
        }
        val others = present(group).filter { it.fingerprint != local }
        if (others.any { requirement(it.fingerprint) != GroupRequirement.Ready }) {
            return@action rejected(ErrorCode.VerificationRequired)
        }
        answer(group, local, GroupDecision.Accept)
        dao.update(group.copy(state = GroupState.Accepted, updatedAtMs = nowMs()))
        owe(
            local, group.groupId, others.map { it.fingerprint }, GroupOutboundKind.Accept,
            ChatContent.GroupVote(descriptor(group), ChatContent.GroupVote.Decision.Accept),
        )
        evaluate(group.groupId)
        done()
    }

    fun decline(local: String, conversationId: String): Admission<Unit> = action(local, conversationId) { group ->
        if (group.state == GroupState.Declined) return@action done()
        if (group.state != GroupState.Invited) return@action rejected(ErrorCode.Invalid)
        answer(group, local, GroupDecision.Decline)
        val others = present(group).map { it.fingerprint }.filter { it != local }
        finish(group, GroupState.Declined)
        owe(
            local, group.groupId, others, GroupOutboundKind.Decline,
            ChatContent.GroupVote(descriptor(group), ChatContent.GroupVote.Decision.Decline),
        )
        done()
    }

    fun cancel(local: String, conversationId: String): Admission<Unit> = action(local, conversationId) { group ->
        if (group.state == GroupState.Cancelled) return@action done()
        if (group.state != GroupState.Accepted) return@action rejected(ErrorCode.Invalid)
        leaveMember(group, local, GroupExit.Cancel)
        cancelSetup(group, GroupState.Cancelled, notify = true)
        done()
    }

    /** Leaves an active group, which the others carry on. */
    fun leave(local: String, conversationId: String): Admission<Unit> = action(local, conversationId) { group ->
        when (group.state) {
            GroupState.Left -> done()
            GroupState.Active -> {
                leaveGroup(group, except = null)
                done()
            }
            else -> rejected(ErrorCode.Invalid)
        }
    }

    /**
     * This user blocked or removed [identity]: they leave the active groups with it, and end the
     * setups they had agreed to. Call in the transaction that blocks or removes. Nothing is sent to
     * [identity], and why is never said.
     */
    fun contactEnded(local: String, identity: String) {
        if (!enabled) return
        chat.inTransaction {
            for (group in dao.groups(local)) {
                val member = dao.members(group.groupId).firstOrNull { it.fingerprint == identity } ?: continue
                dao.outbound(group.groupId).filter { it.recipientIdentityId == identity }.forEach(::drop)
                if (member.exit != null) continue
                when (group.state) {
                    GroupState.Active -> leaveGroup(group, except = identity)
                    GroupState.Accepted -> {
                        leaveMember(group, local, GroupExit.Cancel)
                        cancelSetup(group, GroupState.Cancelled, notify = true, except = identity)
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun leaveGroup(group: GroupEntity, except: String?) {
        val local = group.localIdentity
        val others = present(group).map { it.fingerprint }.filter { it != local && it != except }
        leaveMember(group, local, GroupExit.Leave)
        dao.update(group.copy(state = GroupState.Left, updatedAtMs = nowMs()))
        messages.end(group.groupId, null)
        messages.drop(local, group.groupId, counted = false)
        owe(
            local, group.groupId, others, GroupOutboundKind.End,
            ChatContent.GroupEnd(group.groupId, ChatContent.GroupEnd.Kind.Leave),
        )
    }

    /** A member is no longer there: nothing more is owed to them, and the history says so. */
    private fun departed(group: GroupEntity, fingerprint: String, exit: GroupExit) {
        leaveMember(group, fingerprint, exit)
        dropOwed(group.groupId, fingerprint)
        messages.end(group.groupId, fingerprint)
        val shown = group.state == GroupState.Active || group.state in SETUP && exit != GroupExit.Cancel
        if (shown) messages.addLeftLine(group, fingerprint)
    }

    fun rename(local: String, conversationId: String, name: String?): Admission<Unit> {
        val cleaned = cleanName(name)
        if (cleaned != null && !fits(cleaned)) return rejected(ErrorCode.Oversize)
        return action(local, conversationId) { group ->
            dao.update(group.copy(localName = cleaned, updatedAtMs = nowMs()))
            done()
        }
    }

    /** Sends again what members of this group have not acknowledged. */
    suspend fun retry(local: String, conversationId: String): Admission<Unit> {
        if (!enabled) return rejected(ErrorCode.Unsupported)
        val group = chat.inTransaction { dao.byConversation(conversationId) }
        if (group == null || group.localIdentity != local) return rejected(ErrorCode.Invalid)
        pump(local, repeatGroup = group.groupId)
        return done()
    }

    // Received events

    /**
     * Applies an authenticated group event of the paired, verified contact [sender], inside the
     * transaction that accepts it. An event that is not this sender's to send has no effect and is
     * not acknowledged.
     */
    fun receive(local: String, sender: String, event: ChatEvent, payload: ByteArray, digest: String) {
        if (!enabled || sender == local) return
        val eventId = event.id.toString()
        val content = event.content
        if (content is ChatContent.GroupControlAck) return acknowledged(local, sender, content)
        if (content is ChatContent.GroupText) return messages.receive(local, sender, event, content, payload)
        if (content is ChatContent.FileOffer) return messages.receive(local, sender, event, content, payload)
        if (content is ChatContent.GroupReceipt) return messages.receipt(local, sender, content)
        val groupId = groupIdOf(content) ?: return
        dao.event(sender, eventId)?.let {
            if (it.digest == digest && it.localIdentity == local) acknowledge(local, sender, it.groupId, eventId)
            return
        }
        val roster = when (content) {
            is ChatContent.GroupInvite -> content.group.takeIf { sender == it.creator }
            is ChatContent.GroupVote -> content.group.takeIf { sender != it.creator && sender in it.members }
            else -> null
        }
        if (content !is ChatContent.GroupEnd && (roster == null || local !in roster.members)) return

        val known = dao.group(groupId)
        val record = GroupEventEntity(
            sender, eventId, local, groupId, digest, null, nowMs(), nowMs() + GroupLimits.SETUP_MS,
        )
        if (known != null) {
            if (known.localIdentity != local || sender !in roster(known)) return
            // Past the limit only what ends this member's part still counts, which happens once.
            if (dao.eventsFrom(sender, groupId) >= GroupLimits.MAX_EVENTS_PER_MEMBER && !ends(known, sender, content)) {
                return
            }
            dao.save(record)
            apply(local, known, sender, content)
        } else if (content is ChatContent.GroupInvite) {
            val pending = dao.pending(local)
            if (pending.size >= GroupLimits.MAX_PENDING ||
                pending.count { it.creator == sender } >= GroupLimits.MAX_PENDING_PER_CREATOR
            ) return refuse()
            dao.save(record)
            invited(local, content)
        } else {
            if (!stage(local, record, content, payload)) return
        }
        acknowledge(local, sender, groupId, eventId)
        evaluate(groupId)
    }

    /** The same envelope again: its acknowledgement may have been lost. */
    fun duplicate(local: String, sender: String, event: ChatEvent, digest: String) {
        if (!enabled) return
        val content = event.content
        if (content is ChatContent.GroupText) return messages.duplicate(local, sender, event, content, digest)
        val known = dao.event(sender, event.id.toString())?.takeIf { !it.isText } ?: return
        if (known.digest == digest && known.localIdentity == local) {
            acknowledge(local, sender, known.groupId, known.eventId)
        }
    }

    private fun invited(local: String, invite: ChatContent.GroupInvite) {
        val group = invite.group
        val now = nowMs()
        dao.insert(entity(local, group, cleanName(invite.name), GroupState.Invited, null, now))
        val names = invite.memberNames.associate { it.member to cleanName(it.name) }
        group.members.forEach {
            dao.save(
                GroupMemberEntity(
                    group.groupId, it, names[it], GroupDecision.Accept.takeIf { _ -> it == group.creator }, null, now,
                ),
            )
        }
        // What other members sent before the proposal arrived.
        for (early in dao.staged(group.groupId)) {
            // Too old to count, whether or not upkeep has cleared it.
            val stale = nowMs() >= early.expiresAtMs
            if (stale && !steadyClock()) continue
            val content = decode(early.payload!!)
            dao.save(early.copy(payload = null))
            if (stale) continue
            if (content == null || early.localIdentity != local || early.senderIdentityId !in group.members) continue
            if (content is ChatContent.GroupVote && early.senderIdentityId == group.creator) continue
            apply(local, checkNotNull(dao.group(group.groupId)), early.senderIdentityId, content)
        }
    }

    /** Keeps a vote or end of a group whose proposal has not arrived. False when it was refused. */
    private fun stage(local: String, record: GroupEventEntity, content: ChatContent, payload: ByteArray): Boolean {
        val staged = dao.allStaged(local)
        val sender = record.senderIdentityId
        val ids = staged.mapTo(HashSet()) { it.groupId }
        val own = staged.filter { it.senderIdentityId == sender }.mapTo(HashSet()) { it.groupId }
        if (record.groupId !in ids && (ids.size >= GroupLimits.MAX_STAGED_GROUPS) ||
            record.groupId !in own && own.size >= GroupLimits.MAX_STAGED_GROUPS_PER_SENDER
        ) {
            refuse()
            return false
        }
        // One stored decision and one stored end of each member; a decline outranks an acceptance.
        val same = staged.filter { it.senderIdentityId == sender && it.groupId == record.groupId }
            .filter { record.receivedAtMs < it.expiresAtMs }
            .firstOrNull { decode(it.payload!!)?.javaClass == content.javaClass }
        val declines = content is ChatContent.GroupVote && content.decision == ChatContent.GroupVote.Decision.Decline
        val replaces = same != null && declines &&
            (decode(same.payload!!) as ChatContent.GroupVote).decision != ChatContent.GroupVote.Decision.Decline
        // Past the limit only an end or a decline that is not kept yet is still taken.
        if (dao.eventsFrom(sender, record.groupId) >= GroupLimits.MAX_EVENTS_PER_MEMBER &&
            !(replaces || same == null && (content is ChatContent.GroupEnd || declines))
        ) return false
        if (same != null && !replaces) {
            dao.save(record)
            return true
        }
        val held = staged.sumOf { it.payload!!.size } - (same?.payload?.size ?: 0)
        if (held + payload.size > GroupLimits.MAX_STAGED_BYTES) {
            refuse()
            return false
        }
        same?.let { dao.save(it.copy(payload = null)) }
        dao.save(record.copy(payload = payload))
        return true
    }

    /** True when [content] would end [sender]'s part in the group, which has not ended yet. */
    private fun ends(group: GroupEntity, sender: String, content: ChatContent): Boolean {
        val member = dao.members(group.groupId).firstOrNull { it.fingerprint == sender } ?: return false
        if (member.exit != null) return false
        return content is ChatContent.GroupEnd || content is ChatContent.GroupVote &&
            content.decision == ChatContent.GroupVote.Decision.Decline && member.decision != GroupDecision.Decline
    }

    /** A vote or end of a listed member for a known group. */
    private fun apply(local: String, group: GroupEntity, sender: String, content: ChatContent) {
        val member = dao.members(group.groupId).first { it.fingerprint == sender }
        // An end is final for its sender.
        if (member.exit != null) return
        when (content) {
            is ChatContent.GroupVote -> {
                val decision = if (content.decision == ChatContent.GroupVote.Decision.Accept) {
                    GroupDecision.Accept
                } else {
                    GroupDecision.Decline
                }
                if (member.decision == decision) return
                if (group.state == GroupState.Active) {
                    // A contradiction after activation only means that its sender has left.
                    departed(group, sender, GroupExit.Leave)
                } else if (decision == GroupDecision.Decline) {
                    answer(group, sender, decision)
                    dropOwed(group.groupId, sender)
                    if (group.state in SETUP) {
                        cancelSetup(group, GroupState.Cancelled, notify = group.creator == local, except = sender)
                    }
                } else if (member.decision == null) {
                    answer(group, sender, decision)
                }
            }
            is ChatContent.GroupEnd -> {
                val exit = if (content.kind == ChatContent.GroupEnd.Kind.Leave) GroupExit.Leave else GroupExit.Cancel
                // Leaving proves that the sender had activated, so it had accepted.
                if (exit == GroupExit.Leave && member.decision == null) answer(group, sender, GroupDecision.Accept)
                departed(group, sender, exit)
                if (exit == GroupExit.Cancel && group.state in SETUP) {
                    cancelSetup(group, GroupState.Cancelled, notify = group.state == GroupState.Accepted, except = sender)
                }
            }
            else -> Unit
        }
    }

    private fun acknowledged(local: String, sender: String, ack: ChatContent.GroupControlAck) {
        val owed = dao.outboundEvent(sender, ack.forEventId.toString()) ?: return
        if (owed.localIdentity != local || owed.groupId != ack.groupId || owed.kind == GroupOutboundKind.Ack) return
        if (owed.state == GroupOutboundState.Pending) {
            dao.update(owed.copy(state = GroupOutboundState.Done, updatedAtMs = nowMs()))
        }
        engine.settleEvent(sender, GROUP_EVENT_KEY + owed.eventId, "acknowledged")
    }

    private fun acknowledge(local: String, sender: String, groupId: String, eventId: String) {
        val now = nowMs()
        val owed = dao.ackFor(sender, eventId)
        if (owed != null) {
            dao.update(owed.copy(state = GroupOutboundState.Pending, updatedAtMs = now))
            return
        }
        val id = UUID.randomUUID()
        val content = ChatContent.GroupControlAck(groupId, UUID.fromString(eventId))
        dao.insert(
            GroupOutboundEntity(
                sender, id.toString(), local, groupId, GroupOutboundKind.Ack, eventId, encode(id, content),
                GroupOutboundState.Pending, now, now,
            ),
        )
    }

    private fun refuse() {
        app.installation()?.let { app.updateInstallation(it.copy(groupRefusals = it.groupRefusals + 1)) }
    }

    // Upkeep

    /** Expires setups and early events, activates what is complete and gives up old events. */
    fun advance(local: String) {
        if (!enabled) return
        chat.inTransaction {
            val now = nowMs()
            // Looked at every time, so that a change of the clock is noticed.
            val steady = steadyClock()
            for (group in dao.pending(local)) {
                // A block or removal whose groups were not ended with it.
                val ended = group.state == GroupState.Accepted && present(group).any {
                    it.fingerprint != local && trusted(it.fingerprint) == null &&
                        (blocked(it.fingerprint) || removed(it.fingerprint))
                }
                if (ended) {
                    val who = present(group).first { blocked(it.fingerprint) || removed(it.fingerprint) }.fingerprint
                    contactEnded(local, who)
                } else if (now < group.deadlineMs) evaluate(group.groupId) else if (steady) expire(group)
            }
            for (group in dao.groups(local)) {
                if (group.state == GroupState.Active) reconcile(group.groupId)
            }
            if (!steady) return@inTransaction
            messages.expire(local)
            for (early in dao.allStaged(local)) {
                if (now >= early.expiresAtMs) dao.save(early.copy(payload = null))
            }
            for (owed in dao.pendingOutbound(local)) {
                // An acknowledgement is asked for again long after it was first owed.
                val since = if (owed.kind == GroupOutboundKind.Ack) owed.updatedAtMs else owed.createdAtMs
                if (now - since >= GroupLimits.OUTBOUND_MS) drop(owed)
            }
        }
    }

    /**
     * What happened to the contacts of an active group. A block or removal means this user leaves.
     * An identity no contact carries any more was replaced: it is gone, and the group goes on.
     * Trust that is only in question suspends writing and changes nothing.
     */
    private fun reconcile(groupId: String) {
        var group = dao.group(groupId) ?: return
        for (member in present(group)) {
            val who = member.fingerprint
            if (who == group.localIdentity || trusted(who) != null) continue
            if (blocked(who) || removed(who)) return leaveGroup(group, except = who)
            if (!known(who)) departed(group, who, GroupExit.Replaced)
            group = dao.group(groupId) ?: return
        }
        messages.release(groupId)
    }

    private fun removed(fingerprint: String) = exists(
        "SELECT 1 FROM contact WHERE identityId = ? AND retiredAtMs IS NOT NULL LIMIT 1", fingerprint,
    )

    private fun known(fingerprint: String) = exists(
        "SELECT 1 FROM contact WHERE identityId = ? OR activeIdentityId = ? LIMIT 1", fingerprint, fingerprint,
    )

    private fun exists(sql: String, vararg args: String): Boolean =
        chat.supportDatabase().query(sql, arrayOf<Any>(*args)).use { it.moveToFirst() }

    /**
     * Gives the outbox what is owed to members who can be sent to now. The rest waits: without a
     * route, without trust, and to a contact that has not said it has groups, nothing is sent.
     */
    suspend fun pump(local: String, repeatGroup: String? = null) {
        if (!enabled) return
        messages.pump(local)
        for (owed in chat.inTransaction { dao.pendingOutbound(local) }) {
            val contact = trusted(owed.recipientIdentityId) ?: continue
            val ack = owed.kind == GroupOutboundKind.Ack
            if (!ack && !contact.hasGroups()) continue
            val key = (if (ack) GROUP_ACK_KEY else GROUP_EVENT_KEY) + owed.eventId
            val queued = engine.queueEvent(
                UUID.fromString(contact.conversationId), key, owed.payload,
                repeat = ack || owed.groupId == repeatGroup,
            )
            if (queued !is Admission.Accepted) continue
            chat.inTransaction {
                val current = dao.outboundEvent(owed.recipientIdentityId, owed.eventId)
                if (current?.state == GroupOutboundState.Dropped) {
                    engine.settleEvent(owed.recipientIdentityId, key, "superseded")
                } else if (ack && current != null) {
                    dao.update(current.copy(state = GroupOutboundState.Done))
                }
            }
        }
    }

    /** The earliest time [advance] has something to expire, or null. */
    fun nextDeadlineMs(local: String): Long? = if (!enabled) null else chat.inTransaction {
        (
            dao.pending(local).map { it.deadlineMs } + dao.allStaged(local).map { it.expiresAtMs } +
                listOfNotNull(messages.nextDeadlineMs(local))
            ).minOrNull()?.let {
                // While the clock is in doubt a passed deadline is only looked at again later.
                if (it <= nowMs() && !steadyClock()) nowMs() + DOUBT_RECHECK_MS else it
            }
    }

    private fun expire(group: GroupEntity) =
        cancelSetup(group, GroupState.Expired, notify = group.state == GroupState.Accepted)

    /** Activation needs this user's answer, a direct acceptance of everyone else, and trust. */
    private fun evaluate(groupId: String) {
        val group = dao.group(groupId) ?: return
        if (group.state != GroupState.Accepted) return
        if (nowMs() >= group.deadlineMs) return if (steadyClock()) expire(group) else Unit
        val members = dao.members(groupId)
        if (members.any { it.decision != GroupDecision.Accept }) return
        if (members.any { it.exit == null && it.fingerprint != group.localIdentity && trusted(it.fingerprint) == null }) {
            return
        }
        dao.update(group.copy(state = GroupState.Active, updatedAtMs = nowMs()))
        messages.release(groupId)
    }

    /** Ends a pending setup. [notify] tells the members who are still in it. */
    private fun cancelSetup(group: GroupEntity, state: GroupState, notify: Boolean, except: String? = null) {
        val remaining = present(group).filter { it.decision != GroupDecision.Decline }.map { it.fingerprint }
        finish(group, state)
        if (!notify) return
        owe(
            group.localIdentity, group.groupId, remaining.filter { it != group.localIdentity && it != except },
            GroupOutboundKind.End, ChatContent.GroupEnd(group.groupId, ChatContent.GroupEnd.Kind.Cancel),
        )
    }

    /** Makes the setup final. Nothing changes a final state. */
    private fun finish(group: GroupEntity, state: GroupState) {
        dao.update(group.copy(state = state, updatedAtMs = nowMs()))
        messages.drop(group.localIdentity, group.groupId, counted = state != GroupState.Declined)
        dao.outbound(group.groupId)
            .filter { it.kind == GroupOutboundKind.Invite || it.kind == GroupOutboundKind.Accept }
            .forEach(::drop)
    }

    private fun dropOwed(groupId: String, member: String) = dao.outbound(groupId)
        .filter { it.recipientIdentityId == member && it.kind != GroupOutboundKind.Ack }
        .forEach(::drop)

    private fun drop(owed: GroupOutboundEntity) {
        if (owed.state != GroupOutboundState.Pending) return
        dao.update(owed.copy(state = GroupOutboundState.Dropped, updatedAtMs = nowMs()))
        val prefix = if (owed.kind == GroupOutboundKind.Ack) GROUP_ACK_KEY else GROUP_EVENT_KEY
        engine.settleEvent(owed.recipientIdentityId, prefix + owed.eventId, "superseded")
    }

    /** One logical event, with the same ID and bytes for every recipient. */
    private fun owe(
        local: String, groupId: String, recipients: List<String>, kind: GroupOutboundKind, content: ChatContent,
    ) {
        val id = UUID.randomUUID()
        val bytes = encode(id, content)
        val now = nowMs()
        recipients.forEach {
            dao.insert(
                GroupOutboundEntity(
                    it, id.toString(), local, groupId, kind, null, bytes, GroupOutboundState.Pending, now, now,
                ),
            )
        }
    }

    // Views

    /** For notifications: an open invitation, or an unmuted group with messages. */
    val notices = object : GroupNotices {
        override fun notice(conversationId: String): GroupNotice? {
            if (!enabled) return null
            return chat.inTransaction {
                val group = dao.byConversation(conversationId)?.takeIf { !it.hidden && !it.muted }
                    ?: return@inTransaction null
                if (group.state != GroupState.Invited && group.state != GroupState.Active) return@inTransaction null
                val view = views(group.localIdentity).single { it.conversation.value.toString() == conversationId }
                GroupNotice(view.title, group.state == GroupState.Invited, view.unread)
            }
        }

        override fun invitations(): List<String> = if (!enabled) emptyList() else chat.inTransaction {
            dao.invitations().map { it.conversationId }
        }

        override fun announced(conversationId: String) = chat.inTransaction {
            dao.byConversation(conversationId)?.let { dao.update(it.copy(announced = true)) }
            Unit
        }

        override fun sender(conversationId: String, fingerprint: String): String = chat.inTransaction {
            val contacts = app.activeContacts()
            val labels = effectiveLabels(contacts.map { NamedContact(it.id, it.identityId, it.peerName, it.nickname) })
            contacts.firstOrNull { it.activeIdentityId == fingerprint }?.let { labels[it.id] } ?: fingerprint.take(8)
        }
    }

    /** Every group of [local], newest first. */
    fun views(local: String): List<GroupView> {
        if (!enabled) return emptyList()
        return chat.inTransaction {
            val contacts = app.activeContacts()
            val labels = effectiveLabels(contacts.map { NamedContact(it.id, it.identityId, it.peerName, it.nickname) })
            val byIdentity = contacts.mapNotNull { c -> c.activeIdentityId?.let { it to c } }.toMap()
            val ownName = app.installation()?.displayName
            dao.groups(local).filterNot { it.hidden }.map { group ->
                val unsent = dao.outbound(group.groupId)
                    .filter { it.kind != GroupOutboundKind.Ack && it.state == GroupOutboundState.Pending }
                    .mapTo(HashSet()) { it.recipientIdentityId }
                val members = dao.members(group.groupId).map { member ->
                    val self = member.fingerprint == local
                    val contact = byIdentity[member.fingerprint]
                    val prefix = member.fingerprint.take(8)
                    GroupMemberView(
                        fingerprint = member.fingerprint,
                        contact = contact?.let { ContactId(UUID.fromString(it.id)) },
                        label = if (self) ownName ?: prefix else contact?.let { labels[it.id] } ?: prefix,
                        invitedName = member.invitedName.takeIf { contact == null && !self },
                        isSelf = self,
                        isCreator = member.fingerprint == group.creator,
                        answer = when {
                            member.exit == GroupExit.Leave || member.exit == GroupExit.Replaced -> GroupAnswer.Left
                            member.exit == GroupExit.Cancel -> GroupAnswer.Cancelled
                            member.decision == GroupDecision.Accept -> GroupAnswer.Accepted
                            member.decision == GroupDecision.Decline -> GroupAnswer.Declined
                            else -> GroupAnswer.None
                        },
                        requirement = if (self) GroupRequirement.Ready else requirement(member.fingerprint),
                        sending = member.fingerprint in unsent,
                    )
                }
                val others = members.filterNot { it.isSelf }
                val blocker = messages.blocker(group)
                val last = chat.messageDao().pageBefore(group.conversationId, Long.MAX_VALUE, 1).firstOrNull()
                GroupView(
                    conversation = ConversationId(UUID.fromString(group.conversationId)),
                    title = group.localName ?: group.suggestedName ?: others.joinToString(", ") { it.label },
                    localName = group.localName,
                    state = when (group.state) {
                        GroupState.Accepted -> ViewState.Waiting
                        else -> ViewState.valueOf(group.state.name)
                    },
                    createdByYou = group.creator == local,
                    members = members,
                    expiresAt = group.deadlineMs.takeIf { group.state in SETUP }?.let(Instant::ofEpochMilli),
                    canAccept = group.state == GroupState.Invited && nowMs() < group.deadlineMs &&
                        others.all { it.answer == GroupAnswer.Left || it.requirement == GroupRequirement.Ready },
                    muted = group.muted,
                    unread = group.unreadCount,
                    canSend = blocker == null,
                    canSendFiles = messages.canSendFiles(group),
                    canReact = reactions && blocker == null && members.any {
                        !it.isSelf && it.answer == GroupAnswer.Accepted && byIdentity[it.fingerprint]?.acceptsReactions() == true
                    },
                    sendBlockedBy = blocker.takeIf { group.state == GroupState.Active },
                    preview = last?.content?.take(PREVIEW_CHARS)?.ifEmpty { null },
                    updatedAt = Instant.ofEpochMilli(group.lastMessageAtMs ?: group.createdAtMs),
                    draft = draft(group),
                    outgoingEvidence = last?.takeIf { it.direction == Direction.Outgoing }
                        ?.let { Evidence.valueOf(it.evidence.name) },
                )
            }
        }
    }

    private fun draft(group: GroupEntity): Draft? {
        val quoted = group.draftReplyTo?.split(':')
        val reply = quoted?.getOrNull(1)?.let { MessageId(UUID.fromString(it)) }
        if (group.draft == null && reply == null) return null
        return Draft(group.draft.orEmpty(), reply, quoted?.first())
    }

    // Shared

    private inline fun action(
        local: String, conversationId: String, crossinline block: (GroupEntity) -> Admission<Unit>,
    ): Admission<Unit> {
        if (!enabled) return rejected(ErrorCode.Unsupported)
        return chat.inTransaction {
            val group = dao.byConversation(conversationId)
            if (group == null || group.localIdentity != local) rejected(ErrorCode.Invalid) else block(group)
        }
    }

    private fun entity(
        local: String, group: GroupDescriptor, name: String?, state: GroupState, requestId: String?, now: Long,
    ) = GroupEntity(
        groupId = group.groupId, conversationId = UUID.randomUUID().toString(), localIdentity = local,
        creator = group.creator, nonce = group.nonce.toString(), members = group.members.joinToString(","),
        suggestedName = name, localName = null, state = state, createRequestId = requestId, muted = false,
        unreadCount = 0, draft = null, draftReplyTo = null, lastMessageAtMs = null, createdAtMs = now,
        deadlineMs = now + GroupLimits.SETUP_MS, updatedAtMs = now,
    )

    private fun roster(group: GroupEntity) = group.members.split(',')

    private fun descriptor(group: GroupEntity): GroupDescriptor =
        checkNotNull(GroupDescriptor.of(group.creator, UUID.fromString(group.nonce), roster(group)))

    /** Members who have not left or cancelled. */
    private fun present(group: GroupEntity) = dao.members(group.groupId).filter { it.exit == null }

    private fun answer(group: GroupEntity, fingerprint: String, decision: GroupDecision) {
        val member = dao.members(group.groupId).first { it.fingerprint == fingerprint }
        dao.save(member.copy(decision = decision, updatedAtMs = nowMs()))
    }

    private fun leaveMember(group: GroupEntity, fingerprint: String, exit: GroupExit) {
        val member = dao.members(group.groupId).first { it.fingerprint == fingerprint }
        dao.save(member.copy(exit = exit, updatedAtMs = nowMs()))
    }

    /** The published contact whose trust still holds for [fingerprint], or null. */
    private fun trusted(fingerprint: String): ContactEntity? = app.contactByActiveIdentity(fingerprint)
        ?.takeIf { !it.blocked && it.retiredAtMs == null && it.trust == Trust.Verified }

    private fun requirement(fingerprint: String): GroupRequirement {
        val contact = trusted(fingerprint)
        return when {
            contact == null -> if (blocked(fingerprint)) GroupRequirement.Blocked else GroupRequirement.NotPaired
            contact.features == null -> GroupRequirement.SupportUnknown
            !contact.hasGroups() -> GroupRequirement.NeedsUpdate
            else -> GroupRequirement.Ready
        }
    }

    private fun blocked(fingerprint: String): Boolean = chat.supportDatabase().query(
        "SELECT 1 FROM contact WHERE blocked = 1 AND (identityId = ? OR activeIdentityId = ?) LIMIT 1",
        arrayOf<Any>(fingerprint, fingerprint),
    ).use { it.moveToFirst() }

    private fun ContactEntity.hasGroups() = features?.split(',')?.contains(GROUP_FEATURE) == true

    private fun groupIdOf(content: ChatContent): String? = when (content) {
        is ChatContent.GroupInvite -> content.group.groupId
        is ChatContent.GroupVote -> content.group.groupId
        is ChatContent.GroupEnd -> content.groupId
        else -> null
    }

    private fun encode(id: UUID, content: ChatContent): ByteArray {
        val event = ChatEvent(id, Instant.ofEpochMilli(nowMs()), content)
        return (codec.encode(event, CODEC_LIMITS) as CodecResult.Value).value
    }

    private fun decode(payload: ByteArray): ChatContent? =
        (codec.decode(payload, CODEC_LIMITS) as? CodecResult.Value)?.value?.content

    private fun done(): Admission<Unit> = Admission.Accepted(Unit)

    private fun rejected(code: ErrorCode) = Admission.Rejected(ChatError(code, false, NextAction.None))
}
