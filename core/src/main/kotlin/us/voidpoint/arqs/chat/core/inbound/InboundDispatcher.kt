package us.voidpoint.arqs.chat.core.inbound

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import java.util.UUID

data class DeliveryReport(val deliveryId: UUID, val disposition: InboundDisposition, val acknowledged: Boolean)

sealed interface PollReport {
    /** Retained or unacknowledged deliveries are redelivered; the caller owns backoff. */
    data class Processed(val deliveries: List<DeliveryReport>) : PollReport
    data class PollFailed(val failure: TransportFailure, val retryAfterSeconds: Long?) : PollReport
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
        val deliveries = when (val result = transport.poll(waitSeconds, minOf(requested, maxBatch()))) {
            is TransportResult.Failed -> {
                // The adapter reports a timeout as Temporary and an over-cap response as Oversize.
                if (result.kind in SHRINKING) shrink(requested)
                return PollReport.PollFailed(result.kind, result.retryAfterSeconds)
            }
            is TransportResult.Ok -> result.value.take(requested)
        }
        val reports = acknowledge(deliveries) ?: return PollReport.IdentityLost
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
            val envelope = if (index == 0) decode(delivery) else ahead?.await()
            ahead = deliveries.getOrNull(index + 1)?.let { next ->
                async(Dispatchers.Default) {
                    decode(next)?.also { runCatching { acceptance.prepare(it) } }
                }
            }
            val disposition = dispose(delivery, envelope)
            if (disposition == InboundDisposition.IdentityLost) {
                ahead?.cancel()
                identityLost = true
                reports.awaitAll()
                return@coroutineScope null
            }
            // Taking the permit here bounds how far processing runs ahead of the server.
            gate.acquire()
            reports += async {
                try {
                    val acknowledged = disposition is InboundDisposition.Release &&
                        transport.ackReceived(delivery.id) is TransportResult.Ok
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
        val SHRINKING = setOf(TransportFailure.Oversize, TransportFailure.Temporary, TransportFailure.Uncertain)
    }
}
