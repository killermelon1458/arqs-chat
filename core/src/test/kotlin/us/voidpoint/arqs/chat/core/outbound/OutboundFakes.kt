package us.voidpoint.arqs.chat.core.outbound

import java.time.Instant
import java.util.UUID
import kotlin.random.Random
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.SendText
import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.ports.LinkOffer
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.Submission
import us.voidpoint.arqs.chat.core.ports.SubmissionReceipt
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import us.voidpoint.arqs.chat.core.ports.isFileFrame
import us.voidpoint.arqs.chat.core.wire.createChatCodec

internal const val PEER = "peer"
internal const val SECOND = 1_000L
internal const val MINUTE = 60 * SECOND
internal const val HOUR = 60 * MINUTE
internal const val DAY = 24 * HOUR
internal const val TTL = 7 * DAY

/** In-memory store with rollback; it survives engine instances, like the database. */
internal class MemoryStore : OutboundStore {
    var messages = mapOf<Pair<String, UUID>, OutboundMessage>()
    var items = mapOf<String, OutboundItem>()
    var packets = mapOf<Pair<String, Int>, OutboundPacket>()
    var receipts = mapOf<String, Triple<ReceiptRequest, ReceiptProgress, Long?>>()
    var deleted = setOf<Pair<String, UUID>>()
    val paths = mutableMapOf<UUID, PathResult>()
    var failItemInsert = false
    var unreadable = setOf<String>()
    private var depth = 0

    override fun <T> transaction(block: () -> T): T {
        val saved = listOf(messages, items, packets, receipts)
        depth++
        try {
            return block()
        } catch (e: Throwable) {
            if (depth == 1) {
                @Suppress("UNCHECKED_CAST")
                run {
                    messages = saved[0] as Map<Pair<String, UUID>, OutboundMessage>
                    items = saved[1] as Map<String, OutboundItem>
                    packets = saved[2] as Map<Pair<String, Int>, OutboundPacket>
                    receipts = saved[3] as Map<String, Triple<ReceiptRequest, ReceiptProgress, Long?>>
                }
            }
            throw e
        } finally {
            depth--
        }
    }

    private fun <T> inside(value: () -> T): T {
        check(depth > 0) { "store used outside a transaction" }
        return value()
    }

    override fun path(conversationId: UUID) =
        inside { paths[conversationId] ?: PathResult.Unavailable(ErrorCode.Invalid, true) }
    override fun message(recipient: String, id: UUID) = inside { messages[recipient to id] }
    override fun isDeleted(recipient: String, id: UUID) = inside { recipient to id in deleted }
    override fun insertMessage(message: OutboundMessage) = inside {
        check(message.recipient to message.id !in messages)
        messages = messages + ((message.recipient to message.id) to message)
    }
    override fun updateMessage(message: OutboundMessage) = inside {
        messages = messages + ((message.recipient to message.id) to message)
    }
    override fun item(id: String) = inside {
        check(id !in unreadable) { "bad row" }
        items[id]
    }
    override fun itemByKey(recipient: String, kind: OutboundKind, key: String) =
        inside { items.values.find { it.recipient == recipient && it.kind == kind && it.key == key } }
    override fun items(recipient: String, kind: OutboundKind) =
        inside { items.values.filter { it.recipient == recipient && it.kind == kind } }
    override fun resendable(
        recipient: String, relationshipId: String, maxRepeats: Int, repeatedBefore: Long, limit: Int,
    ): List<String> = inside {
        items.values.filter {
            it.recipient == recipient && it.relationshipId == relationshipId &&
                it.state in setOf(OutboundState.Sent, OutboundState.ConfirmationUnknown) &&
                (it.kind == OutboundKind.Message ||
                    it.kind == OutboundKind.Control && it.key.startsWith(GROUP_EVENT_KEY)) &&
                it.postExpiryCount < maxRepeats &&
                (it.lastPostExpiryAtMs == null || it.lastPostExpiryAtMs!! <= repeatedBefore)
        }.sortedBy { it.createdAtMs }.take(limit).map { it.id }
    }
    override fun insertItem(item: OutboundItem) = inside {
        check(!failItemInsert) { "injected storage failure" }
        check(itemByKey(item.recipient, item.kind, item.key) == null)
        items = items + (item.id to item)
    }
    override fun updateItem(item: OutboundItem) = inside { items = items + (item.id to item) }
    override fun runnable(nowMs: Long, limit: Int) = inside {
        val states = setOf(OutboundState.Pending, OutboundState.Waiting, OutboundState.Sending)
        items.values.filter { it.state in states && (it.nextAttemptAtMs ?: 0) <= nowMs }
            .sortedBy { it.nextAttemptAtMs ?: it.createdAtMs }.take(limit).map { it.id }
    }
    override fun earlierText(item: OutboundItem) = inside {
        items.values.toList().takeWhile { it.id != item.id }.firstOrNull {
            it.recipient == item.recipient && it.kind == OutboundKind.Message && it.payload?.let(::isFileFrame) == false &&
                it.state in setOf(OutboundState.Pending, OutboundState.Waiting, OutboundState.Sending) &&
                it.lastError != "internal-error"
        }?.id
    }
    override fun postpone(itemId: String, nowMs: Long, untilMs: Long) = inside {
        val row = items[itemId]
        if (row != null && (row.nextAttemptAtMs ?: 0) <= nowMs) {
            items = items + (itemId to row.copy(nextAttemptAtMs = untilMs, lastError = "internal-error"))
        }
    }
    override fun packets(itemId: String) =
        inside { packets.values.filter { it.itemId == itemId }.sortedBy { it.number } }
    override fun insertPacket(packet: OutboundPacket) = inside {
        check(packet.itemId to packet.number !in packets)
        packets = packets + ((packet.itemId to packet.number) to packet)
    }
    override fun updatePacket(packet: OutboundPacket) =
        inside { packets = packets + ((packet.itemId to packet.number) to packet) }
    override fun rateTimesSince(sinceMs: Long) =
        inside { packets.values.flatMap { it.rateTimesMs }.filter { it > sinceMs } }
    override fun pendingReceipts(nowMs: Long, limit: Int) = inside {
        receipts.values.filter { it.second == ReceiptProgress.Pending && (it.third ?: 0) <= nowMs }
            .map { it.first }.take(limit)
    }
    override fun setReceipt(id: String, progress: ReceiptProgress, nextAttemptAtMs: Long?, reason: String?) = inside {
        receipts = receipts + (id to Triple(receipts.getValue(id).first, progress, nextAttemptAtMs))
    }
    override fun settleReceipt(recipient: String, intent: ReplyIntent, targetMessageId: UUID, progress: ReceiptProgress) =
        inside {
            receipts = receipts.mapValues { (_, v) ->
                val r = v.first
                if (r.recipient == recipient && r.intent == intent && r.targetMessageId == targetMessageId &&
                    v.second == ReceiptProgress.Sending
                ) Triple(r, progress, null) else v
            }
        }
}

