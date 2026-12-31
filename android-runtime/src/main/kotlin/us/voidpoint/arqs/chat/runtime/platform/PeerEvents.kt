package us.voidpoint.arqs.chat.runtime.platform

import us.voidpoint.arqs.chat.core.inbound.AckReason
import us.voidpoint.arqs.chat.core.inbound.InboundAcceptance
import us.voidpoint.arqs.chat.core.inbound.InboundDisposition
import us.voidpoint.arqs.chat.core.inbound.PacketRoute
import us.voidpoint.arqs.chat.core.outbound.OutboundEngine
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.e2ee.OpenResult

/**
 * Reports each newly committed authenticated event to the outbound workflow, which may then resend
 * expired packets to that peer. Duplicates and refused input trigger nothing. A trigger lost to
 * process death is made up by the peer's next event.
 */
internal class PeerEvents(
    private val inner: InboundAcceptance,
    private val e2ee: ChatE2ee,
    private val outbound: OutboundEngine,
) : InboundAcceptance {
    override fun identityLost(): Boolean = inner.identityLost()

    override fun prepare(envelope: ByteArray) = e2ee.openAhead(envelope)

    override fun accept(envelope: ByteArray, route: PacketRoute): InboundDisposition = try {
        // Opening authenticates without recording replay, so it does not disturb acceptance.
        val sender = try {
            e2ee.openAhead(envelope)
            e2ee.open(envelope).takeIf { it.status == OpenResult.Status.VERIFIED }?.verifiedMessage
                ?.let { it.senderIdentityId.toHex() to it.relationshipId.toHex() }
        } catch (_: Exception) {
            null
        }
        val disposition = inner.accept(envelope, route)
        if (sender != null && disposition == InboundDisposition.Release(AckReason.Committed)) {
            try {
                outbound.onPeerCommunication(sender.first, sender.second)
            } catch (_: Exception) {
                // The event is already committed; it must still be acknowledged.
            }
        }
        disposition
    } finally {
        e2ee.forget(envelope)
    }
}
