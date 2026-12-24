package us.voidpoint.arqs.chat.core.inbound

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
) {
    private var identityLost = false

    suspend fun pollOnce(waitSeconds: Int): PollReport {
        if (identityLost || acceptance.identityLost()) return PollReport.IdentityLost
        val deliveries = when (val result = transport.poll(waitSeconds, limits.maxBatch)) {
            is TransportResult.Failed -> return PollReport.PollFailed(result.kind, result.retryAfterSeconds)
            is TransportResult.Ok -> result.value.take(limits.maxBatch)
        }
        val reports = ArrayList<DeliveryReport>(deliveries.size)
        for (delivery in deliveries) {
            val disposition = dispose(delivery)
            if (disposition == InboundDisposition.IdentityLost) {
                identityLost = true
                return PollReport.IdentityLost
            }
            val acknowledged = disposition is InboundDisposition.Release &&
                transport.ackReceived(delivery.id) is TransportResult.Ok
            reports += DeliveryReport(delivery.id, disposition, acknowledged)
        }
        return PollReport.Processed(reports)
    }

    private fun dispose(delivery: Delivery): InboundDisposition {
        val envelope = CarrierEnvelope.envelopeOf(delivery.packet, limits)
            ?: return InboundDisposition.Release(AckReason.Rejected)
        return try {
            acceptance.accept(envelope, PacketRoute(delivery.packet.from, delivery.packet.to))
        } catch (_: Exception) {
            InboundDisposition.Retain(RetainReason.Transient)
        }
    }
}