internal class ScriptedTransport(private val now: () -> Long) : TransportPort {
    val submitted = mutableListOf<CarrierPacket>()
    var failure: TransportFailure? = null
    var retryAfter: Long? = null
    var neverSent = false
    var reportExpiry = true
    var beforeReturn: suspend () -> Unit = {}

    override suspend fun submit(packet: CarrierPacket): TransportResult<SubmissionReceipt> {
        submitted += packet
        beforeReturn()
        return failure?.let { TransportResult.Failed(it, retryAfter, neverSent) } ?: TransportResult.Ok(
            SubmissionReceipt(
                Submission.Accepted,
                if (reportExpiry) Instant.ofEpochMilli(now() + packet.ttlSeconds!! * 1_000L) else null,
            ),
        )
    }

    override suspend fun poll(waitSeconds: Int, limit: Int): TransportResult<List<Delivery>> = error("unused")
    override suspend fun ackReceived(deliveryId: UUID): TransportResult<Unit> = error("unused")
    override suspend fun requestLink(endpoint: UUID): TransportResult<LinkOffer> = error("unused")
    override suspend fun redeemLink(code: String, endpoint: UUID): TransportResult<RouteLink> = error("unused")
    override suspend fun listLinks(): TransportResult<List<RouteLink>> = error("unused")
    override suspend fun revokeLink(id: UUID): TransportResult<Unit> = error("unused")
}

/** nextDouble fixed at [value]; 0.5 gives no jitter. */
internal class FixedRandom(var value: Double = 0.5) : Random() {
    override fun nextBits(bitCount: Int) = 0
    override fun nextDouble() = value
}

internal class Harness(var policy: OutboundPolicy = OutboundPolicy()) {
    var now = 1_000_000L
    val store = MemoryStore()
    val transport = ScriptedTransport { now }
    val random = FixedRandom()
    val conversation: UUID = UUID.randomUUID()
    val sealed = mutableListOf<String>()
    var sealResult: SealResult? = null
    var beforeSeal: (ByteArray) -> Unit = {}
    var path = OutboundPath(PEER, "rel-1", "route-1", 1, UUID.randomUUID(), UUID.randomUUID())
        set(value) {
            field = value
            store.paths[conversation] = PathResult.Ready(value)
        }
    var engine = newEngine()

    init {
        store.paths[conversation] = PathResult.Ready(path)
    }

    fun newEngine() = OutboundEngine(
        store, transport,
        { relationship, payload ->
            beforeSeal(payload)
            sealed += relationship
            sealResult ?: SealResult.Sealed("$relationship:${sealed.size}:".toByteArray() + payload)
        },
        createChatCodec(), { now }, policy, random,
    )

    /** New process over the same durable state. */
    fun restart() {
        engine = newEngine()
    }

    fun send(text: String = "hello", id: UUID = UUID.randomUUID()): UUID {
        val result = engine.send(SendText(id, ConversationId(conversation), text, null))
        check(result is Admission.Accepted) { "rejected: $result" }
        return id
    }

    fun unavailable(code: ErrorCode, permanent: Boolean = true) {
        store.paths[conversation] = PathResult.Unavailable(code, permanent)
    }

    fun message(id: UUID) = store.messages.getValue(PEER to id)
    fun item(id: UUID) = store.items.values.single { it.key == id.toString() }
    fun packets(id: UUID) = store.packets.values.filter { it.itemId == item(id).id }.sortedBy { it.number }

    fun receipt(target: UUID = UUID.randomUUID(), read: Boolean = false, recipient: String = PEER): String {
        val request = ReceiptRequest(UUID.randomUUID().toString(), recipient, conversation, target,
            if (read) ReplyIntent.Read else ReplyIntent.Delivered, now)
        store.receipts = store.receipts + (request.id to Triple(request, ReceiptProgress.Pending, null))
        return request.id
    }

    fun rearm(id: String) {
        val current = store.receipts.getValue(id)
        store.receipts = store.receipts + (id to Triple(current.first, ReceiptProgress.Pending, null))
    }
}
