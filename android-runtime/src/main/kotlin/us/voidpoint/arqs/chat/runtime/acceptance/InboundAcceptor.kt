package us.voidpoint.arqs.chat.runtime.acceptance

import us.voidpoint.arqs.chat.core.inbound.AckReason
import us.voidpoint.arqs.chat.core.inbound.InboundAcceptance
import us.voidpoint.arqs.chat.core.inbound.InboundDisposition
import us.voidpoint.arqs.chat.core.inbound.ProfileDecision
import us.voidpoint.arqs.chat.core.inbound.RetainReason
import us.voidpoint.arqs.chat.core.inbound.decideProfile
import us.voidpoint.arqs.chat.core.ports.ChatCodec
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import us.voidpoint.arqs.chat.core.wire.createChatCodec
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.Direction
import us.voidpoint.arqs.chat.runtime.storage.Evidence
import us.voidpoint.arqs.chat.runtime.storage.IdentityStatus
import us.voidpoint.arqs.chat.runtime.storage.IncomingMessage
import us.voidpoint.arqs.chat.runtime.storage.MessageInsertion
import us.voidpoint.arqs.chat.runtime.storage.ReceiptKind
import us.voidpoint.arqs.chat.runtime.storage.ReceiptState
import us.voidpoint.arqs.chat.runtime.storage.SendStatus
import us.voidpoint.arqs.chat.runtime.storage.Trust
import us.voidpoint.arqs.e2ee.AcceptanceHandler
import us.voidpoint.arqs.e2ee.DeferredEnvelopes
import us.voidpoint.arqs.e2ee.E2eeException
import us.voidpoint.arqs.e2ee.ErrorCategory
import us.voidpoint.arqs.e2ee.OpenResult
import us.voidpoint.arqs.e2ee.ReceiveOutcome
import us.voidpoint.arqs.e2ee.VerifiedMessage
import java.security.MessageDigest

/** Counts for one pass over deferral custody. */
data class DeferredReport(
    val accepted: Int = 0,
    val rejected: Int = 0,
    val retained: Int = 0,
    val identityLost: Boolean = false,
    /** The pass itself failed; custody is unchanged or partly processed and may be retried. */
    val failed: Boolean = false,
)

private class ContactNotAuthorizedException : Exception("sender is not a published, unblocked contact")

/**
 * Shared Room/E2EE acceptance. All app effects of a new message run inside the engine's acceptance
 * transaction, so they commit or roll back together with the replay record. Every message needs a
 * published, verified, unblocked contact bound to the same relationship, checked in that transaction.
 *
 * Deferred ciphertext is held by the engine's own bounded custody. Call [reprocessDeferred] at
 * startup and after confirmed contact publication; it is safe to repeat.
 */
