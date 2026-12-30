package us.voidpoint.arqs.chat.runtime.reactions

import java.time.Instant
import java.util.UUID
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ChatError
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.NextAction
import us.voidpoint.arqs.chat.core.outbound.OutboundEngine
import us.voidpoint.arqs.chat.core.ports.ChatCodec
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import us.voidpoint.arqs.chat.core.ports.REACTION_FEATURE
import us.voidpoint.arqs.chat.core.ports.isSingleEmoji
import us.voidpoint.arqs.chat.core.wire.createChatCodec
import us.voidpoint.arqs.chat.runtime.groups.GroupMessaging
import us.voidpoint.arqs.chat.runtime.groups.MEMBER_LEFT_CONTENT
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.GroupEntity
import us.voidpoint.arqs.chat.runtime.storage.GroupState
import us.voidpoint.arqs.chat.runtime.storage.MessageEntity
import us.voidpoint.arqs.chat.runtime.storage.ReactionEntity
import us.voidpoint.arqs.chat.runtime.storage.Trust

/** Start of the outbox key of a reaction, and of one in a group, which the group's ID follows. */
const val REACTION_KEY = "react:"
const val GROUP_REACTION_KEY = "greact:"

/** Reactions kept for messages that have not arrived. */
object HeldReactionLimits {
    const val PER_SENDER = 64
    const val TOTAL = 512
    const val RETENTION_MS = 7L * 24 * 3600 * 1000
}

private val LIMITS = CodecLimits(maxBytes = 1_024, maxDepth = 4)

internal fun ContactEntity.acceptsReactions(): Boolean = features?.split(',')?.contains(REACTION_FEATURE) == true

