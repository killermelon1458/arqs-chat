package us.voidpoint.arqs.chat.core.outbound

import us.voidpoint.arqs.chat.core.limits.SendShare
import us.voidpoint.arqs.chat.core.limits.ServerLimits
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ChatError
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.Evidence
import us.voidpoint.arqs.chat.contract.MessageId
import us.voidpoint.arqs.chat.contract.NextAction
import us.voidpoint.arqs.chat.contract.OperationId
import us.voidpoint.arqs.chat.contract.SendStatus
import us.voidpoint.arqs.chat.contract.SendText
import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import us.voidpoint.arqs.chat.core.ports.ChatCodec
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.ChatEvent
import us.voidpoint.arqs.chat.core.ports.CodecError
import us.voidpoint.arqs.chat.core.ports.CodecLimits
import us.voidpoint.arqs.chat.core.ports.CodecResult
import us.voidpoint.arqs.chat.core.ports.SubmissionReceipt
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import us.voidpoint.arqs.chat.core.ports.isFileFrame
import java.security.MessageDigest
import java.time.Instant

private const val MINUTE_MS = 60_000L
private const val DELIVERED = "delivered"
private const val EXHAUSTED = "retries-exhausted"
private const val INTERNAL_ERROR = "internal-error"
/** Prefix of the terminal reason of a file its recipient refused. */
private const val REFUSED = "refused:"
/** Terminal reason of an item whose stored bytes are gone. */
private const val LOST = "stored-bytes-missing"
private const val HELD = "held"
/** Terminal reason of an item that a later decision made unwanted. */
private const val ENDED = "no-longer-wanted"
/** The least time between two submissions of the same packet. */
private const val REPEAT_GAP_MS = 5_000L

/** How many earlier texts one pass sends ahead of a later one. */
private const val MAX_EARLIER = 32

private val RUNNABLE = setOf(OutboundState.Pending, OutboundState.Waiting, OutboundState.Sending)

/** Outbox key prefix of a group control event that waits for the peer's acknowledgement. */
const val GROUP_EVENT_KEY = "group:"

/** The most that one sign of life from a peer has repeated; the next one takes up the rest. */
private const val MAX_RESENDS_AT_ONCE = 200
/** Outbox key prefix of a group control acknowledgement. */
const val GROUP_ACK_KEY = "groupack:"
private const val ACK_REPEAT_MS = 60_000L
/** Failures that end with the contact's situation, so the same event may be tried again. */
private val PATH_FAILURES = setOf(
    ErrorCode.Blocked, ErrorCode.RouteUnavailable, ErrorCode.VerificationRequired, ErrorCode.ReplacementRequired,
).map { it.name }

/**
 * Durable outbound workflow. Admission, evidence merge and triggers are blocking store calls;
 * [drain] and [retry] submit to the transport. Use one instance per database: it serializes
 * submissions, and the persisted reservation made before each one covers process death. It does
 * not schedule itself.
 */
