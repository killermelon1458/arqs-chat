package us.voidpoint.arqs.chat.core.inbound

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.limits.Meter
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import java.util.UUID

data class DeliveryReport(val deliveryId: UUID, val disposition: InboundDisposition, val acknowledged: Boolean)

sealed interface PollReport {
    /** Retained or unacknowledged deliveries are redelivered; the caller owns backoff. */
    data class Processed(val deliveries: List<DeliveryReport>) : PollReport
    /**
     * [stuck] is true when the next delivery alone cannot be read or does not fit: the client
     * library decodes a whole response, so nothing behind it can be seen.
     */
    data class PollFailed(
        val failure: TransportFailure, val retryAfterSeconds: Long?, val stuck: Boolean = false,
    ) : PollReport
    data object IdentityLost : PollReport
}

/**
 * The single node-wide poll consumer: accept durably, then ACK. Use one instance per active
 * enrollment and never call [pollOnce] concurrently. [acceptance] blocks the calling thread.
 */
class InboundDispatcher(
    private val transport: TransportPort,
    private val acceptance: InboundAcceptance,
    private val limits: InboundLimits = InboundLimits(),
    /** The largest batch now; settings may change it while this runs. */
    private val maxBatch: () -> Int = { limits.maxBatch },
) {
    private var identityLost = false
    private var batch = limits.initialBatch

    /** Smallest batch size that has failed for size, time or memory and not yet been retried. */
    private var failedBatch: Int? = null

    /** How often in a row a single delivery could not be read. */
    private var unreadable = 0

    suspend fun pollOnce(waitSeconds: Int): PollReport {
        if (identityLost || acceptance.identityLost()) return PollReport.IdentityLost
        val requested = batch
        return try {
            receive(waitSeconds, requested)
        } catch (_: OutOfMemoryError) {
            // Unacknowledged deliveries are redelivered; a smaller batch needs less memory.
            shrink(requested)
            PollReport.PollFailed(TransportFailure.Oversize, null)
        }
    }

    private suspend fun receive(waitSeconds: Int, requested: Int): PollReport {
        val limit = minOf(requested, maxBatch())
        val deliveries = when (val result = Meter.time("poll", limit) { transport.poll(waitSeconds, limit) }) {
            is TransportResult.Failed -> {
                // The adapter reports a timeout as Temporary, an over-cap response as Oversize and one
                // it cannot decode as Invalid. A smaller batch may stop short of what caused it.
                if (result.kind in SHRINKING) shrink(requested)
                // Once may be a passing fault of the server; the same again is not.
                unreadable = if (limit == 1 && result.kind in UNREADABLE) unreadable + 1 else 0
                val stuck = unreadable >= STUCK_AFTER
                return PollReport.PollFailed(result.kind, result.retryAfterSeconds, stuck)
            }
            is TransportResult.Ok -> result.value.take(requested)
        }
        unreadable = 0
        val reports = Meter.time("batch", deliveries.size) { acknowledge(deliveries) } ?: return PollReport.IdentityLost
        adapt(requested, reports)
        return PollReport.Processed(reports)
    }

    /**
     * Disposes of [deliveries] in order, one at a time. Each acknowledgement leaves only after its own
     * delivery is durably disposed of, but the next delivery does not wait for the server's answer.
     * Null when the identity was lost.
     */
    private suspend fun acknowledge(deliveries: List<Delivery>): List<DeliveryReport>? = coroutineScope {
        val gate = Semaphore(ACKS_IN_FLIGHT)
        val reports = ArrayList<Deferred<DeliveryReport>>(deliveries.size)
        // The next envelope is decoded and opened while this one is accepted and stored.
        var ahead: Deferred<ByteArray?>? = null
        deliveries.forEachIndexed { index, delivery ->
            val envelope = Meter.time("awaitOpen", delivery.packet.id) { if (index == 0) decode(delivery) else ahead?.await() }
            ahead = deliveries.getOrNull(index + 1)?.let { next ->
                async(Dispatchers.Default) {
                    Meter.time("decode", next.packet.id) { decode(next) }?.also { Meter.time("open", next.packet.id) { runCatching { acceptance.prepare(it) } } }
                }
            }
            val disposition = Meter.time("accept", delivery.packet.id, envelope?.size?.toLong() ?: 0) { dispose(delivery, envelope) }
            if (disposition == InboundDisposition.IdentityLost) {
                ahead?.cancel()
                identityLost = true
                reports.awaitAll()
                return@coroutineScope null
            }
            // Taking the permit here bounds how far processing runs ahead of the server.
            Meter.time("gate", delivery.packet.id) { gate.acquire() }
            reports += async {
                try {
                    val acknowledged = disposition is InboundDisposition.Release &&
                        Meter.time("ack", delivery.packet.id) { transport.ackReceived(delivery.id) } is TransportResult.Ok
                    DeliveryReport(delivery.id, disposition, acknowledged)
                } finally {
                    gate.release()
                }
            }
        }
        reports.awaitAll()
    }

    private fun adapt(requested: Int, reports: List<DeliveryReport>) {
        val retained = reports.count { it.disposition is InboundDisposition.Retain }
        when {
            // Retained packets fill the batch: only a larger one can see past them.
            retained >= requested -> grow(maxBatch())
            retained == 0 && batch > limits.initialBatch -> batch = limits.initialBatch
            batch < limits.initialBatch -> grow(limits.initialBatch)
        }
    }

    private fun shrink(requested: Int) {
        failedBatch = requested
        batch = maxOf(1, requested / 2)
    }

    /** Doubles towards [ceiling], closing in on a failed size before trying it again. */
    private fun grow(ceiling: Int) {
        var next = minOf(batch * 2, ceiling)
        val failed = failedBatch
        if (failed != null && next >= failed) {
            next = batch + (failed - batch) / 2
            if (next == batch) failedBatch = null
        }
        batch = maxOf(batch, next)
    }

    private fun decode(delivery: Delivery) = CarrierEnvelope.envelopeOf(delivery.packet, limits)

    private fun dispose(delivery: Delivery, envelope: ByteArray?): InboundDisposition {
        if (envelope == null) return InboundDisposition.Release(AckReason.Rejected)
        return try {
            acceptance.accept(envelope, PacketRoute(delivery.packet.from, delivery.packet.to))
        } catch (_: Exception) {
            InboundDisposition.Retain(RetainReason.Transient)
        }
    }

    private companion object {
        const val ACKS_IN_FLIGHT = 4
        const val STUCK_AFTER = 3
        val UNREADABLE = setOf(TransportFailure.Oversize, TransportFailure.Invalid)
        val SHRINKING = UNREADABLE + setOf(TransportFailure.Temporary, TransportFailure.Uncertain)
    }
}