/** One reaction of each person to each message, in direct chats and in groups. Calls block. */
class Reactions internal constructor(
    private val chat: ChatStore,
    private val engine: OutboundEngine,
    private val groups: GroupMessaging,
    private val nowMs: () -> Long,
    /** While false nothing is offered, applied or shown. */
    val enabled: Boolean,
    private val groupsEnabled: Boolean,
    private val codec: ChatCodec = createChatCodec(),
) {
    private val dao get() = chat.reactionDao()
    private val messages get() = chat.messageDao()

    /** This user's reaction to one message, or with a null [emoji] its removal. */
    fun react(local: String, conversationId: String, messageId: UUID, order: Long, emoji: String?): Admission<Unit> {
        if (!enabled) return rejected(ErrorCode.Unsupported)
        if (emoji != null && !isSingleEmoji(emoji)) return rejected(ErrorCode.Invalid)
        return chat.inTransaction {
            val row = messages.messageByOrder(order)?.takeIf {
                it.conversationId == conversationId && it.messageId == messageId.toString() && it.contentType != MEMBER_LEFT_CONTENT
            } ?: return@inTransaction rejected(ErrorCode.Invalid)
            val current = dao.reaction(conversationId, row.senderIdentityId, row.messageId, local)
            if (current?.emoji == emoji) return@inTransaction Admission.Accepted(Unit)
            val group = chat.groupDao().byConversation(conversationId)
            val next = ReactionEntity(
                conversationId, row.senderIdentityId, row.messageId, local, emoji, (current?.seq ?: 0) + 1, nowMs(),
                heldUntilMs = null, announce = false, payload = null, owed = null,
            )
            if (group == null) direct(row, next) else inGroup(local, group, next)
        }
    }

    private fun direct(row: MessageEntity, next: ReactionEntity): Admission<Unit> {
        val contact = chat.installationDao().conversation(row.conversationId)
            ?.let { chat.installationDao().contact(it.contactId) }
        if (contact?.acceptsReactions() != true) return rejected(ErrorCode.Unsupported)
        val queued = engine.queueLatest(
            UUID.fromString(row.conversationId), "$REACTION_KEY${next.author}:${next.messageId}", next.seq, encode(next, null),
        )
        if (queued is Admission.Accepted) dao.save(next)
        return queued
    }

    private fun inGroup(local: String, group: GroupEntity, next: ReactionEntity): Admission<Unit> {
        if (!groupsEnabled || group.localIdentity != local) return rejected(ErrorCode.Invalid)
        groups.blocker(group)?.let { return rejected(it) }
        val waiting = next.copy(payload = encode(next, group.groupId), owed = groups.recipients(group).joinToString(","))
        dao.save(waiting)
        hand(group, waiting)
        return Admission.Accepted(Unit)
    }

    /** Gives the copies still owed to the outbox. A member without a way to be reached is tried again later. */
    private fun hand(group: GroupEntity, reaction: ReactionEntity) {
        val payload = reaction.payload ?: return
        val present = groups.recipients(group).toSet()
        val left = reaction.owed.orEmpty().split(',').filter { member ->
            if (member !in present) return@filter false
            val contact = chat.installationDao().contactByActiveIdentity(member)
                ?.takeIf { !it.blocked && it.retiredAtMs == null && it.trust == Trust.Verified } ?: return@filter true
            // Their app does not know reactions.
            if (!contact.acceptsReactions()) return@filter false
            engine.queueLatest(
                UUID.fromString(contact.conversationId),
                "$GROUP_REACTION_KEY${group.groupId}:${reaction.author}:${reaction.messageId}", reaction.seq, payload,
            ) !is Admission.Accepted
        }
        dao.save(if (left.isEmpty()) reaction.copy(payload = null, owed = null) else reaction.copy(owed = left.joinToString(",")))
    }

    /** Hands over what waited for a member's link, and forgets reactions whose message never came. */
    fun upkeep() {
        if (!enabled) return
        chat.inTransaction {
            for (reaction in dao.owed()) {
                val group = chat.groupDao().byConversation(reaction.conversationId)
                if (group?.state == GroupState.Active) hand(group, reaction)
                else dao.save(reaction.copy(payload = null, owed = null))
            }
            dao.expire(nowMs())
        }
    }

    /** Applies the reaction of the paired, verified [contact], inside its acceptance transaction. */
    internal fun receive(local: String, contact: ContactEntity, reaction: ChatContent.Reaction) {
        val sender = contact.activeIdentityId
        if (!enabled || sender == null || sender == local) return
        val id = reaction.messageId.toString()
        val author = reaction.author
        val conversationId: String
        // Rows of a direct chat are stored under who receives them, those of a group under this user.
        val recipient: String
        val groupId = reaction.groupId
        if (groupId == null) {
            if (author != local && author != sender) return
            conversationId = contact.conversationId
            recipient = if (author == local) sender else local
        } else {
            if (!groupsEnabled) return
            val group = chat.groupDao().group(groupId)?.takeIf { it.localIdentity == local } ?: return
            if (group.state != GroupState.Active && group.state != GroupState.Accepted) return
            if (author !in group.members.split(',') || sender !in groups.recipients(group)) return
            conversationId = group.conversationId
            recipient = local
        }
        val present = messages.message(recipient, author, id)?.let {
            // The same ID in another chat, or a line that is no message.
            if (it.conversationId != conversationId || it.contentType == MEMBER_LEFT_CONTENT) return
            true
        } ?: false
        val current = dao.reaction(conversationId, author, id, sender)
        if (current != null && reaction.seq <= current.seq) return
        val now = nowMs()
        if (!present) {
            // An own message is always here before anyone can react to it, unless it was deleted.
            if (author == local || messages.tombstone(recipient, author, id) != null) return
            if (current == null && (
                    dao.heldFrom(sender) >= HeldReactionLimits.PER_SENDER || dao.held() >= HeldReactionLimits.TOTAL
                    )
            ) return
        }
        dao.save(
            ReactionEntity(
                conversationId, author, id, sender, reaction.emoji, reaction.seq, now,
                heldUntilMs = if (present) null else now + HeldReactionLimits.RETENTION_MS,
                announce = author == local, payload = null, owed = null,
            ),
        )
    }

    private fun encode(reaction: ReactionEntity, groupId: String?): ByteArray {
        val content = ChatContent.Reaction(
            UUID.fromString(reaction.messageId), reaction.author, reaction.emoji, reaction.seq, groupId,
        )
        val event = ChatEvent(UUID.randomUUID(), Instant.ofEpochMilli(reaction.updatedAtMs), content)
        return (codec.encode(event, LIMITS) as CodecResult.Value).value
    }

    private fun rejected(code: ErrorCode) = Admission.Rejected(ChatError(code, false, NextAction.None))
}