class InboundAcceptor(
    private val store: ChatStore,
    private val e2ee: ChatE2ee,
    private val codec: ChatCodec = createChatCodec(),
    private val nowMs: () -> Long = System::currentTimeMillis,
) : InboundAcceptance {

    private var identityLost = false

    /** Deferred admission; replaced only by tests to move state between open() and offer(). */
    internal var deferralOffer: (ByteArray, OpenResult) -> DeferredEnvelopes.Decision =
        { envelope, opened -> e2ee.deferredEnvelopes().offer(envelope, opened) }

    private val handler = AcceptanceHandler { _, message -> applyMessage(message) }

    @Synchronized
    override fun identityLost(): Boolean = try {
        isIdentityLost()
    } catch (_: Exception) {
        false // unreadable storage is transient; accept() then retains
    }

    @Synchronized
    override fun accept(envelope: ByteArray): InboundDisposition = try {
        if (isIdentityLost()) InboundDisposition.IdentityLost else receive(envelope)
    } catch (e: E2eeException) {
        if (e.category.isIdentityLoss()) lose() else retain()
    } catch (_: Exception) {
        retain()
    }

    @Synchronized
    fun reprocessDeferred(): DeferredReport = try {
        if (isIdentityLost()) {
            DeferredReport(identityLost = true)
        } else {
            // The engine removes a duplicate entry without calling the handler, so recover first.
            val results = if (acceptCustodyEntries()) e2ee.deferredEnvelopes().reprocess(handler) else null
            if (results == null || results.any { it.outcome == ReceiveOutcome.IDENTITY_UNAVAILABLE }) {
                lose()
                DeferredReport(identityLost = true)
            } else {
                DeferredReport(
                    accepted = results.count {
                        it.outcome == ReceiveOutcome.ACCEPTED || it.outcome == ReceiveOutcome.DUPLICATE
                    },
                    rejected = results.count { it.outcome == ReceiveOutcome.PERMANENT_REJECT },
                    retained = results.count {
                        it.outcome == ReceiveOutcome.TRANSIENT || it.outcome == ReceiveOutcome.PAIRING_DEFERRED
                    },
                )
            }
        }
    } catch (e: E2eeException) {
        if (e.category.isIdentityLoss()) {
            lose()
            DeferredReport(identityLost = true)
        } else {
            DeferredReport(failed = true)
        }
    } catch (_: Exception) {
        DeferredReport(failed = true)
    }

    /**
     * Runs every verifiable custody entry through the direct receive path before the engine may
     * release it. A committed but unreleased entry is a duplicate there, which re-arms its receipt
     * intent; a failure throws and leaves custody in place. Returns false on identity loss. Bounded
     * by the engine's deferral quota.
     */
    private fun acceptCustodyEntries(): Boolean {
        for (entry in e2ee.deferredEnvelopes().entries()) {
            val opened = e2ee.open(entry.envelopeBytes())
            val disposition = when (opened.status) {
                OpenResult.Status.VERIFIED -> acceptVerified(opened.verifiedMessage!!)
                OpenResult.Status.IDENTITY_UNAVAILABLE -> lose()
                // Classification and release of everything else belongs to the engine's reprocess.
                else -> null
            }
            if (disposition == InboundDisposition.IdentityLost) return false
        }
        return true
    }

    private fun receive(envelope: ByteArray, reclassify: Boolean = true): InboundDisposition {
        val opened = e2ee.open(envelope)
        return when (opened.status) {
            OpenResult.Status.VERIFIED -> acceptVerified(opened.verifiedMessage!!)
            OpenResult.Status.PAIRING_DEFERRED -> takeCustody(envelope, opened, reclassify)
            OpenResult.Status.PERMANENT_REJECT -> InboundDisposition.Release(AckReason.Rejected)
            OpenResult.Status.TRANSIENT -> retain()
            OpenResult.Status.IDENTITY_UNAVAILABLE -> lose()
        }
    }

    private fun acceptVerified(message: VerifiedMessage): InboundDisposition {
        val result = e2ee.acceptVerified(message, handler)
        return when (result.outcome) {
            ReceiveOutcome.ACCEPTED -> InboundDisposition.Release(AckReason.Committed)
            ReceiveOutcome.DUPLICATE -> recoverDuplicate(message)
            ReceiveOutcome.PERMANENT_REJECT -> InboundDisposition.Release(AckReason.Rejected)
            ReceiveOutcome.IDENTITY_UNAVAILABLE -> lose()
            ReceiveOutcome.TRANSIENT, ReceiveOutcome.PAIRING_DEFERRED ->
                if (result.failureCause is ContactNotAuthorizedException) unauthorized() else retain()
        }
    }

    /**
     * A refused admission is terminal and released as rejected. Because pairing may have completed
     * since open(), the envelope is classified once more first. Storage failures retain.
     */
    private fun takeCustody(envelope: ByteArray, opened: OpenResult, reclassify: Boolean): InboundDisposition {
        val decision = try {
            deferralOffer(envelope, opened)
        } catch (e: E2eeException) {
            if (e.category.isIdentityLoss()) return lose()
            return InboundDisposition.Retain(RetainReason.CustodyUnavailable)
        }
        return when (decision) {
            DeferredEnvelopes.Decision.STORED, DeferredEnvelopes.Decision.ALREADY_STORED ->
                InboundDisposition.Release(AckReason.DeferredCustody)
            DeferredEnvelopes.Decision.REJECTED_EXPIRED, DeferredEnvelopes.Decision.REJECTED_QUOTA,
            DeferredEnvelopes.Decision.NOT_DEFERRABLE,
            -> if (reclassify) {
                receive(envelope, reclassify = false)
            } else {
                InboundDisposition.Release(AckReason.Rejected)
            }
        }
    }

    /** Body of the acceptance transaction. Throwing rolls back the replay record and all app rows. */
    private fun applyMessage(message: VerifiedMessage) {
        val sender = message.senderIdentityId.toHex()
        val local = message.recipientIdentityId.toHex()
        val contact = authorizedContact(sender, message.relationshipId.toHex())
            ?: throw ContactNotAuthorizedException()
        val payload = message.payload()
        // Unsupported or invalid content has no app effect; the replay record is its disposition.
        val event = decode(payload) ?: return
        when (val content = event.content) {
            is ChatContent.Text -> applyText(local, contact, event, content, digest(payload))
            is ChatContent.Receipt -> applyReceipt(local, contact, content)
            is ChatContent.Profile -> applyProfile(contact, content)
        }
    }

    private fun authorizedContact(sender: String, relationshipId: String): ContactEntity? {
        val contacts = store.installationDao()
        return contacts.contactByActiveIdentity(sender)?.takeIf {
            !it.blocked && it.retiredAtMs == null && it.trust == Trust.Verified &&
                it.relationshipId == relationshipId &&
                contacts.conversation(it.conversationId)?.contactId == it.id
        }
    }

    private fun applyText(
        local: String,
        contact: ContactEntity,
        event: ChatEvent,
        content: ChatContent.Text,
        digest: String,
    ) {
        val sender = contact.identityOrThrow()
        val id = event.id.toString()
        val now = nowMs()
        val insertion = store.insertMessageIfAbsent(
            local,
            IncomingMessage(
                messageId = id, conversationId = contact.conversationId, senderIdentityId = sender,
                direction = Direction.Incoming, contentType = TEXT_TYPE, content = content.text,
                contentDigest = digest, replyToId = content.replyTo?.toString(),
                senderTimestampMs = epochMillis(event), evidence = Evidence.PeerAccepted, sendStatus = null,
                retryable = false, failureReason = null, acceptedAtMs = now, updatedAtMs = now,
            ),
        )
        when (insertion) {
            is MessageInsertion.Inserted -> {
                val dao = store.installationDao()
                val conversation = checkNotNull(dao.conversation(contact.conversationId))
                dao.updateConversation(
                    conversation.copy(
                        unreadCount = conversation.unreadCount + 1, lastMessageAtMs = now, updatedAtMs = now,
                    ),
                )
                armDeliveryReceipt(sender, id, contact.conversationId)
            }
            // Same logical message under a new envelope (e.g. resealed after repair).
            MessageInsertion.Duplicate -> armDeliveryReceipt(sender, id, contact.conversationId)
            // A deleted message stays deleted; conflicting content never replaces the original.
            is MessageInsertion.Tombstoned, is MessageInsertion.Conflict -> Unit
        }
    }

    /**
     * A receipt only affects an outgoing message addressed to the peer that sent the receipt.
     * Outgoing rows are keyed (recipient = peer, sender = local).
     */
    private fun applyReceipt(local: String, contact: ContactEntity, content: ChatContent.Receipt) {
        val messages = store.messageDao()
        val target = messages.message(contact.identityOrThrow(), local, content.forMessageId.toString()) ?: return
        if (target.direction != Direction.Outgoing || target.conversationId != contact.conversationId) return
        val evidence = when (content.kind) {
            ChatContent.Receipt.Kind.Delivered -> Evidence.PeerAccepted
            ChatContent.Receipt.Kind.Read -> Evidence.Read
        }
        val updated = store.recordEvidence(
            target.localOrder, evidence, maxOf(nowMs(), target.updatedAtMs),
            sendStatus = SendStatus.Settled, retryable = false,
        ) ?: return
        if (updated.failureReason != null) messages.updateMessage(updated.copy(failureReason = null))
    }

    private fun applyProfile(contact: ContactEntity, content: ChatContent.Profile) {
        val decision = decideProfile(
            contact.sharedNameRevision, contact.peerName, content.revision, content.displayName,
        )
        if (decision != ProfileDecision.Apply) return
        store.installationDao().updateContact(
            contact.copy(peerName = content.displayName, sharedNameRevision = content.revision, updatedAtMs = nowMs()),
        )
    }

    /**
     * The engine does not run the handler for a duplicate, so authorization is checked again here and
     * a lost delivery receipt is re-armed from the (digest-identical) payload and the dedup row.
     */
    private fun recoverDuplicate(message: VerifiedMessage): InboundDisposition = store.inTransaction {
        val sender = message.senderIdentityId.toHex()
        val local = message.recipientIdentityId.toHex()
        val contact = authorizedContact(sender, message.relationshipId.toHex())
        if (contact == null) {
            unauthorized()
        } else {
            val payload = message.payload()
            val event = decode(payload)
            if (event != null && event.content is ChatContent.Text) {
                val id = event.id.toString()
                val messages = store.messageDao()
                if (messages.tombstone(local, sender, id) == null &&
                    messages.dedup(local, sender, id)?.contentDigest == digest(payload)
                ) {
                    armDeliveryReceipt(sender, id, contact.conversationId)
                }
            }
            InboundDisposition.Release(AckReason.Duplicate)
        }
    }

    /**
     * One delivery intent per (peer the receipt goes to, message). A finished intent is re-armed at
     * most once per suppression window; pending, sending and terminal intents are left alone.
     */
    private fun armDeliveryReceipt(peer: String, messageId: String, conversationId: String) {
        val now = nowMs()
        val intent = store.recordReceiptIntentIfAbsent(
            store.newId(), peer, ReceiptKind.Delivered, messageId, conversationId, now,
        )
        val finished = intent.state == ReceiptState.Sent || intent.state == ReceiptState.Failed
        if (finished && now - intent.updatedAtMs >= RECEIPT_REARM_SUPPRESSION_MS) {
            store.outboxDao().updateReceiptIntent(
                intent.copy(
                    state = ReceiptState.Pending, attemptCount = 0, nextAttemptAtMs = null, lastError = null,
                    updatedAtMs = now,
                ),
            )
        }
    }

    private fun decode(payload: ByteArray): ChatEvent? = try {
        (codec.decode(payload, CODEC_LIMITS) as? CodecResult.Value)?.value
    } catch (_: RuntimeException) {
        null // a codec defect on hostile input must not become a redelivery loop
    }

    private fun isIdentityLost(): Boolean =
        identityLost || store.installation()?.identityStatus == IdentityStatus.Lost

    /** Latches the loss in memory first; the durable mark is best effort. */
    private fun lose(): InboundDisposition {
        identityLost = true
        try {
            store.inTransaction {
                val dao = store.installationDao()
                dao.installation()?.let {
                    dao.updateInstallation(it.copy(identityStatus = IdentityStatus.Lost, updatedAtMs = nowMs()))
                }
            }
        } catch (_: Exception) {
            // Still stopped for this process; after a restart the engine reports the loss again.
        }
        return InboundDisposition.IdentityLost
    }

    private fun ErrorCategory.isIdentityLoss() =
        this == ErrorCategory.IDENTITY_UNAVAILABLE || this == ErrorCategory.IDENTITY_NOT_INITIALIZED

    private fun retain(): InboundDisposition = InboundDisposition.Retain(RetainReason.Transient)

    private fun unauthorized(): InboundDisposition = InboundDisposition.Retain(RetainReason.ContactNotAuthorized)

    private fun ContactEntity.identityOrThrow(): String = checkNotNull(activeIdentityId)

    private fun digest(payload: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }

    /** Remote time is advisory and may be far outside the millisecond range; clamp instead of failing. */
    private fun epochMillis(event: ChatEvent): Long =
        event.createdAt.epochSecond.coerceIn(-MAX_EPOCH_SECONDS, MAX_EPOCH_SECONDS) * 1000 +
            event.createdAt.nano / 1_000_000

    companion object {
        const val RECEIPT_REARM_SUPPRESSION_MS: Long = 60_000

        private const val TEXT_TYPE = "text.v1"
        private const val MAX_EPOCH_SECONDS = Long.MAX_VALUE / 1000 - 1
        private val CODEC_LIMITS = CodecLimits(maxBytes = 262_144, maxDepth = 8)
    }
}
