package us.voidpoint.arqs.chat.runtime.contacts

import us.voidpoint.arqs.chat.runtime.lifecycle.RoomLifecycleStore
import us.voidpoint.arqs.chat.contract.ChatError
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.NextAction
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.ConversationEntity
import us.voidpoint.arqs.chat.runtime.storage.PairingState
import us.voidpoint.arqs.chat.runtime.storage.Trust

/**
 * An identity the user explicitly approved and whose E2EE relationship the caller has confirmed to
 * be ACTIVE for exactly [peerIdentityId].
 */
data class ApprovedIdentity(
    val peerIdentityId: String,
    val relationshipId: String,
    /** Contact the user chose to continue under this identity, with the relationship it then had. */
    val replaceContactId: String? = null,
    val replaceRelationshipId: String? = null,
    /** Endpoint the approved artifact offered, if any. */
    val offeredEndpoint: String? = null,
)

/** Outcome of publishing one approved identity. */
sealed interface Publication {
    /** [changed] is false when the contact and conversation were already exactly as published. */
    data class Published(val contactId: String, val conversationId: String, val changed: Boolean) : Publication
    data class Refused(val error: ChatError) : Publication
}

/**
 * Writes the contact and conversation for an approved identity in one application transaction, so a
 * process death leaves both or neither. Repeating a publication changes nothing. It never alters
 * E2EE trust, message history or queued work, and never lifts a block or a removal.
 *
 * `contact.updatedAtMs` advances only when a contact is created or bound to another relationship.
 */
class ContactPublisher(
    private val chatStore: ChatStore,
    private val nowMs: () -> Long,
) {
    fun publish(identity: ApprovedIdentity): Publication = chatStore.inTransaction {
        val dao = chatStore.installationDao()
        val peer = identity.peerIdentityId
        if (isBlocked(peer)) return@inTransaction refused(ErrorCode.Blocked)
        // Removal is persisted before revocation; an unfinished removal must not be undone.
        if (wasRemoved(identity.relationshipId)) return@inTransaction refused(ErrorCode.Cancelled)

        val existing = dao.contactByActiveIdentity(peer)
        if (existing != null) {
            val chosen = identity.replaceContactId
            // Never drop the user's choice of contact silently.
            if (chosen != null && chosen != existing.id && existing.relationshipId != identity.relationshipId) {
                return@inTransaction refused(ErrorCode.PairingMismatch)
            }
            return@inTransaction when {
                existing.retiredAtMs != null -> refused(ErrorCode.Cancelled)
                existing.relationshipId != identity.relationshipId -> rebind(existing, identity)
                existing.trust != Trust.Verified -> refused(ErrorCode.VerificationRequired)
                else -> published(existing, ensureConversation(existing))
            }
        }
        val replaceId = identity.replaceContactId
        if (replaceId != null) {
            val replaced = dao.contact(replaceId)
            // The user chose continuity for the contact as it was; anything else needs a new decision.
            if (replaced == null || replaced.retiredAtMs != null || replaced.blocked ||
                replaced.relationshipId != identity.replaceRelationshipId
            ) return@inTransaction refused(ErrorCode.PairingMismatch)
            return@inTransaction rebind(replaced, identity)
        }
        create(identity)
    }

    /** A block covers every row that ever carried this identity, including retired ones. */
    fun isBlocked(peerIdentityId: String): Boolean = exists(
        "SELECT 1 FROM contact WHERE blocked = 1 AND (identityId = ? OR activeIdentityId = ?) LIMIT 1",
        peerIdentityId, peerIdentityId,
    )

    /** Whether a contact that was not retired is bound to this relationship. */
    fun isReferenced(relationshipId: String): Boolean =
        chatStore.installationDao().activeContacts().any { it.relationshipId == relationshipId }

    private fun wasRemoved(relationshipId: String): Boolean = exists(
        "SELECT 1 FROM contact WHERE retiredAtMs IS NOT NULL AND relationshipId = ? LIMIT 1", relationshipId,
    )

    // No DAO query finds retired rows, so these read the shared database directly.
    private fun exists(sql: String, vararg args: String): Boolean =
        chatStore.supportDatabase().query(sql, arrayOf<Any>(*args)).use { it.moveToFirst() }

    private fun create(identity: ApprovedIdentity): Publication {
        val now = nowMs()
        val contact = ContactEntity(
            id = chatStore.newId(), identityId = identity.peerIdentityId,
            activeIdentityId = identity.peerIdentityId, relationshipId = identity.relationshipId,
            conversationId = chatStore.newId(), peerName = null, sharedNameRevision = 0, nickname = null,
            avatarRef = null, trust = Trust.Verified, blocked = false, muted = false,
            pairingState = PairingState.Paired, createdAtMs = now, updatedAtMs = now, retiredAtMs = null,
        )
        chatStore.installationDao().insertContact(contact)
        ensureConversation(contact)
        return Publication.Published(contact.id, contact.conversationId, changed = true)
    }

    /**
     * Binds a contact to the newly approved relationship, keeping its conversation and history.
     * Stored messages remain attributed to the identities that sent and received them.
     */
    private fun rebind(contact: ContactEntity, identity: ApprovedIdentity): Publication {
        val identityChanged = contact.activeIdentityId != identity.peerIdentityId
        val now = maxOf(nowMs(), contact.updatedAtMs + 1)
        val updated = contact.copy(
            identityId = identity.peerIdentityId, activeIdentityId = identity.peerIdentityId,
            relationshipId = identity.relationshipId, trust = Trust.Verified,
            pairingState = PairingState.Paired,
            // A new identity numbers its shared name from the start.
            sharedNameRevision = if (identityChanged) 0 else contact.sharedNameRevision,
            updatedAtMs = now,
        ).let { c ->
            if (identityChanged) c.copy(receivedAvatarRef = null, receivedAvatarRevision = 0) else c
        }
        chatStore.installationDao().updateContact(updated)
        if (identityChanged) {
            val transport = chatStore.transportDao()
            val route = transport.activeRoute(contact.id)
            // A route to another endpoint belongs to the old keys. Between the same endpoints the
            // relay keeps one link, and retiring its row would forbid adopting that link again.
            // The old link is revoked as well, from a cleanup record saved with this change.
            if (route != null && route.remoteEndpoint != identity.offeredEndpoint) {
                RoomLifecycleStore(chatStore).replaceRoute(route.id, now)
            }
        }
        ensureConversation(updated)
        return Publication.Published(updated.id, updated.conversationId, changed = true)
    }

    /** True when the conversation had to be created. */
    private fun ensureConversation(contact: ContactEntity): Boolean {
        val dao = chatStore.installationDao()
        if (dao.conversation(contact.conversationId) != null) return false
        dao.insertConversation(
            ConversationEntity(
                id = contact.conversationId, contactId = contact.id, draft = null, draftReplyToId = null,
                unreadCount = 0, muted = contact.muted, lastMessageAtMs = null, updatedAtMs = nowMs(),
            ),
        )
        return true
    }

    private fun published(contact: ContactEntity, changed: Boolean): Publication =
        Publication.Published(contact.id, contact.conversationId, changed)

    private fun refused(code: ErrorCode): Publication =
        Publication.Refused(ChatError(code, retryable = false, nextAction = NextAction.Review))
}
