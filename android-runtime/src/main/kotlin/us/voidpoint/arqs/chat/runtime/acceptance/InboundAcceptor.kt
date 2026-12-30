package us.voidpoint.arqs.chat.runtime.acceptance

import us.voidpoint.arqs.chat.core.inbound.AckReason
import us.voidpoint.arqs.chat.core.inbound.InboundAcceptance
import us.voidpoint.arqs.chat.core.inbound.InboundDisposition
import us.voidpoint.arqs.chat.core.inbound.PacketRoute
import us.voidpoint.arqs.chat.core.inbound.ProfileDecision
import us.voidpoint.arqs.chat.core.inbound.RetainReason
import us.voidpoint.arqs.chat.core.inbound.decideProfile
import us.voidpoint.arqs.chat.core.ports.ChatCodec
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import us.voidpoint.arqs.chat.core.outbound.FILE_CONTENT
import us.voidpoint.arqs.chat.core.ports.isFileFrame
import us.voidpoint.arqs.chat.files.AvatarFrame
import us.voidpoint.arqs.chat.files.FileFrame
import us.voidpoint.arqs.chat.files.FileNames
import us.voidpoint.arqs.chat.runtime.files.ChunkedTransfers
import us.voidpoint.arqs.chat.files.FileLimits
import us.voidpoint.arqs.chat.runtime.files.LocalFiles
import us.voidpoint.arqs.chat.runtime.groups.GroupCoordinator
import us.voidpoint.arqs.chat.runtime.files.StorageSpace
import us.voidpoint.arqs.chat.runtime.files.isNoSpace
import us.voidpoint.arqs.chat.runtime.lifecycle.LocalPictures
import us.voidpoint.arqs.chat.runtime.lifecycle.SHARED_AVATAR_MAX_INBOUND_BYTES
import us.voidpoint.arqs.chat.runtime.lifecycle.prepareSharedAvatar
import us.voidpoint.arqs.chat.core.wire.createChatCodec
import us.voidpoint.arqs.chat.runtime.contacts.isRouteDisabled
import us.voidpoint.arqs.chat.runtime.links.LinkCheck
import us.voidpoint.arqs.chat.runtime.links.LinkFixer
import us.voidpoint.arqs.chat.runtime.reactions.Reactions
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.Direction
import us.voidpoint.arqs.chat.runtime.storage.Evidence
import us.voidpoint.arqs.chat.runtime.storage.FileTransferEntity
import us.voidpoint.arqs.chat.runtime.storage.IdentityStatus
import us.voidpoint.arqs.chat.runtime.storage.IncomingMessage
import us.voidpoint.arqs.chat.runtime.storage.MessageInsertion
import us.voidpoint.arqs.chat.runtime.storage.QuarantineState
import us.voidpoint.arqs.chat.runtime.storage.ReceiptKind
import us.voidpoint.arqs.chat.runtime.storage.REPLY_REARM_SUPPRESSION_MS
import us.voidpoint.arqs.chat.runtime.storage.armReply
import us.voidpoint.arqs.chat.runtime.storage.RouteState
import us.voidpoint.arqs.chat.runtime.storage.SendStatus
import us.voidpoint.arqs.chat.runtime.storage.Trust
import us.voidpoint.arqs.e2ee.DeferredEnvelopes
import us.voidpoint.arqs.e2ee.E2eeConfig
import us.voidpoint.arqs.e2ee.E2eeException
import us.voidpoint.arqs.e2ee.ErrorCategory
import us.voidpoint.arqs.e2ee.OpenResult
import us.voidpoint.arqs.e2ee.ReceiveOutcome
import us.voidpoint.arqs.e2ee.VerifiedMessage
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/** The owner requires deferred ciphertext to outlive the seven-day packet TTL. */
val CHAT_E2EE_CONFIG: E2eeConfig = chatE2eeConfig(FileLimits.DEFAULT_MEMORY_PAYLOAD.toInt())

/** [maxPayloadBytes] is what this device may hold for one packet. */
fun chatE2eeConfig(maxPayloadBytes: Int): E2eeConfig = E2eeConfig.builder()
    .maxDeferralMillis(7L * 24 * 3600 * 1000).maxPayloadBytes(maxPayloadBytes).build()

/** Counts for one pass over deferral and held custody. */
data class DeferredReport(
    val accepted: Int = 0,
    val rejected: Int = 0,
    val retained: Int = 0,
    val identityLost: Boolean = false,
    /** The pass itself failed; custody is unchanged or partly processed and may be retried. */
    val failed: Boolean = false,
)

private class ContactNotAuthorizedException : Exception("sender is not a published, verified contact")
private class UnpublishedPeerException : Exception("the paired sender has no published contact yet")
private class RouteUnavailableException : Exception("contact route is missing or pending")
private open class PermanentRejectException : Exception("contact or route permanently refuses this packet")

/** From a verified, unblocked contact on a route since replaced: refused, and reported as a loss. */
private class ReplacedRouteException : PermanentRejectException()

private sealed interface Admission {
    data class Authorized(val contact: ContactEntity) : Admission
    data class Refused(val failure: Exception) : Admission
}