class OutboundEngine(
    private val store: OutboundStore,
    private val transport: TransportPort,
    private val sealer: OutboundSealer,
    private val codec: ChatCodec,
    private val clock: () -> Long,
    private val policy: OutboundPolicy = OutboundPolicy(),
    private val random: Random = Random.Default,
    /** What the own profile advertises. */
    private val features: List<String> = emptyList(),
    private val serverLimits: () -> ServerLimits = { ServerLimits() },
    private val filesInFlight: Int = 4,
) {
    /** Shared with the chunked transfer service. */
    val fileShare = SendShare(serverLimits, clock)

    fun slowDown() = fileShare.slowDown()

    /** Files that went as one packet and were refused for its size, for the owner to send in pieces. */
    val refusedForSize = java.util.concurrent.ConcurrentLinkedQueue<UUID>()

    private val sending = Mutex()
    private val limits = CodecLimits(policy.maxPayloadBytes, 4)

    /** [counted] says that this attempt was charged to the automatic retry budget. */
    private class Reservation(val packet: CarrierPacket, val number: Int, val manual: Boolean, val counted: Boolean)

    private sealed interface Step {
        data object Done : Step
        data object Limited : Step
        class Seal(val path: OutboundPath, val origin: PacketOrigin = PacketOrigin.Initial) : Step
        class Submit(val reservation: Reservation) : Step
    }

    /** Commits history, outbox state and pinned binding before reporting the message as queued. */
    fun send(action: SendText): Admission<MessageId> = store.transaction {
        val path = when (val found = store.path(action.conversation.value)) {
            is PathResult.Ready -> found.path
            is PathResult.Unavailable ->
                found.queueOn ?: return@transaction rejected(found.code, NextAction.RestoreRoute)
        }
        if (action.text.isBlank()) return@transaction rejected(ErrorCode.Invalid)
        val id = action.requestId
        val content = ChatContent.Text(action.text, action.replyTo?.value)
        val existing = store.message(path.recipient, id)
        if (existing != null) {
            val same = existing.conversationId == action.conversation.value &&
                existing.text == action.text && existing.replyTo == content.replyTo
            return@transaction if (same) Admission.Accepted(MessageId(id)) else rejected(ErrorCode.Invalid)
        }
        if (store.isDeleted(path.recipient, id)) return@transaction rejected(ErrorCode.Invalid)
        val now = clock()
        val bytes = when (val encoded = codec.encode(ChatEvent(id, Instant.ofEpochMilli(now), content), limits)) {
            is CodecResult.Value -> encoded.value
            is CodecResult.Rejected -> return@transaction rejected(
                if (encoded.error == CodecError.Oversize) ErrorCode.Oversize else ErrorCode.Invalid,
            )
        }
        store.insertMessage(
            OutboundMessage(
                id, action.conversation.value, path.recipient, action.text, content.replyTo, sha256Hex(bytes),
                Evidence.Queued, SendStatus.Queued, false, null, now, now,
            ),
        )
        store.insertItem(newItem(OutboundKind.Message, action.conversation.value, path, id.toString(), bytes, now))
        Admission.Accepted(MessageId(id))
    }

    /**
     * Admits a single-packet file: [payload] is its complete encoded frame, fixed from here on, and
     * [name] the history text. The caller bounds its size and records the file in the same
     * transaction. At most [filesInFlight] unreceipted files per contact are admitted.
     */
    fun sendFile(conversationId: UUID, id: UUID, name: String, payload: ByteArray): Admission<MessageId> =
        store.transaction {
            val path = when (val found = store.path(conversationId)) {
                is PathResult.Ready -> found.path
                is PathResult.Unavailable -> return@transaction rejected(found.code, NextAction.RestoreRoute)
            }
            if (!isFileFrame(payload)) return@transaction rejected(ErrorCode.Invalid)
            val existing = store.message(path.recipient, id)
            if (existing != null) {
                val same = existing.conversationId == conversationId && existing.contentType == FILE_CONTENT &&
                    existing.text == name
                return@transaction if (same) Admission.Accepted(MessageId(id)) else rejected(ErrorCode.Invalid)
            }
            if (store.isDeleted(path.recipient, id)) return@transaction rejected(ErrorCode.Invalid)
            val unreceipted = store.items(path.recipient, OutboundKind.Message).count {
                it.state != OutboundState.Terminal && it.state != OutboundState.Failed && isFile(it)
            }
            if (unreceipted >= filesInFlight) return@transaction rejected(ErrorCode.RateLimited, NextAction.Retry)
            val now = clock()
            store.insertMessage(
                OutboundMessage(
                    id, conversationId, path.recipient, name, null, sha256Hex(payload), Evidence.Queued,
                    SendStatus.Queued, false, null, now, now, FILE_CONTENT,
                ),
            )
            store.insertItem(newItem(OutboundKind.Message, conversationId, path, id.toString(), payload, now))
            Admission.Accepted(MessageId(id))
        }

    /**
     * Queues a transfer control event. While one with the same [subject] is unfinished, asking again
     * adds nothing.
     */
    fun control(conversationId: UUID, subject: String, content: ChatContent): Admission<Unit> = store.transaction {
        val path = when (val found = store.path(conversationId)) {
            is PathResult.Ready -> found.path
            is PathResult.Unavailable -> return@transaction rejected(found.code, NextAction.RestoreRoute)
        }
        val queued = store.items(path.recipient, OutboundKind.Control).filter { it.key.substringBeforeLast('#') == subject }
        if (queued.any { it.state != OutboundState.Terminal && it.state != OutboundState.Failed && pinned(it, path) }) {
            return@transaction Admission.Accepted(Unit)
        }
        val now = clock()
        val bytes = (codec.encode(ChatEvent(UUID.randomUUID(), Instant.ofEpochMilli(now), content), limits) as? CodecResult.Value)
            ?.value ?: return@transaction rejected(ErrorCode.Invalid)
        store.insertItem(
            newItem(OutboundKind.Control, conversationId, path, "$subject#${queued.size}-$now", bytes, now),
        )
        Admission.Accepted(Unit)
    }

    /**
     * Gives one group event, whose bytes the caller keeps, to the outbox once. Repeating it changes
     * nothing unless the contact's binding changed or the send failed for a reason that has passed.
     * [repeat] sends it again, as an acknowledgement is when the peer asks again.
     */
    suspend fun queueEvent(conversationId: UUID, key: String, payload: ByteArray, repeat: Boolean = false): Admission<Unit> =
        sending.withLock {
            var resend: Pair<String, OutboundPath>? = null
            val result: Admission<Unit> = store.transaction {
                val path = when (val found = store.path(conversationId)) {
                    is PathResult.Ready -> found.path
                    is PathResult.Unavailable -> return@transaction rejected(found.code, NextAction.RestoreRoute)
                }
                val now = clock()
                val current = store.itemByKey(path.recipient, OutboundKind.Control, key)
                if (current == null) {
                    store.insertItem(newItem(OutboundKind.Control, conversationId, path, key, payload, now))
                } else if (current.payload != null) {
                    val last = store.packets(current.id).lastOrNull()?.lastSubmittedAtMs
                    val again = repeat && current.state !in RUNNABLE && (last == null || now - last >= ACK_REPEAT_MS)
                    val recovered = current.state == OutboundState.Failed && current.lastError in PATH_FAILURES
                    if (!pinned(current, path) || again || recovered) resend = current.id to path
                }
                Admission.Accepted(Unit)
            }
            resend?.let { (id, path) -> requeue(id, path, PacketOrigin.Rearm) }
            result
        }

    /**
     * Queues change number [seq] of what [subject] names; the one before it, if it still waits, is not
     * sent any more. Like a text it is held while the link is missing, and it goes over a new link to
     * the same person. Repeating it adds nothing. Safe inside the caller's transaction.
     */
    fun queueLatest(conversationId: UUID, subject: String, seq: Long, payload: ByteArray): Admission<Unit> =
        store.transaction {
            val path = when (val found = store.path(conversationId)) {
                is PathResult.Ready -> found.path
                is PathResult.Unavailable ->
                    found.queueOn ?: return@transaction rejected(
                        found.code, if (found.permanent) NextAction.RestoreRoute else NextAction.Retry,
                    )
            }
            val now = clock()
            if (store.itemByKey(path.recipient, OutboundKind.Control, "$subject#$seq") == null) {
                // Each change ends its predecessor, so at most one waits.
                store.itemByKey(path.recipient, OutboundKind.Control, "$subject#${seq - 1}")?.let {
                    if (it.state != OutboundState.Terminal) finish(it, "superseded", now)
                }
                store.insertItem(newItem(OutboundKind.Control, conversationId, path, "$subject#$seq", payload, now))
            }
            Admission.Accepted(Unit)
        }

    /** Ends the delivery of a group event: it was acknowledged, or nothing waits for it any more. */
    fun settleEvent(recipient: String, key: String, reason: String) = store.transaction {
        val item = store.itemByKey(recipient, OutboundKind.Control, key) ?: return@transaction
        if (item.state != OutboundState.Terminal) finish(item, reason, clock())
    }

    /**
     * Gives one recipient's copy of a group message, which the caller has recorded, its outbox item.
     * While the link is missing it is held for the same link. Repeating it adds nothing. Safe inside
     * the caller's admission transaction.
     */
    fun queueCopy(conversationId: UUID, messageId: UUID, payload: ByteArray): Admission<Unit> = store.transaction {
        val path = when (val found = store.path(conversationId)) {
            is PathResult.Ready -> found.path
            is PathResult.Unavailable ->
                found.queueOn ?: return@transaction rejected(
                    found.code, if (found.permanent) NextAction.RestoreRoute else NextAction.Retry,
                )
        }
        val key = messageId.toString()
        if (store.itemByKey(path.recipient, OutboundKind.Message, key) == null) {
            store.insertItem(newItem(OutboundKind.Message, conversationId, path, key, payload, clock()))
        }
        Admission.Accepted(Unit)
    }

    /**
     * Ends automatic work for one copy without saying it failed to arrive: its recipient left, or
     * this user did. What is already with the server may still arrive.
     */
    fun endCopy(recipient: String, messageId: UUID) = store.transaction {
        val item = store.itemByKey(recipient, OutboundKind.Message, messageId.toString()) ?: return@transaction
        if (item.state != OutboundState.Terminal) finish(item, "ended", clock())
    }

    /**
     * Records the history entry of a file that travels in frames of its own, not through the outbox.
     * The caller records the file in the same transaction.
     */
    fun openTransfer(conversationId: UUID, id: UUID, name: String, sha256: String): Admission<MessageId> = store.transaction {
        val path = when (val found = store.path(conversationId)) {
            is PathResult.Ready -> found.path
            is PathResult.Unavailable -> return@transaction rejected(found.code, NextAction.RestoreRoute)
        }
        if (store.message(path.recipient, id) != null || store.isDeleted(path.recipient, id)) {
            return@transaction rejected(ErrorCode.Invalid)
        }
        val now = clock()
        store.insertMessage(
            OutboundMessage(
                id, conversationId, path.recipient, name, null, sha256, Evidence.Queued, SendStatus.Sending,
                false, null, now, now, FILE_CONTENT,
            ),
        )
        Admission.Accepted(MessageId(id))
    }

    /** The current path of a conversation, for frames sent outside the outbox. Null when it has none. */
    fun transferPath(conversationId: UUID): OutboundPath? =
        store.transaction { (store.path(conversationId) as? PathResult.Ready)?.path }

    /** The carrier packet of one transfer frame: a new packet ID, repeated exactly if the caller retries it. */
    fun framePacket(path: OutboundPath, envelope: ByteArray, ttlSeconds: Int = 86_400): CarrierPacket =
        PacketRequest.packet(
            OutboundPacket(
                itemId = "", number = 1, packetId = UUID.randomUUID(), envelope = envelope,
                request = PacketRequest.encode(path.from, path.to, ttlSeconds), origin = PacketOrigin.Initial,
                requestedTtlSeconds = ttlSeconds, createdAtMs = clock(),
            ),
        )

    /** Takes one place in the file share of the send budget; false when it is used up. */
    fun chargeFileSend(): Boolean = fileShare.take()

    /** As [chargeFileSend] for a device with no pieces to send, so only small packets can follow. */
    fun chargeFileControl(): Boolean = fileShare.take(serverLimits().sendsPerWindow / 10)

    /** Gives back a place taken for something that turned out not to be sent. */
    fun refundFileSend() = fileShare.refund()

    /**
     * The network changed: work waiting out a connection failure is due now. An attempt whose outcome
     * is unknown keeps a short gap; the server knows the packet by its ID, so repeating it is safe.
     */
    fun retryNow() = store.transaction {
        val now = clock()
        for (id in store.runnable(Long.MAX_VALUE, 500)) {
            val item = store.item(id) ?: continue
            if (item.state == OutboundState.Pending) {
                // Waited for an earlier text, which is due now as well.
                if ((item.nextAttemptAtMs ?: 0) > now) store.updateItem(item.copy(nextAttemptAtMs = minOf(now, item.createdAtMs)))
                continue
            }
            val unknown = item.lastError == TransportFailure.Uncertain.name
            if (item.state != OutboundState.Waiting || !unknown && item.lastError != TransportFailure.Temporary.name) continue
            // Due as of when it was written, so that it goes ahead of what was written after it.
            val due = if (unknown) maxOf(now, item.updatedAtMs + REPEAT_GAP_MS) else minOf(now, item.createdAtMs)
            if ((item.nextAttemptAtMs ?: due) > due) store.updateItem(item.copy(nextAttemptAtMs = due))
            // The packet keeps its own time, which would otherwise put the item back to waiting.
            val packet = store.packets(id).lastOrNull() ?: continue
            if ((packet.nextRetryAtMs ?: due) > due) store.updatePacket(packet.copy(nextRetryAtMs = due))
        }
    }

    /**
     * The recipient refused a file. Automatic work stops and the file is kept; only a manual retry
     * sends it again, sealed anew under a new packet ID. Safe inside the acceptance transaction.
     */
    fun refuseFile(sender: String, messageId: UUID, reason: ChatContent.FileCancel.Reason): Boolean =
        store.transaction {
            val message = store.message(sender, messageId) ?: return@transaction false
            val item = store.itemByKey(sender, OutboundKind.Message, messageId.toString())
                ?: return@transaction false
            if (message.contentType != FILE_CONTENT || item.state == OutboundState.Terminal || delivered(message)) {
                return@transaction false
            }
            val failure = REFUSED + reason.wire
            val now = clock()
            val updated = item.copy(
                state = OutboundState.Failed, nextAttemptAtMs = null, lastError = failure,
                terminalReason = failure, updatedAtMs = now,
            )
            store.updateItem(updated)
            mark(updated, SendStatus.Failed, failure)
            true
        }

    /**
     * Marks an unreceipted file Failed once its binding can no longer carry it, without waiting
     * for it to fall due: after block, disconnect, removal or replacement.
     */
    fun failStaleFile(recipient: String, messageId: UUID) = store.transaction {
        val item = store.itemByKey(recipient, OutboundKind.Message, messageId.toString()) ?: return@transaction
        if (item.state == OutboundState.Terminal || item.state == OutboundState.Failed) return@transaction
        val reason = when (val found = store.path(item.conversationId)) {
            is PathResult.Ready -> ErrorCode.RouteUnavailable.takeIf { !sameTrust(item, found.path) }
            is PathResult.Unavailable -> found.code.takeIf { found.permanent }
        } ?: return@transaction
        stop(item, reason.name, clock())
    }

    /**
     * Queues the latest own display name for one contact; older revisions are superseded. Safe to
     * repeat: a queued revision gets a new packet, and with it a new retry budget, only when the
     * contact's route binding is newer than the one stored with the item. A failed or exhausted
     * send of the same revision on the same route stays as it is.
     */
    suspend fun queueProfile(conversationId: UUID, revision: Long, displayName: String?): Admission<Unit> =
        sending.withLock {
            var resend: Pair<String, OutboundPath>? = null
            val result: Admission<Unit> = store.transaction {
                val path = when (val found = store.path(conversationId)) {
                    is PathResult.Ready -> found.path
                    is PathResult.Unavailable -> return@transaction rejected(found.code, NextAction.RestoreRoute)
                }
                val profiles = store.items(path.recipient, OutboundKind.Profile)
                if (profiles.any { it.key.toLong() > revision }) return@transaction rejected(ErrorCode.Invalid)
                val now = clock()
                profiles.filter { it.key.toLong() < revision }.forEach {
                    finish(it, "superseded", now)
                }
                val current = profiles.find { it.key.toLong() == revision }
                if (current == null) {
                    // Without a name, the features travel alone; no placeholder is invented.
                    val content = when {
                        displayName != null -> ChatContent.Profile(revision, displayName, features)
                        features.isNotEmpty() -> ChatContent.Features(features)
                        else -> return@transaction rejected(ErrorCode.Invalid)
                    }
                    val event = ChatEvent(UUID.randomUUID(), Instant.ofEpochMilli(now), content)
                    val bytes = (codec.encode(event, limits) as? CodecResult.Value)?.value
                        ?: return@transaction rejected(ErrorCode.Invalid)
                    store.insertItem(
                        newItem(OutboundKind.Profile, conversationId, path, revision.toString(), bytes, now),
                    )
                } else if (!pinned(current, path)) {
                    moveTo(current, conversationId)
                    resend = current.id to path
                }
                Admission.Accepted(Unit)
            }
            resend?.let { (id, path) -> requeue(id, path, PacketOrigin.Rearm) }
            result
        }

    /**
     * Queues the latest own picture for one contact, like [queueProfile]: older revisions are
     * superseded and repeating is safe. [payload] is built only when a new item is needed; null
     * from it queues nothing.
     */
    suspend fun queueAvatar(conversationId: UUID, revision: Long, payload: () -> ByteArray?): Admission<Unit> =
        sending.withLock {
            var resend: Pair<String, OutboundPath>? = null
            val result: Admission<Unit> = store.transaction {
                val path = when (val found = store.path(conversationId)) {
                    is PathResult.Ready -> found.path
                    is PathResult.Unavailable -> return@transaction rejected(found.code, NextAction.RestoreRoute)
                }
                val queued = store.items(path.recipient, OutboundKind.Avatar)
                if (queued.any { it.key.toLong() > revision }) return@transaction rejected(ErrorCode.Invalid)
                val now = clock()
                queued.filter { it.key.toLong() < revision }.forEach { finish(it, "superseded", now) }
                val current = queued.find { it.key.toLong() == revision }
                if (current == null) {
                    val bytes = payload() ?: return@transaction rejected(ErrorCode.Invalid)
                    store.insertItem(
                        newItem(OutboundKind.Avatar, conversationId, path, revision.toString(), bytes, now),
                    )
                } else if (!pinned(current, path)) {
                    moveTo(current, conversationId)
                    resend = current.id to path
                }
                Admission.Accepted(Unit)
            }
            resend?.let { (id, path) -> requeue(id, path, PacketOrigin.Rearm) }
            result
        }

    /**
     * Hands pending receipt intents to the outbox, then submits what is due. An intent or item whose
     * processing throws is postponed and does not stop the others.
     */
    suspend fun drain(limit: Int = 32) {
        require(limit > 0)
        sending.withLock {
            handOffReceipts(limit)
            for (id in store.transaction { store.runnable(clock(), limit) }) {
                isolated({ clock().let { store.postpone(id, it, it + policy.unavailableDeferMs) } }) { if (sendEarlier(id)) process(id) }
            }
        }
    }

    /**
     * Explicit user retry. An unresolved, unexpired packet is repeated exactly; after server expiry
     * or a repaired binding a new packet carries the same logical event.
     */
    suspend fun retry(conversationId: UUID, messageId: UUID): Admission<OperationId> = sending.withLock {
        var itemId = ""
        var path: OutboundPath? = null
        var newPacket = false
        var exact = false
        var reseal = false
        val refusal: Admission.Rejected? = store.transaction {
            val ready = when (val found = store.path(conversationId)) {
                is PathResult.Ready -> found.path
                is PathResult.Unavailable -> return@transaction rejected(found.code, NextAction.RestoreRoute)
            }
            val message = store.message(ready.recipient, messageId)
            val item = store.itemByKey(ready.recipient, OutboundKind.Message, messageId.toString())
            if (message == null || message.conversationId != conversationId || delivered(message) ||
                item == null || item.state == OutboundState.Terminal || item.payload == null
            ) {
                return@transaction rejected(ErrorCode.Invalid)
            }
            val now = clock()
            val packet = store.packets(item.id).lastOrNull()
            itemId = item.id
            path = ready
            // Repeating a refused envelope would only be a replay duplicate, delivering nothing.
            // A lost envelope is sealed again from the payload.
            reseal = item.terminalReason?.startsWith(REFUSED) == true || packet?.envelope?.isEmpty() == true
            newPacket = packet != null && (reseal || !pinned(item, ready) || expired(packet, now))
            exact = packet != null && !newPacket && packet.lastSubmittedAtMs != null
            if (!exact && !newPacket) {
                val repinned = pin(item, ready).copy(
                    state = OutboundState.Pending, nextAttemptAtMs = now, lastError = null, updatedAtMs = now,
                )
                store.updateItem(repinned)
                packet?.let { store.updatePacket(it.copy(nextRetryAtMs = null, terminal = false)) }
                mark(repinned, SendStatus.Queued, null)
            }
            null
        }
        if (refusal != null) return@withLock refusal
        if (newPacket && !requeue(
                itemId, checkNotNull(path), PacketOrigin.Manual, reseal,
                // A refused file stays refused until a new packet exists.
                onSealFailure = { permanent ->
                    if (!reseal) store.item(itemId)?.let { sealFailed(it, permanent) }
                },
            )
        ) {
            val stopped = store.transaction { store.item(itemId)?.state == OutboundState.Failed }
            return@withLock rejected(if (stopped) ErrorCode.TerminalSend else ErrorCode.Temporary, NextAction.Retry)
        }
        // What was written before it still goes first; it then follows by itself.
        if (!sendEarlier(itemId)) return@withLock Admission.Accepted(OperationId(UUID.randomUUID()))
        if (process(itemId, manual = exact) == Step.Limited && exact) {
            return@withLock rejected(ErrorCode.RateLimited, NextAction.Retry)
        }
        Admission.Accepted(OperationId(UUID.randomUUID()))
    }

    /**
     * True for a message in server custody that was never confirmed and that nothing will deliver any
     * more: its packet expired, or it was sealed or addressed for a link that has been replaced.
     */
    fun unconfirmed(conversationId: UUID, messageId: UUID): Boolean = store.transaction {
        val path = (store.path(conversationId) as? PathResult.Ready)?.path ?: return@transaction false
        val message = store.message(path.recipient, messageId) ?: return@transaction false
        val item = store.itemByKey(path.recipient, OutboundKind.Message, messageId.toString())
            ?: return@transaction false
        if (message.conversationId != conversationId || delivered(message) || item.state != OutboundState.Sent ||
            item.payload == null
        ) {
            return@transaction false
        }
        val packet = store.packets(item.id).lastOrNull() ?: return@transaction false
        !pinned(item, path) || expired(packet, clock())
    }

    /** User-controlled end of delivery. History stays. */
    fun abandon(recipient: String, messageId: UUID): Boolean = store.transaction {
        val message = store.message(recipient, messageId)
        val item = store.itemByKey(recipient, OutboundKind.Message, messageId.toString())
        if (item == null || item.state == OutboundState.Terminal || (message != null && delivered(message))) {
            return@transaction false
        }
        val now = clock()
        finish(item, if (message == null) "deleted" else "abandoned", now)
        message?.let {
            store.updateMessage(
                it.copy(status = SendStatus.Failed, retryable = false, failure = "abandoned", updatedAtMs = now),
            )
        }
        true
    }

    /**
     * Merges a receipt that the caller has authenticated as coming from [sender]. Safe inside the
     * caller's acceptance transaction. Unknown, deleted or wrong-peer targets have no effect.
     */
    fun onDeliveryReceipt(sender: String, messageId: UUID, read: Boolean): Boolean = store.transaction {
        val message = store.message(sender, messageId) ?: return@transaction false
        val now = clock()
        val evidence = maxOf(message.evidence, if (read) Evidence.Read else Evidence.PeerAccepted)
        store.updateMessage(
            message.copy(
                evidence = evidence, status = SendStatus.Settled, retryable = false, failure = null,
                updatedAtMs = maxOf(message.updatedAtMs, now),
            ),
        )
        store.itemByKey(sender, OutboundKind.Message, messageId.toString())?.let {
            if (it.state != OutboundState.Terminal) finish(it, DELIVERED, now)
        }
        true
    }

    /**
     * Call for each newly authenticated (not duplicate) event from [sender]. Queues the limited
     * automatic resubmissions of unconfirmed messages: post-expiry once the persisted server expiry
     * has passed, and otherwise one early resend per message, recorded by its packet's origin. Both
     * kinds share one count and spacing. Returns the number queued; [drain] submits them.
     */
    fun onPeerCommunication(sender: String, relationshipId: String): Int = store.transaction {
        val now = clock()
        var queued = 0
        val candidates = store.resendable(
            sender, relationshipId, policy.maxPostExpiry, now - policy.postExpirySpacingMs, MAX_RESENDS_AT_ONCE,
        )
        for (id in candidates) {
            val item = store.item(id) ?: continue
            val packets = store.packets(item.id)
            val packet = packets.lastOrNull() ?: continue
            if (packet.envelope.isEmpty()) continue
            val expiry = packet.serverExpiresAtMs
            val origin = if (expiry != null && now > expiry) {
                PacketOrigin.PostExpiry
            } else {
                val submitted = packet.lastSubmittedAtMs ?: continue
                if (now - submitted < policy.earlyResendMinAgeMs) continue
                if (packets.any { it.origin == PacketOrigin.Early }) continue
                PacketOrigin.Early
            }
            if (store.dispatch(item) != Dispatch.Send) continue
            val path = (store.path(item.conversationId) as? PathResult.Ready)?.path ?: continue
            if (path.recipient != sender || !sameTrust(item, path)) continue
            if (item.kind == OutboundKind.Message) {
                val message = store.message(sender, UUID.fromString(item.key)) ?: continue
                if (delivered(message)) continue
            }
            // The same sealed bytes under a new packet ID: the recipient deduplicates them.
            store.insertPacket(newPacket(item.id, packet.number + 1, path, packet.envelope, origin, now))
            val updated = pin(item, path).copy(
                state = OutboundState.Pending, nextAttemptAtMs = now, updatedAtMs = now,
                postExpiryCount = item.postExpiryCount + 1, lastPostExpiryAtMs = now,
            )
            store.updateItem(updated)
            mark(updated, SendStatus.Queued, null)
            queued++
        }
        queued
    }

    private fun handOffReceipts(limit: Int) {
        val requests = store.transaction { store.pendingReceipts(clock(), limit) }
        for (request in requests) {
            isolated({
                store.setReceipt(
                    request.id, ReceiptProgress.Pending, clock() + policy.unavailableDeferMs, INTERNAL_ERROR,
                )
            }) { handOff(request) }
        }
    }

    private inline fun isolated(crossinline onFailure: () -> Unit, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            store.transaction { onFailure() }
        }
    }

    /** An intent becomes Sending only in the transaction that makes its item or packet durable. */
    private fun handOff(request: ReceiptRequest) {
        var rearm: Pair<String, OutboundPath>? = null
        var reseal = false
        store.transaction {
            val now = clock()
            // A duplicate delivery can arm a read receipt again after the user turned them off.
            if (request.intent == ReplyIntent.Read && !store.sendsReadReceipts()) {
                store.setReceipt(request.id, ReceiptProgress.Failed, null, "disabled")
                return@transaction
            }
            val path = when (val found = store.path(request.conversationId)) {
                is PathResult.Ready -> found.path
                is PathResult.Unavailable -> {
                    if (found.permanent) {
                        store.setReceipt(request.id, ReceiptProgress.Failed, null, found.code.name)
                    } else {
                        store.setReceipt(request.id, ReceiptProgress.Pending, now + policy.unavailableDeferMs, found.code.name)
                    }
                    return@transaction
                }
            }
            if (path.recipient != request.recipient) {
                store.setReceipt(request.id, ReceiptProgress.Failed, null, ErrorCode.PairingMismatch.name)
                return@transaction
            }
            val key = receiptKey(request.intent, request.targetMessageId)
            val item = store.itemByKey(request.recipient, OutboundKind.Receipt, key)
            if (item == null) {
                val target = request.targetMessageId
                val group = request.groupId
                val content = when (request.intent) {
                    ReplyIntent.Delivered -> if (group != null) {
                        ChatContent.GroupReceipt(group, target, ChatContent.Receipt.Kind.Delivered)
                    } else {
                        ChatContent.Receipt(target, ChatContent.Receipt.Kind.Delivered)
                    }
                    ReplyIntent.Read -> if (group != null) {
                        ChatContent.GroupReceipt(group, target, ChatContent.Receipt.Kind.Read)
                    } else {
                        ChatContent.Receipt(target, ChatContent.Receipt.Kind.Read)
                    }
                    ReplyIntent.RefusedNoSpace ->
                        ChatContent.FileCancel(target, ChatContent.FileCancel.Reason.NoSpace)
                    ReplyIntent.RefusedQuota -> ChatContent.FileCancel(target, ChatContent.FileCancel.Reason.Quota)
                }
                val event = ChatEvent(UUID.randomUUID(), Instant.ofEpochMilli(request.createdAtMs), content)
                val bytes = (codec.encode(event, limits) as? CodecResult.Value)?.value
                if (bytes == null) {
                    store.setReceipt(request.id, ReceiptProgress.Failed, null, ErrorCode.Invalid.name)
                    return@transaction
                }
                store.insertItem(newItem(OutboundKind.Receipt, request.conversationId, path, key, bytes, now))
                store.setReceipt(request.id, ReceiptProgress.Sending, null, null)
            } else if (item.state in RUNNABLE) {
                store.setReceipt(request.id, ReceiptProgress.Sending, null, null)
            } else {
                // A duplicate re-receive re-armed the intent. Suppress rapid repeats.
                val last = store.packets(item.id).lastOrNull()?.lastSubmittedAtMs
                // The peer drops a repeated envelope as a replay, so a refusal is sealed again.
                reseal = request.intent == ReplyIntent.RefusedNoSpace || request.intent == ReplyIntent.RefusedQuota
                val interval = if (reseal) policy.earlyResendMinAgeMs else policy.receiptRearmIntervalMs
                if (last != null && now - last < interval) {
                    store.setReceipt(request.id, ReceiptProgress.Pending, last + interval, null)
                } else {
                    rearm = item.id to path
                }
            }
        }
        rearm?.let { (id, path) ->
            requeue(
                id, path, PacketOrigin.Rearm, reseal,
                onSealFailure = { permanent ->
                    if (permanent) {
                        store.setReceipt(request.id, ReceiptProgress.Failed, null, ErrorCode.TerminalSend.name)
                    } else {
                        store.setReceipt(
                            request.id, ReceiptProgress.Pending, clock() + policy.unavailableDeferMs,
                            ErrorCode.KeyUnavailable.name,
                        )
                    }
                },
                onInstalled = { store.setReceipt(request.id, ReceiptProgress.Sending, null, null) },
            )
        }
    }

    /**
     * Gives an item its next packet. The previous envelope is reused while the relationship is
     * unchanged; otherwise the same protected bytes are sealed again.
     */
    private fun requeue(
        itemId: String,
        path: OutboundPath,
        origin: PacketOrigin,
        reseal: Boolean = false,
        onSealFailure: (permanent: Boolean) -> Unit = { permanent ->
            store.item(itemId)?.let { sealFailed(it, permanent) }
        },
        onInstalled: () -> Unit = {},
    ): Boolean {
        var reuse: ByteArray? = null
        var payload: ByteArray? = null
        var failed = false
        val count = store.transaction {
            val item = store.item(itemId) ?: return@transaction null
            failed = item.state == OutboundState.Failed
            val packets = store.packets(itemId)
            if (!reseal && item.relationshipId == path.relationshipId) reuse = packets.lastOrNull()?.envelope?.takeIf { it.isNotEmpty() }
            payload = item.payload
            packets.size
        } ?: return false
        val envelope = reuse ?: when (val sealed = sealer.seal(path.relationshipId, payload ?: return false)) {
            is SealResult.Sealed -> sealed.envelope
            SealResult.Transient, SealResult.Permanent -> {
                store.transaction {
                    // One that Disconnect stopped meanwhile stays stopped.
                    val stopped = !failed && store.item(itemId)?.state == OutboundState.Failed
                    if (!stopped || origin == PacketOrigin.Rearm) onSealFailure(sealed == SealResult.Permanent)
                }
                return false
            }
        }
        return store.transaction {
            val item = store.item(itemId) ?: return@transaction false
            val packets = store.packets(itemId)
            // State may have changed while sealing.
            if (packets.size != count || item.payload == null) return@transaction false
            // Turned off by the user meanwhile: sealing must not bring it back.
            if (item.terminalReason == "disabled" || item.state == OutboundState.Failed && !failed) return@transaction false
            if ((store.path(item.conversationId) as? PathResult.Ready)?.path != path) return@transaction false
            val now = clock()
            val number = (packets.lastOrNull()?.number ?: 0) + 1
            store.insertPacket(newPacket(itemId, number, path, envelope, origin, now))
            val updated = pin(item, path).copy(
                state = OutboundState.Pending, nextAttemptAtMs = now, lastError = null,
                terminalReason = null, updatedAtMs = now,
            )
            store.updateItem(updated)
            mark(updated, SendStatus.Queued, null)
            onInstalled()
            true
        }
    }

    /**
     * Sends what was written earlier to the same person in the same chat, so that a text never
     * overtakes one that only waits out a retry. False when one still has not left; [itemId] then waits.
     */
    private suspend fun sendEarlier(itemId: String): Boolean {
        repeat(MAX_EARLIER) {
            val early = store.transaction {
                val item = store.item(itemId)?.takeIf { it.kind == OutboundKind.Message && it.state in RUNNABLE }
                    ?: return@transaction null
                val first = store.earlierText(item)?.let(store::item) ?: return@transaction null
                val now = clock()
                val due = first.nextAttemptAtMs ?: 0
                val again = (store.packets(first.id).lastOrNull()?.lastSubmittedAtMs ?: 0) + REPEAT_GAP_MS
                val wait = when {
                    due <= now -> 0
                    first.lastError == TransportFailure.RateLimited.name -> due
                    now < again -> minOf(due, again)
                    else -> 0
                }
                if (wait > 0) {
                    store.updateItem(item.copy(nextAttemptAtMs = wait, updatedAtMs = now))
                    mark(item, SendStatus.Waiting, null)
                    return@transaction first.id to null
                }
                first.id to (due > now)
            } ?: return true
            process(early.first, early = early.second ?: return false)
            val stuck = store.transaction {
                val first = store.item(early.first)
                if (first == null || first.state !in RUNNABLE) return@transaction false
                val now = clock()
                val next = minOf(first.nextAttemptAtMs ?: Long.MAX_VALUE, now + MINUTE_MS)
                store.item(itemId)?.let {
                    store.updateItem(it.copy(nextAttemptAtMs = maxOf(next, now + REPEAT_GAP_MS), updatedAtMs = now))
                    mark(it, SendStatus.Waiting, null)
                }
                true
            }
            if (stuck) return false
        }
        return false
    }

    /** [early] repeats an item before it is due; like a manual repeat it spends none of the automatic budget. */
    private suspend fun process(itemId: String, manual: Boolean = false, early: Boolean = false): Step {
        var step = store.transaction { prepare(itemId, manual, early) }
        if (step is Step.Seal) {
            if (!requeue(itemId, step.path, step.origin)) return Step.Done
            step = store.transaction { prepare(itemId, manual, early) }
        }
        if (step is Step.Submit) {
            val reservation = step.reservation
            val result = transport.submit(reservation.packet)
            store.transaction { record(itemId, reservation, result) }
        }
        return step
    }

    /** Checks eligibility and persists the retry accounting before anything is sent. */
    private fun prepare(itemId: String, manual: Boolean, early: Boolean = false): Step {
        val item = store.item(itemId) ?: return Step.Done
        if (item.state == OutboundState.Terminal || (!manual && item.state !in RUNNABLE)) return Step.Done
        val now = clock()
        // Never submit without the bytes admitted; nothing can bring a lost payload back.
        if (item.payload == null) {
            lose(item, now)
            return Step.Done
        }
        if (item.kind == OutboundKind.Message) {
            val message = store.message(item.recipient, UUID.fromString(item.key))
            if (message == null) {
                finish(item, "deleted", now)
                return Step.Done
            }
            if (delivered(message)) {
                finish(item, DELIVERED, now)
                return Step.Done
            }
        }
        when (store.dispatch(item)) {
            Dispatch.Send -> Unit
            Dispatch.Hold -> {
                defer(item, HELD, now)
                return Step.Done
            }
            Dispatch.End -> {
                finish(item, ENDED, now)
                return Step.Done
            }
        }
        val path = when (val found = store.path(item.conversationId)) {
            is PathResult.Ready -> found.path
            is PathResult.Unavailable -> {
                if (found.permanent) stop(item, found.code.name, now) else defer(item, found.code.name, now)
                return Step.Done
            }
        }
        // Never retarget: automatic work stays with the identity and trust it was admitted for.
        if (!sameTrust(item, path)) {
            stop(item, ErrorCode.RouteUnavailable.name, now)
            return Step.Done
        }
        val packet = store.packets(itemId).lastOrNull() ?: return Step.Seal(path)
        if (packet.envelope.isEmpty() && !packet.accepted) {
            stop(item, LOST, now)
            return Step.Done
        }
        val isRetry = packet.lastSubmittedAtMs != null
        // The link was replaced while this waited: the same sealed bytes go over the new one.
        if (!pinned(item, path)) return Step.Seal(path, if (isRetry) PacketOrigin.Rearm else PacketOrigin.Initial)
        if (!manual) {
            if (packet.accepted) {
                alreadyAccepted(item, now)
                return Step.Done
            }
            if (packet.terminal) {
                stop(item, packet.errorCode ?: ErrorCode.TerminalSend.name, now)
                return Step.Done
            }
            val deadline = packet.retryDeadlineMs
            if (isRetry && (packet.retryCount >= policy.retryDelaysMs.size || (deadline != null && now > deadline))) {
                exhaust(item, packet, now)
                return Step.Done
            }
            val due = packet.nextRetryAtMs
            if (due != null && due > now && !early) {
                store.updateItem(item.copy(state = OutboundState.Waiting, nextAttemptAtMs = due, updatedAtMs = now))
                return Step.Done
            }
        }
        if (item.kind == OutboundKind.Message && isFile(item)) {
            if (!chargeFileSend()) {
                if (!manual) {
                    store.updateItem(
                        item.copy(
                            state = OutboundState.Waiting, nextAttemptAtMs = now + MINUTE_MS,
                            updatedAtMs = now,
                        ),
                    )
                }
                return Step.Limited
            }
        }
        val counted = isRetry || packet.origin != PacketOrigin.Initial
        if (counted) {
            val window = store.rateTimesSince(now - MINUTE_MS)
            if (window.size >= policy.retriesPerMinute) {
                if (!manual) {
                    store.updateItem(
                        item.copy(
                            state = OutboundState.Waiting, nextAttemptAtMs = window.min() + MINUTE_MS,
                            updatedAtMs = now,
                        ),
                    )
                }
                return Step.Limited
            }
        }
        // A manual repeat spends none of the automatic budget and keeps its schedule.
        val extra = manual || early
        val retries = if (isRetry && !extra) packet.retryCount + 1 else packet.retryCount
        val fallback = now + delay(retries)
        val next = if (extra) packet.nextRetryAtMs else fallback
        store.updatePacket(
            packet.copy(
                lastSubmittedAtMs = now,
                retryCount = retries,
                retryDeadlineMs = packet.retryDeadlineMs ?: (now + policy.retryHorizonMs),
                nextRetryAtMs = next,
                rateTimesMs = packet.rateTimesMs.filter { it > now - MINUTE_MS } +
                    if (counted) listOf(now) else emptyList(),
            ),
        )
        val updated = item.copy(
            state = OutboundState.Sending, submissions = item.submissions + 1,
            nextAttemptAtMs = next ?: fallback, updatedAtMs = now,
        )
        store.updateItem(updated)
        mark(updated, SendStatus.Sending, null)
        return Step.Submit(Reservation(PacketRequest.packet(packet), packet.number, extra, isRetry && !extra))
    }

    private fun record(itemId: String, reservation: Reservation, result: TransportResult<SubmissionReceipt>) {
        val item = store.item(itemId) ?: return
        val packets = store.packets(itemId)
        val packet = packets.find { it.number == reservation.number } ?: return
        val latest = packets.last().number == packet.number
        // A send result arriving after a refusal, or after a file was stopped, changes no status.
        val stopped = item.terminalReason?.startsWith(REFUSED) == true || item.terminalReason == LOST ||
            (item.state == OutboundState.Failed && item.kind == OutboundKind.Message && isFile(item))
        val current = latest && item.state != OutboundState.Terminal && !stopped
        val now = clock()
        if (result is TransportResult.Ok) {
            store.updatePacket(
                packet.copy(
                    accepted = true, nextRetryAtMs = null, errorCode = null, terminal = false,
                    serverExpiresAtMs = result.value.expiresAt?.toEpochMilli() ?: packet.serverExpiresAtMs,
                ),
            )
            val updated = item.copy(
                state = OutboundState.Sent, nextAttemptAtMs = null, lastError = null, updatedAtMs = now,
            )
            if (current) store.updateItem(updated)
            // Server custody is evidence even for a message abandoned in flight.
            if (item.kind == OutboundKind.Message) {
                store.message(item.recipient, UUID.fromString(item.key))?.let {
                    store.updateMessage(it.copy(evidence = maxOf(it.evidence, Evidence.ServerAccepted)))
                }
            }
            if (current) {
                mark(updated, SendStatus.Settled, null)
                settle(updated, ReceiptProgress.Sent)
            }
            return
        }
        val failure = result as TransportResult.Failed
        if (failure.kind == TransportFailure.RateLimited) fileShare.slowDown()
        val error = failure.kind.name
        val transient = failure.kind == TransportFailure.Temporary ||
            failure.kind == TransportFailure.Uncertain || failure.kind == TransportFailure.RateLimited
        val recorded = packet.copy(errorCode = error, terminal = !transient && !packet.accepted)
        store.updatePacket(recorded)
        if (!current) return
        if (packet.accepted) {
            // An earlier submission of this packet is already in server custody.
            alreadyAccepted(item, now)
            return
        }
        // Stopped while this was under way, by Disconnect for example: only Retry sends it again.
        if (item.state == OutboundState.Failed) return
        if (!transient) {
            stop(item, error, now)
            if (failure.kind == TransportFailure.Oversize && item.kind == OutboundKind.Message && isFile(item)) {
                refusedForSize += UUID.fromString(item.key)
            }
            return
        }
        // Nothing left the device, so the attempt is given back and repeated at a short steady interval.
        val unsent = failure.neverSent && !reservation.manual
        val spent = if (unsent && reservation.counted) packet.retryCount - 1 else packet.retryCount
        val scheduled = when {
            unsent -> now + policy.retryDelaysMs[minOf(1, policy.retryDelaysMs.lastIndex)]
            packet.retryCount >= policy.retryDelaysMs.size -> null
            reservation.manual -> packet.nextRetryAtMs
            else -> now + delay(packet.retryCount)
        }
        val hinted = failure.retryAfterSeconds?.coerceIn(0, 31_536_000)?.let { now + it * 1_000 }
        val next = scheduled?.let { maxOf(it, hinted ?: it) }
        if (next == null || next > checkNotNull(packet.retryDeadlineMs)) {
            exhaust(item.copy(lastError = error), recorded, now)
            return
        }
        store.updatePacket(recorded.copy(nextRetryAtMs = next, retryCount = spent))
        val updated = item.copy(
            state = OutboundState.Waiting, nextAttemptAtMs = next, lastError = error, updatedAtMs = now,
        )
        store.updateItem(updated)
        mark(updated, SendStatus.Waiting, error)
    }

    private fun alreadyAccepted(item: OutboundItem, now: Long) {
        val updated = item.copy(state = OutboundState.Sent, nextAttemptAtMs = null, updatedAtMs = now)
        store.updateItem(updated)
        mark(updated, SendStatus.Settled, null)
        settle(updated, ReceiptProgress.Sent)
    }

    private fun delay(index: Int): Long {
        val base = policy.retryDelaysMs[minOf(index, policy.retryDelaysMs.lastIndex)]
        return (base * (1.0 + policy.jitter * (random.nextDouble() * 2.0 - 1.0))).toLong()
    }

    private fun exhaust(item: OutboundItem, packet: OutboundPacket, now: Long) {
        store.updatePacket(packet.copy(nextRetryAtMs = null))
        val updated = item.copy(
            state = OutboundState.ConfirmationUnknown, nextAttemptAtMs = null,
            terminalReason = EXHAUSTED, updatedAtMs = now,
        )
        store.updateItem(updated)
        mark(updated, SendStatus.ConfirmationUnknown, item.lastError ?: EXHAUSTED)
        settle(updated, ReceiptProgress.Failed)
    }

    /** The payload is gone: a final failure that offers no retry. */
    private fun lose(item: OutboundItem, now: Long) {
        stop(item.copy(terminalReason = LOST), LOST, now)
        if (item.kind != OutboundKind.Message) return
        store.message(item.recipient, UUID.fromString(item.key))?.let {
            if (!delivered(it)) store.updateMessage(it.copy(retryable = false))
        }
    }

    /** Ends automatic work without discarding anything. */
    private fun stop(item: OutboundItem, reason: String, now: Long) {
        val updated = item.copy(
            state = OutboundState.Failed, nextAttemptAtMs = null, lastError = reason, updatedAtMs = now,
        )
        store.updateItem(updated)
        mark(updated, SendStatus.Failed, reason)
        settle(updated, ReceiptProgress.Failed)
    }

    private fun defer(item: OutboundItem, reason: String, now: Long) {
        val updated = item.copy(
            state = OutboundState.Waiting, nextAttemptAtMs = now + policy.unavailableDeferMs,
            lastError = reason, updatedAtMs = now,
        )
        store.updateItem(updated)
        mark(updated, SendStatus.Waiting, reason)
    }

    private fun sealFailed(item: OutboundItem, permanent: Boolean) {
        if (item.state == OutboundState.Terminal) return
        if (permanent) stop(item, ErrorCode.TerminalSend.name, clock())
        else defer(item, ErrorCode.KeyUnavailable.name, clock())
    }

    /** Removes an item from all further work and drops its plaintext. */
    private fun finish(item: OutboundItem, reason: String, now: Long) {
        store.updateItem(
            item.copy(
                state = OutboundState.Terminal, payload = null, nextAttemptAtMs = null,
                terminalReason = reason, updatedAtMs = now,
            ),
        )
    }

    /** Updates the history row's attempt status. Delivery evidence is never touched or regressed. */
    private fun mark(item: OutboundItem, status: SendStatus, failure: String?) {
        if (item.kind != OutboundKind.Message) return
        val message = store.message(item.recipient, UUID.fromString(item.key)) ?: return
        if (delivered(message)) return
        if (item.terminalReason?.startsWith(REFUSED) == true && failure != item.terminalReason) return
        val retryable = status != SendStatus.Queued && status != SendStatus.Sending
        store.updateMessage(
            message.copy(
                status = status, retryable = retryable, failure = failure,
                updatedAtMs = maxOf(message.updatedAtMs, clock()),
            ),
        )
    }

    private fun settle(item: OutboundItem, progress: ReceiptProgress) {
        if (item.kind != OutboundKind.Receipt) return
        store.settleReceipt(
            item.recipient, ReplyIntent.valueOf(item.key.substringBefore(':')),
            UUID.fromString(item.key.substringAfter(':')), progress,
        )
    }

    private fun sha256Hex(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun receiptKey(intent: ReplyIntent, target: UUID) = "${intent.name}:$target"

    private fun isFile(item: OutboundItem) = item.payload?.let(::isFileFrame) == true

    private fun delivered(message: OutboundMessage) = message.evidence >= Evidence.PeerAccepted

    private fun expired(packet: OutboundPacket, now: Long) =
        packet.serverExpiresAtMs?.let { now >= it } == true

    /**
     * Removing a contact and pairing again gives the same person a new conversation; an own name or
     * picture still held for them goes with it, or it could never be sent.
     */
    private fun moveTo(item: OutboundItem, conversationId: UUID) {
        if (item.conversationId != conversationId) store.updateItem(item.copy(conversationId = conversationId))
    }

    /** The same identity under the same relationship, whichever link reaches it now. */
    private fun sameTrust(item: OutboundItem, path: OutboundPath) =
        item.recipient == path.recipient && item.relationshipId == path.relationshipId

    private fun pinned(item: OutboundItem, path: OutboundPath) = item.recipient == path.recipient &&
        item.relationshipId == path.relationshipId && item.routeId == path.routeId &&
        item.generation == path.generation

    private fun pin(item: OutboundItem, path: OutboundPath) = item.copy(
        relationshipId = path.relationshipId, routeId = path.routeId, generation = path.generation,
    )

    private fun newItem(
        kind: OutboundKind, conversationId: UUID, path: OutboundPath, key: String, payload: ByteArray, now: Long,
    ) = OutboundItem(
        id = UUID.randomUUID().toString(), kind = kind, conversationId = conversationId,
        recipient = path.recipient, routeId = path.routeId, relationshipId = path.relationshipId,
        generation = path.generation, key = key, payload = payload, state = OutboundState.Pending,
        submissions = 0, nextAttemptAtMs = now, lastError = null, terminalReason = null,
        createdAtMs = now, updatedAtMs = now,
    )

    private fun newPacket(
        itemId: String, number: Int, path: OutboundPath, envelope: ByteArray, origin: PacketOrigin, now: Long,
    ) = OutboundPacket(
        itemId = itemId, number = number, packetId = UUID.randomUUID(), envelope = envelope,
        request = PacketRequest.encode(path.from, path.to, policy.ttlSeconds), origin = origin,
        requestedTtlSeconds = policy.ttlSeconds, createdAtMs = now,
    )

    private fun rejected(code: ErrorCode, next: NextAction = NextAction.None) =
        Admission.Rejected(ChatError(code, next == NextAction.Retry, next))
}
