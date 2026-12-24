package us.voidpoint.arqs.chat.runtime.outbound

import us.voidpoint.arqs.chat.core.outbound.OutboundSealer
import us.voidpoint.arqs.chat.core.outbound.SealResult
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.e2ee.E2eeException
import us.voidpoint.arqs.e2ee.ErrorCategory
import us.voidpoint.arqs.e2ee.RelationshipId

/** Seals through the pinned library. The relationship ID is the contact row's hex form. */
class E2eeOutboundSealer(private val e2ee: ChatE2ee) : OutboundSealer {
    override fun seal(relationshipId: String, payload: ByteArray): SealResult = try {
        SealResult.Sealed(e2ee.seal(RelationshipId.fromHex(relationshipId), payload).envelopeBytes())
    } catch (e: E2eeException) {
        if (e.isTransient || e.category == ErrorCategory.STATE_CHANGED) SealResult.Transient
        else SealResult.Permanent
    }
}