/**
 * Shared Room/E2EE acceptance. All app effects of a new message run inside the engine's acceptance
 * transaction, so they commit or roll back together with the replay record. Every message needs a
 * published, verified, unblocked contact bound to the same relationship, arriving on that contact's
 * active route, checked in that transaction. Blocked and retired contacts, relationships the user
 * disconnected and mismatched or unusable active routes are permanent rejects; a new packet refused
 * because its route was replaced is also recorded as a loss. An unverified
 * contact or an absent or pending route leaves the packet unaccepted and retained on the server.
 *
 * An authenticated packet of a paired peer with no published contact is taken into [HeldCustody] and
 * released from the server; beyond its bounds it is dropped and recorded as refused. A redelivery of
 * an already accepted packet is never held: it is released as a duplicate.
 *
 * Deferred ciphertext is held by the engine's own bounded custody, with loss metadata in
 * [DeferredLedger]; construct the engine with [CHAT_E2EE_CONFIG]. The engine keeps an entry only
 * while its invitation is pending or has been completed, so the residence of an uncompleted pairing
 * ends with its invitation. Call [reprocessDeferred] at startup and after confirmed contact or route
 * publication; it is safe to repeat.
 */
class InboundAcceptor(
    private val store: ChatStore,
    private val e2ee: ChatE2ee,
    /** The enrolled endpoint of this installation; packets addressed elsewhere are rejected. */
    private val ownEndpoint: UUID,
    private val codec: ChatCodec = createChatCodec(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** Where received files are kept; without it a file has no app effect. */
    private val files: LocalFiles? = null,
    private val storageSpace: StorageSpace = StorageSpace.Volume,
    private val limits: FileLimits = FileLimits(),
    /** Where received profile pictures are kept; without it they have no app effect. */
    private val pictures: LocalPictures? = null,
    /** A peer refused a file of ours. Called inside the acceptance transaction. */
    private val onFileRefused: (peer: String, messageId: UUID, reason: ChatContent.FileCancel.Reason) -> Unit =
        { _, _, _ -> },
    /** Events of chunked transfers; without it offers have no app effect. */
    private val transfers: ChunkedTransfers? = null,
    /** Group events; without it they have no app effect. */
    private val groups: GroupCoordinator? = null,
    /** Reactions; without it they have no app effect. */
    private val reactions: Reactions? = null,
    /** Checks of a new server link; without it they are refused. */
    private val fixes: LinkFixer? = null,
    /** Authenticated traffic of this relationship is durably accepted. Outside any transaction. */
    private val onPeerTraffic: (relationshipId: String) -> Unit = {},
) : InboundAcceptance {

    /** Recent refusal replies per peer, for their rate limit. */
    private val refusals = HashMap<String, ArrayDeque<Long>>()

    private var identityLost = false
    private val ledger = DeferredLedger(store, nowMs)
    private val held = HeldCustody(store, ledger, nowMs)

    /** Deferred admission; replaced only by tests to move state between open() and offer(). */
    internal var deferralOffer: (ByteArray, OpenResult) -> DeferredEnvelopes.Decision =
        { envelope, opened -> e2ee.deferredEnvelopes().offer(envelope, opened) }

    @Synchronized
    override fun identityLost(): Boolean = try {
        isIdentityLost()
    } catch (_: Exception) {
        false // unreadable storage is transient; accept() then retains
    }

    @Synchronized
    override fun accept(envelope: ByteArray, route: PacketRoute): InboundDisposition = try {
        when {
            isIdentityLost() -> InboundDisposition.IdentityLost
            route.to != ownEndpoint -> rejected()
            else -> receive(envelope, route).also { noteCustodyOutcome(envelope, it) }
        }
    } catch (e: E2eeException) {
        if (e.category.isIdentityLoss()) lose() else retain()
    } catch (_: Exception) {
        retain()
    }

    /**
     * Every entry is accepted here first, on its own, so one failure does not hide the others. The
     * engine then only classifies and releases custody: its handler never accepts, because it sees
     * no endpoints. A failure that leaves an entry's durable effects unknown postpones that release
     * for the whole pass, since the engine would drop a duplicate without recovering its receipt.
     */
    @Synchronized
    fun reprocessDeferred(): DeferredReport {
        val engine = reprocessEngineCustody()
        if (engine.identityLost) return engine
        val app = reprocessHeld()
        return DeferredReport(
            accepted = engine.accepted + app.accepted,
            rejected = engine.rejected + app.rejected,
            retained = engine.retained + app.retained,
            identityLost = app.identityLost,
            failed = engine.failed || app.failed,
        )
    }

    private fun reprocessHeld(): DeferredReport {
        var accepted = 0
        var rejected = 0
        var retained = 0
        var failed = false
        try {
            if (isIdentityLost()) return DeferredReport(identityLost = true)
            held.expire()
            for (digest in held.digests()) {
                try {
                    val entry = held.load(digest) ?: continue
                    if (held.isAccepted(digest)) {
                        held.release(digest)
                        accepted++
                        continue
                    }
                    val opened = e2ee.open(entry.envelope)
                    val disposition = when (opened.status) {
                        OpenResult.Status.VERIFIED ->
                            acceptVerified(opened.verifiedMessage!!, entry.route, digest, hold = null)
                        OpenResult.Status.IDENTITY_UNAVAILABLE -> lose()
                        // For instance a relationship revoked while the envelope was held.
                        OpenResult.Status.PERMANENT_REJECT -> rejected()
                        else -> retain()
                    }
                    when {
                        disposition == InboundDisposition.IdentityLost -> return DeferredReport(identityLost = true)
                        disposition == rejected() -> {
                            held.drop(digest, QuarantineState.Rejected)
                            rejected++
                        }
                        disposition is InboundDisposition.Release -> accepted++
                        else -> retained++
                    }
                } catch (e: E2eeException) {
                    if (e.category.isIdentityLoss()) throw e
                    failed = true
                    retained++
                } catch (_: Exception) {
                    failed = true
                    retained++
                }
            }
        } catch (e: E2eeException) {
            if (e.category.isIdentityLoss()) {
                lose()
                return DeferredReport(identityLost = true)
            }
            failed = true
        } catch (_: Exception) {
            failed = true
        }
        return DeferredReport(accepted = accepted, rejected = rejected, retained = retained, failed = failed)
    }

    private fun reprocessEngineCustody(): DeferredReport {
        var accepted = 0
        var refused = emptySet<String>()
        try {
            if (isIdentityLost()) return DeferredReport(identityLost = true)
            val entries = e2ee.deferredEnvelopes().entries()
            reconcileQuietly(entries)
            var failures = 0
            for (entry in entries) {
                try {
                    val digest = entry.digest.toHex()
                    val opened = e2ee.open(entry.envelopeBytes())
                    val disposition = when (opened.status) {
                        OpenResult.Status.VERIFIED ->
                            acceptVerified(opened.verifiedMessage!!, ledger.route(digest), digest, hold = null)
                        OpenResult.Status.IDENTITY_UNAVAILABLE -> lose()
                        // Classification and release of everything else belongs to the engine.
                        else -> null
                    }
                    if (disposition == InboundDisposition.IdentityLost) return DeferredReport(identityLost = true)
                    if (disposition == rejected()) {
                        refused = refused + digest
                        ledger.refused(digest)
                    } else if (disposition is InboundDisposition.Release) {
                        accepted++
                    }
                } catch (e: E2eeException) {
                    if (e.category.isIdentityLoss()) throw e
                    failures++
                } catch (_: Exception) {
                    failures++
                }
            }
            if (failures > 0) {
                reconcileQuietly()
                return DeferredReport(
                    accepted = accepted, rejected = refused.size,
                    retained = entries.size - accepted - refused.size, failed = true,
                )
            }
            val results = e2ee.deferredEnvelopes().reprocess { _, _ -> throw ContactNotAuthorizedException() }
            if (results.any { it.outcome == ReceiveOutcome.IDENTITY_UNAVAILABLE }) {
                lose()
                return DeferredReport(identityLost = true)
            }
            var done = 0
            var dropped = 0
            var retained = 0
            for (result in results) {
                val digest = result.digest.toHex()
                when (result.outcome) {
                    ReceiveOutcome.ACCEPTED, ReceiveOutcome.DUPLICATE -> {
                        done++
                        settle(digest)
                    }
                    ReceiveOutcome.PERMANENT_REJECT -> {
                        dropped++
                        ledger.refused(digest)
                    }
                    else -> if (digest in refused) dropped++ else retained++
                }
            }
            reconcileQuietly()
            return DeferredReport(accepted = done, rejected = dropped, retained = retained)
        } catch (e: E2eeException) {
            if (e.category.isIdentityLoss()) {
                lose()
                return DeferredReport(identityLost = true)
            }
            return DeferredReport(accepted = accepted, rejected = refused.size, failed = true)
        } catch (_: Exception) {
            return DeferredReport(accepted = accepted, rejected = refused.size, failed = true)
        }
    }

    /**
     * Deferred and held custody, and losses not yet acknowledged. Applies both deadlines first; if
     * the engine is unavailable the last recorded state is returned. Throws only if the ledger or
     * held custody is unreadable.
     */
    @Synchronized
    fun deferredStatus(): DeferredStatus {
        reconcileQuietly()
        try {
            held.expire()
        } catch (_: Exception) {
            // Expired entries stay counted as pending until a later pass records them.
        }
        val status = ledger.status()
        return status.alsoPending(held.digests().count { !held.isAccepted(it) })
    }

    /** Clears the losses that were shown, named by [DeferredStatus.mark]. Later ones stay reported. */
    fun acknowledgeDeferredLosses(through: Long = Long.MAX_VALUE) {
        ledger.acknowledgeLosses(through)
    }

    /** Metadata upkeep must not stop a pass or a status query; the next successful one catches up. */
    private fun reconcileQuietly(entries: List<DeferredEnvelopes.Entry>? = null) {
        try {
            val held = entries ?: e2ee.deferredEnvelopes().entries()
            ledger.reconcile(held.map { it.digest.toHex() })
        } catch (_: Exception) {
            // Losses are reported late rather than not at all.
        }
    }

    private fun receive(envelope: ByteArray, route: PacketRoute, reclassify: Boolean = true): InboundDisposition {
        val opened = e2ee.open(envelope)
        return when (opened.status) {
            OpenResult.Status.VERIFIED -> {
                val message = opened.verifiedMessage!!
                acceptVerified(message, route, hex(envelope)) {
                    hold(envelope, route, message.relationshipId.toHex())
                }.also { if (it == rejected()) fixes?.packetRefused(route.from, message.senderIdentityId.toHex()) }
            }
            OpenResult.Status.PAIRING_DEFERRED -> takeCustody(envelope, route, opened, reclassify)
            // The engine refuses custody here, before admission is attempted: LIMIT_EXCEEDED for a full
            // quota; UNKNOWN_PEER for an unusable clock, an expired entry or an ended invitation.
            OpenResult.Status.PERMANENT_REJECT -> when (opened.category) {
                ErrorCategory.LIMIT_EXCEEDED, ErrorCategory.UNKNOWN_PEER -> refuseCustody(envelope)
                else -> rejected().also { fixes?.packetRefused(route.from, sender = null) }
            }
            OpenResult.Status.TRANSIENT -> retain()
            OpenResult.Status.IDENTITY_UNAVAILABLE -> lose()
        }
    }

    /** A check of a new link is a matter between the two apps: no message, and never held for later. */
    private fun acceptLinkCheck(message: VerifiedMessage, route: PacketRoute?, digest: String): InboundDisposition {
        val check = LinkCheck.decode(message.payload())
        if (fixes == null || check == null || route == null) return rejected()
        val result = e2ee.acceptVerified(message) { _, verified ->
            if (!fixes.receive(check, verified.senderIdentityId.toHex(), verified.relationshipId.toHex(), route)) {
                throw PermanentRejectException()
            }
            held.accepted(digest)
        }
        return when (result.outcome) {
            ReceiveOutcome.ACCEPTED, ReceiveOutcome.DUPLICATE -> {
                settle(digest)
                InboundDisposition.Release(
                    if (result.outcome == ReceiveOutcome.ACCEPTED) AckReason.Committed else AckReason.Duplicate,
                )
            }
            ReceiveOutcome.PERMANENT_REJECT -> rejected()
            ReceiveOutcome.IDENTITY_UNAVAILABLE -> lose()
            ReceiveOutcome.TRANSIENT, ReceiveOutcome.PAIRING_DEFERRED ->
                if (result.failureCause is PermanentRejectException) rejected() else retain()
        }
    }

    /** [hold] takes app custody for an unpublished peer; null when the bytes are already in custody. */
    private fun acceptVerified(
        message: VerifiedMessage,
        route: PacketRoute?,
        digest: String,
        hold: (() -> InboundDisposition)?,
    ): InboundDisposition {
        if (LinkCheck.marks(message.payload())) return acceptLinkCheck(message, route, digest)
        // A transfer frame is never kept: from a sender that may not send it now, it is dropped and
        // the receiver asks again for what it lacks.
        val frame = FileFrame.decodeTransfer(message.payload())
        if (frame != null && admit(
                message.senderIdentityId.toHex(), message.relationshipId.toHex(), route,
            ) !is Admission.Authorized
        ) return rejected()
        val result = e2ee.acceptVerified(message) { _, verified ->
            if (frame == null) applyMessage(verified, route)
            held.accepted(digest)
        }
        if (result.outcome == ReceiveOutcome.ACCEPTED || result.outcome == ReceiveOutcome.DUPLICATE) {
            // After the commit and before the acknowledgement, so an interrupted step is repeated by
            // the redelivery. Every one of these is safe to apply twice.
            try {
                applyTransfer(message, frame, route)
            } catch (_: Exception) {
                return retain()
            }
        }
        // Durably accepted now or earlier, so it can no longer be lost, whatever recovery decides.
        if (result.outcome == ReceiveOutcome.ACCEPTED || result.outcome == ReceiveOutcome.DUPLICATE) {
            settle(digest)
            try {
                // Before the server acknowledgement, so an interrupted call is repeated.
                onPeerTraffic(message.relationshipId.toHex())
            } catch (_: Exception) {
                // Only the success notice waits; the next message of this peer reports it.
            }
        }
        return when (result.outcome) {
            ReceiveOutcome.ACCEPTED -> InboundDisposition.Release(AckReason.Committed)
            ReceiveOutcome.DUPLICATE -> recoverDuplicate(message, route, inCustody = hold == null)
            ReceiveOutcome.PERMANENT_REJECT -> rejected()
            ReceiveOutcome.IDENTITY_UNAVAILABLE -> lose()
            ReceiveOutcome.TRANSIENT, ReceiveOutcome.PAIRING_DEFERRED ->
                if (result.failureCause is ReplacedRouteException) {
                    // Released only once the loss is durable. No replay record was committed.
                    recorded(rejected()) { ledger.refused(digest) }
                } else {
                    refusal(result.failureCause, hold)
                }
        }
    }

    private fun refusal(failure: Throwable?, hold: (() -> InboundDisposition)?): InboundDisposition = when (failure) {
        is PermanentRejectException -> rejected()
        // Left on the server these would fill the front of the only queue and hide everyone's new
        // messages, so they are held here, within bounds, and tried again later.
        is UnpublishedPeerException, is ContactNotAuthorizedException ->
            hold?.invoke() ?: InboundDisposition.Retain(RetainReason.ContactNotAuthorized)
        is RouteUnavailableException -> hold?.invoke() ?: InboundDisposition.Retain(RetainReason.RouteUnavailable)
        else -> retain()
    }

    /** Releases the server copy only once it is held or its refusal is recorded. */
    private fun hold(envelope: ByteArray, route: PacketRoute, relationshipId: String): InboundDisposition = try {
        if (held.add(hex(envelope), envelope, route, relationshipId)) {
            InboundDisposition.Release(AckReason.DeferredCustody)
        } else {
            refuseCustody(envelope)
        }
    } catch (_: Exception) {
        InboundDisposition.Retain(RetainReason.CustodyUnavailable)
    }

    /**
     * A refused admission is terminal and released as rejected. Because pairing may have completed
     * since open(), the envelope is classified once more first. Storage failures retain.
     */
    private fun takeCustody(
        envelope: ByteArray,
        route: PacketRoute,
        opened: OpenResult,
        reclassify: Boolean,
    ): InboundDisposition {
        val decision = try {
            deferralOffer(envelope, opened)
        } catch (e: E2eeException) {
            if (e.category.isIdentityLoss()) return lose()
            return InboundDisposition.Retain(RetainReason.CustodyUnavailable)
        }
        return when (decision) {
            DeferredEnvelopes.Decision.STORED, DeferredEnvelopes.Decision.ALREADY_STORED ->
                // Release the server copy only once a later loss can be reported.
                recorded(InboundDisposition.Release(AckReason.DeferredCustody)) {
                    ledger.held(hex(envelope), route)
                }
            DeferredEnvelopes.Decision.REJECTED_EXPIRED, DeferredEnvelopes.Decision.REJECTED_QUOTA,
            DeferredEnvelopes.Decision.NOT_DEFERRABLE,
            -> if (reclassify) receive(envelope, route, reclassify = false) else refuseCustody(envelope)
        }
    }

    private fun refuseCustody(envelope: ByteArray): InboundDisposition =
        recorded(rejected()) { ledger.refused(hex(envelope)) }

    /** A full ledger may only hold stale rows, so a failed write is retried once after reconciling. */
    private fun recorded(disposition: InboundDisposition, record: () -> Unit): InboundDisposition = try {
        try {
            record()
        } catch (_: Exception) {
            reconcileQuietly()
            record()
        }
        disposition
    } catch (_: Exception) {
        InboundDisposition.Retain(RetainReason.CustodyUnavailable)
    }

    /** A redelivery may refuse an envelope that is also in custody. Best effort: metadata only. */
    private fun noteCustodyOutcome(envelope: ByteArray, disposition: InboundDisposition) {
        if (disposition != rejected()) return
        try {
            ledger.refusedIfHeld(hex(envelope))
        } catch (_: Exception) {
            // The entry is then reported as expired instead.
        }
    }

    private fun settle(digest: String) {
        try {
            ledger.consumed(digest)
        } catch (_: Exception) {
            // Marked again when the engine releases the entry.
        }
        try {
            // Almost every envelope was never held; two empty transactions are then not worth their cost.
            if (!held.holds(digest)) return
            // Acceptance marks a held row itself; this covers a duplicate. Marked before removal.
            store.inTransaction { held.accepted(digest) }
            held.release(digest)
        } catch (_: Exception) {
            // Removed by the next held pass.
        }
    }

    /** Body of the acceptance transaction. Throwing rolls back the replay record and all app rows. */
    private fun applyMessage(message: VerifiedMessage, route: PacketRoute?) {
        val sender = message.senderIdentityId.toHex()
        val local = message.recipientIdentityId.toHex()
        val contact = when (val admission = admit(sender, message.relationshipId.toHex(), route)) {
            is Admission.Authorized -> admission.contact
            is Admission.Refused -> throw admission.failure
        }
        val payload = message.payload()
        if (isFileFrame(payload)) {
            val avatar = FileFrame.decodeAvatar(payload)
            if (avatar != null) {
                applyAvatar(contact, avatar)
                return
            }
            applyFile(local, contact, message.relationshipId.toHex(), payload)
            return
        }
        // Unsupported or invalid content has no app effect; the replay record is its disposition.
        val event = decode(payload) ?: return
        when (val content = event.content) {
            is ChatContent.Text -> applyText(local, contact, event, content, hex(payload))
            is ChatContent.Receipt -> applyReceipt(local, contact, content)
            is ChatContent.Profile -> applyProfile(learnFeatures(contact, content.features), content)
            is ChatContent.Features -> learnFeatures(contact, content.features)
            is ChatContent.FileCancel -> onFileRefused(sender, content.transferId, content.reason)
            is ChatContent.FileOffer -> if (content.group != null) {
                groups?.receive(local, sender, event, payload, hex(payload))
            } else {
                applyOffer(local, contact, message.relationshipId.toHex(), event, content, hex(payload))
            }
            is ChatContent.FileAccept, is ChatContent.FileFlow -> Unit
            is ChatContent.GroupInvite, is ChatContent.GroupVote, is ChatContent.GroupEnd,
            is ChatContent.GroupControlAck, is ChatContent.GroupText, is ChatContent.GroupReceipt,
            -> groups?.receive(local, sender, event, payload, hex(payload))
            is ChatContent.Reaction -> reactions?.receive(local, contact, content)
        }
    }

    private fun applyTransfer(message: VerifiedMessage, frame: ByteArray?, route: PacketRoute?) {
        val transfers = transfers ?: return
        val context = message.relationshipId.toHex()
        if (frame != null) return transfers.frame(context, frame)
        if (isFileFrame(message.payload())) return
        val content = decode(message.payload())?.content ?: return
        if (content !is ChatContent.FileOffer && content !is ChatContent.FileAccept && content !is ChatContent.FileCancel &&
            content !is ChatContent.FileFlow
        ) return
        if (admit(message.senderIdentityId.toHex(), context, route) !is Admission.Authorized) return
        when (content) {
            is ChatContent.FileOffer -> transfers.offered(context, content.transferId, content.size, content.group?.groupId)
            is ChatContent.FileAccept -> transfers.accepted(context, content.transferId, content.maxFrame)
            is ChatContent.FileCancel -> transfers.cancelled(context, content.transferId)
            is ChatContent.FileFlow -> transfers.flow(context, content.transferId, content.seq, content.state)
            else -> Unit
        }
    }

    /** The history entry of an offered file, committed with the offer's acceptance. */
    private fun applyOffer(
        local: String, contact: ContactEntity, relationshipId: String, event: ChatEvent,
        offer: ChatContent.FileOffer, digest: String,
    ) {
        val sender = contact.identityOrThrow()
        val id = offer.transferId.toString()
        val messages = store.messageDao()
        if (messages.tombstone(local, sender, id) != null || messages.dedup(local, sender, id) != null) return
        // Cancelled before it arrived, or too many to hold: no entry that could never be used.
        if (transfers != null && (transfers.offerSettled(relationshipId, offer.transferId) ||
                !transfers.roomForOffer(relationshipId))
        ) return
        if (store.heldForAnother(sender, id, digest)) return
        val name = FileNames.sanitize(offer.name)
        val now = nowMs()
        val insertion = store.insertMessageIfAbsent(
            local,
            IncomingMessage(
                messageId = id, conversationId = contact.conversationId, senderIdentityId = sender,
                direction = Direction.Incoming, contentType = FILE_CONTENT, content = name,
                contentDigest = digest, replyToId = null, senderTimestampMs = epochMillis(event),
                evidence = Evidence.PeerAccepted, sendStatus = null, retryable = false, failureReason = null,
                acceptedAtMs = now, updatedAtMs = now,
            ),
        )
        check(insertion is MessageInsertion.Inserted)
        countUnread(contact, now)
        store.fileDao().save(
            FileTransferEntity(
                local, sender, id, contact.conversationId, relationshipId, name, FileNames.mediaType(offer.mediaType),
                offer.size, "", null, null, now,
            ),
        )
    }

    private fun admit(sender: String, relationshipId: String, route: PacketRoute?): Admission {
        val dao = store.installationDao()
        val contact = dao.contactByActiveIdentity(sender)
        if (contact == null) {
            val barred = barred(sender, relationshipId)
            return Admission.Refused(if (barred) PermanentRejectException() else UnpublishedPeerException())
        }
        if (contact.blocked || contact.retiredAtMs != null) return Admission.Refused(PermanentRejectException())
        if (contact.trust != Trust.Verified) return Admission.Refused(ContactNotAuthorizedException())
        // A newer pairing of a known contact, not yet published.
        if (contact.relationshipId != relationshipId) return Admission.Refused(UnpublishedPeerException())
        if (dao.conversation(contact.conversationId)?.contactId != contact.id) {
            return Admission.Refused(ContactNotAuthorizedException())
        }
        val failure = routeFailure(contact, route) ?: return Admission.Authorized(contact)
        // The peer may use a new link just before this side has made it active. Such a packet waits on the server.
        if (failure !is RouteUnavailableException && route != null && fixes?.expects(contact.id, route) == true) {
            return Admission.Refused(RouteUnavailableException())
        }
        return Admission.Refused(failure)
    }

    /**
     * A contact without an active identity: blocked under any relationship, or retired under this
     * one (a later re-pairing has a new relationship and waits for publication). No DAO query finds
     * such rows by identity, so this reads the shared database directly.
     */
    private fun barred(sender: String, relationshipId: String): Boolean = store.supportDatabase().query(
        "SELECT 1 FROM contact WHERE identityId = ? AND " +
            "(blocked = 1 OR (retiredAtMs IS NOT NULL AND relationshipId = ?)) LIMIT 1",
        arrayOf<Any>(sender, relationshipId),
    ).use { it.moveToFirst() }

    /** Null if [route] is the contact's active route. A null [route] is unknown and never matches. */
    private fun routeFailure(contact: ContactEntity, route: PacketRoute?): Exception? {
        val dao = store.transportDao()
        val active = dao.activeRoute(contact.id)
            // Without an active row, only the user's own disable is final. Retired rows alone also
            // occur while a new relationship of this contact awaits its route.
            ?: return if (contact.relationshipId?.let { store.isRouteDisabled(contact.id, it) } == true) {
                PermanentRejectException()
            } else {
                RouteUnavailableException()
            }
        return when (active.status) {
            RouteState.Missing, RouteState.Pending -> RouteUnavailableException()
            RouteState.Disconnected, RouteState.CleanupPending, RouteState.Revoked, RouteState.Unrevocable ->
                PermanentRejectException()
            // What still arrives over an unlisted link was sent by the peer it names; only sending pauses.
            RouteState.Active, RouteState.Unavailable -> when {
                route == null -> RouteUnavailableException()
                active.remoteEndpoint != route.from.toString() ||
                    active.localEndpoint != route.to.toString() ->
                    if (hadRoute(contact.id, route)) ReplacedRouteException() else PermanentRejectException()
                else -> null
            }
        }
    }

    /** Whether an earlier, no longer active route of this contact had exactly these endpoints. */
    private fun hadRoute(contactId: String, route: PacketRoute): Boolean = store.supportDatabase().query(
        "SELECT 1 FROM route WHERE contactId = ? AND activeKey IS NULL AND remoteEndpoint = ? " +
            "AND localEndpoint = ? LIMIT 1",
        arrayOf<Any>(contactId, route.from.toString(), route.to.toString()),
    ).use { it.moveToFirst() }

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
                countUnread(contact, now)
                armDeliveryReceipt(sender, id, contact.conversationId)
            }
            // Same logical message under a new envelope (e.g. resealed after repair).
            MessageInsertion.Duplicate -> armDeliveryReceipt(sender, id, contact.conversationId)
            // A deleted message stays deleted; conflicting content never replaces the original.
            is MessageInsertion.Tombstoned, is MessageInsertion.Conflict, MessageInsertion.Reserved -> Unit
        }
    }

    private fun countUnread(contact: ContactEntity, now: Long) {
        val dao = store.installationDao()
        val conversation = checkNotNull(dao.conversation(contact.conversationId))
        dao.updateConversation(
            conversation.copy(
                unreadCount = conversation.unreadCount + 1, lastMessageAtMs = now, updatedAtMs = now,
            ),
        )
    }

    /**
     * A single-packet file. Deduplication is decided first, so a duplicate never counts against
     * space or quota. A file that cannot be kept is a final answer: a failed history row, a cancel
     * reply and no delivery receipt. Only a row refused earlier is ever filled by a later copy.
     */
    private fun applyFile(local: String, contact: ContactEntity, relationshipId: String, payload: ByteArray) {
        val files = files ?: return
        val file = FileFrame.decode(payload) ?: return
        val sender = contact.identityOrThrow()
        val id = file.transferId.toString()
        val digest = hex(payload)
        val messages = store.messageDao()
        if (messages.tombstone(local, sender, id) != null) return
        val existing = messages.dedup(local, sender, id)
        // Conflicting content never replaces the original.
        if (existing != null && existing.contentDigest != digest) return
        if (existing == null && store.heldForAnother(sender, id, digest)) return
        if (existing != null && store.fileDao().file(local, sender, id)?.refusal == null) {
            armDeliveryReceipt(sender, id, contact.conversationId)
            return
        }
        var localName: String? = null
        var refusal = refusalFor(local, sender, file.content.size.toLong())
        if (refusal == null) {
            try {
                localName = files.write(file.content)
            } catch (e: IOException) {
                if (!e.isNoSpace()) throw e // transient: the transaction rolls back and the packet stays
                refusal = ReceiptKind.RefusedNoSpace
            }
        }
        val now = nowMs()
        if (existing == null) {
            val insertion = store.insertMessageIfAbsent(
                local,
                IncomingMessage(
                    messageId = id, conversationId = contact.conversationId, senderIdentityId = sender,
                    direction = Direction.Incoming, contentType = FILE_CONTENT, content = file.name,
                    contentDigest = digest, replyToId = null,
                    senderTimestampMs = epochMillis(file.createdAt), evidence = Evidence.PeerAccepted,
                    sendStatus = null, retryable = false, failureReason = refusal?.name,
                    acceptedAtMs = now, updatedAtMs = now,
                ),
            )
            check(insertion is MessageInsertion.Inserted)
            countUnread(contact, now)
        } else if (refusal == null) {
            messages.message(local, sender, id)?.let {
                messages.updateMessage(it.copy(failureReason = null, updatedAtMs = now))
            }
        }
        store.fileDao().save(
            FileTransferEntity(
                local, sender, id, contact.conversationId, relationshipId, file.name, file.mediaType,
                file.content.size.toLong(), file.sha256, localName, refusal?.name, now,
            ),
        )
        if (refusal == null) {
            armDeliveryReceipt(sender, id, contact.conversationId)
        } else {
            armRefusal(refusal, sender, id, contact.conversationId)
        }
    }

    /**
     * A contact's own picture. It only ever fills the received picture, never the user's choice. The
     * bytes are untrusted and are decoded and re-encoded here; anything unusable has no effect.
     */
    private fun applyAvatar(contact: ContactEntity, avatar: AvatarFrame) {
        val pictures = pictures ?: return
        if (avatar.revision <= contact.receivedAvatarRevision) return
        var ref: String? = null
        if (avatar.content.isNotEmpty()) {
            if (avatar.content.size > SHARED_AVATAR_MAX_INBOUND_BYTES) return
            val picture = prepareSharedAvatar(avatar.content, SHARED_AVATAR_MAX_INBOUND_BYTES) ?: return
            ref = try {
                pictures.writeReceived(picture)
            } catch (_: IOException) {
                return // only presentation is lost; a full disk must not hold up the packet
            }
        }
        store.installationDao().updateContact(
            contact.copy(receivedAvatarRef = ref, receivedAvatarRevision = avatar.revision),
        )
    }

    private fun refusalFor(local: String, sender: String, size: Long): ReceiptKind? {
        val dao = store.fileDao()
        return when {
            size > storageSpace.availableForFiles(checkNotNull(files).directory) -> ReceiptKind.RefusedNoSpace
            dao.storedFrom(local, sender) + size > FileLimits.AUTO_ACCEPT_BYTES_PER_CONTACT ||
                dao.storedIncoming(local) + size > FileLimits.AUTO_ACCEPT_BYTES_TOTAL -> ReceiptKind.RefusedQuota
            else -> null
        }
    }

    /** A cancel reply, at most [FileLimits.REFUSALS_PER_MINUTE] a minute to one peer. */
    private fun armRefusal(kind: ReceiptKind, peer: String, messageId: String, conversationId: String) {
        val now = nowMs()
        val times = refusals.getOrPut(peer) { ArrayDeque() }
        while (times.isNotEmpty() && times.first() <= now - MINUTE_MS) times.removeFirst()
        if (times.size >= FileLimits.REFUSALS_PER_MINUTE) return
        times.addLast(now)
        armReply(kind, peer, messageId, conversationId)
    }

    /**
     * Features are kept from any authenticated profile, whatever happens to its name. Returns the
     * contact as it is now.
     */
    private fun learnFeatures(contact: ContactEntity, features: List<String>): ContactEntity {
        if (features.isEmpty()) return contact
        val joined = features.distinct().sorted().joinToString(",")
        if (contact.features == joined) return contact
        return contact.copy(features = joined).also(store.installationDao()::updateContact)
    }

    /**
     * A receipt only affects an outgoing message addressed to the peer that sent the receipt.
     * Outgoing rows are keyed (recipient = peer, sender = local).
     */
    private fun applyReceipt(local: String, contact: ContactEntity, content: ChatContent.Receipt) {
        val messages = store.messageDao()
        val target = messages.message(contact.identityOrThrow(), local, content.forMessageId.toString()) ?: return
        if (target.direction != Direction.Outgoing || target.conversationId != contact.conversationId) return
        // A file in several packets is neither delivered nor read before all of it has arrived.
        val relationship = contact.relationshipId
        if (relationship != null && transfers?.holdReceipt(
                relationship, content.forMessageId, content.kind == ChatContent.Receipt.Kind.Read,
            ) == true
        ) return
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
            // updatedAtMs guards route and relationship binding; a shared name changes neither.
            contact.copy(peerName = content.displayName, sharedNameRevision = content.revision),
        )
    }

    /**
     * The engine does not run the handler for a duplicate, so authorization is checked again here and
     * a lost delivery receipt is re-armed from the (digest-identical) payload and the dedup row.
     */
    private fun recoverDuplicate(
        message: VerifiedMessage,
        route: PacketRoute?,
        inCustody: Boolean,
    ): InboundDisposition =
        store.inTransaction {
            val sender = message.senderIdentityId.toHex()
            val local = message.recipientIdentityId.toHex()
            val admission = admit(sender, message.relationshipId.toHex(), route)
            if (admission !is Admission.Authorized) {
                val failure = (admission as Admission.Refused).failure
                // Already accepted, so nothing can be lost: no custody and no loss record. Nothing
                // may be written from a nested transaction here and then acknowledged.
                // Kept on the server it would block the queue only to repeat a receipt.
                if (failure !is PermanentRejectException && !inCustody) {
                    InboundDisposition.Release(AckReason.Duplicate)
                } else {
                    refusal(failure, hold = null)
                }
            } else {
                val contact = admission.contact
                val payload = message.payload()
                val file = if (isFileFrame(payload)) FileFrame.decode(payload) else null
                val event = if (file == null) decode(payload) else null
                if (file != null) {
                    val id = file.transferId.toString()
                    val messages = store.messageDao()
                    if (messages.tombstone(local, sender, id) == null &&
                        messages.dedup(local, sender, id)?.contentDigest == hex(payload)
                    ) {
                        val refused = store.fileDao().file(local, sender, id)?.refusal
                        if (refused == null) {
                            armDeliveryReceipt(sender, id, contact.conversationId)
                        } else {
                            armRefusal(ReceiptKind.valueOf(refused), sender, id, contact.conversationId)
                        }
                    }
                } else if (event != null && event.content !is ChatContent.Text) {
                    // Only group events are remembered there; anything else is unknown to it.
                    groups?.duplicate(local, sender, event, hex(payload))
                } else if (event != null) {
                    val id = event.id.toString()
                    val messages = store.messageDao()
                    if (messages.tombstone(local, sender, id) == null &&
                        messages.dedup(local, sender, id)?.contentDigest == hex(payload)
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
    private fun armDeliveryReceipt(peer: String, messageId: String, conversationId: String) =
        armReply(ReceiptKind.Delivered, peer, messageId, conversationId)

    private fun armReply(kind: ReceiptKind, peer: String, messageId: String, conversationId: String) =
        store.armReply(kind, peer, messageId, conversationId, nowMs())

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

    /** IDENTITY_NOT_INITIALIZED is not loss: nothing may have been set up yet, so it only retains. */
    private fun ErrorCategory.isIdentityLoss() = this == ErrorCategory.IDENTITY_UNAVAILABLE

    private fun retain(): InboundDisposition = InboundDisposition.Retain(RetainReason.Transient)

    private fun rejected(): InboundDisposition = InboundDisposition.Release(AckReason.Rejected)

    private fun ContactEntity.identityOrThrow(): String = checkNotNull(activeIdentityId)

    private fun hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Remote time is advisory and may be far outside the millisecond range; clamp instead of failing. */
    private fun epochMillis(event: ChatEvent): Long = epochMillis(event.createdAt)

    private fun epochMillis(time: Instant): Long =
        time.epochSecond.coerceIn(-MAX_EPOCH_SECONDS, MAX_EPOCH_SECONDS) * 1000 + time.nano / 1_000_000

    companion object {
        const val RECEIPT_REARM_SUPPRESSION_MS: Long = 60_000

        private const val TEXT_TYPE = "text.v1"
        private const val MINUTE_MS = 60_000L
        private const val MAX_EPOCH_SECONDS = Long.MAX_VALUE / 1000 - 1
        private val CODEC_LIMITS = CodecLimits(maxBytes = 262_144, maxDepth = 8)
    }
}
