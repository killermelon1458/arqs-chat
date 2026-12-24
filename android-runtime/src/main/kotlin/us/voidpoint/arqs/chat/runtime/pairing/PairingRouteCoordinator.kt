package us.voidpoint.arqs.chat.runtime.pairing

import us.voidpoint.arqs.chat.core.ports.LinkOffer
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import java.util.UUID

/** Outcome of checking or establishing one exact link. Route state only; never trust evidence. */
sealed interface RouteCheck {
    /** [redeemed] is true when this call's redemption created [link]. */
    data class Verified(val link: RouteLink, val redeemed: Boolean) : RouteCheck

    /** The relay reports no active link matching the exact binding. */
    data object NotLinked : RouteCheck

    /** More than one link matches the endpoint pair and no link ID is known. */
    data object Ambiguous : RouteCheck

    /** Redemption returned a link for other endpoints. [strayLinkId] is ours to revoke. */
    data class Mismatched(val strayLinkId: UUID) : RouteCheck

    data class Failed(val failure: TransportFailure) : RouteCheck
}

/**
 * Exact ARQS link issuance, redemption and verification over [TransportPort]. Stateless: callers
 * persist what they need. [origin] is the origin the transport's client is bound to and
 * [localEndpoint] the enrolled endpoint it acts for. The link-binding and re-listing sequence
 * follows Pumping Tracker's `PreviewRelayFactory` at 0b679ab, without its runtime, including its
 * refusal to adopt a link that is waiting to be revoked.
 */
class PairingRouteCoordinator(
    private val transport: TransportPort,
    val localEndpoint: UUID,
    val origin: String,
) {
    /** True when [link] is a bidirectional link between exactly the local endpoint and [remote]. */
    fun binds(link: RouteLink, remote: UUID): Boolean = remote != localEndpoint && link.bidirectional &&
        ((link.from == localEndpoint && link.to == remote) || (link.from == remote && link.to == localEndpoint))

    suspend fun requestOffer(): TransportResult<LinkOffer> = transport.requestLink(localEndpoint)

    /** Active links as the relay reports them. */
    suspend fun links(): TransportResult<List<RouteLink>> = transport.listLinks()

    /**
     * Confirms the exact link; [expectedLinkId] pins a previously verified link and [excluded]
     * links are never accepted.
     */
    suspend fun verify(remote: UUID, expectedLinkId: UUID? = null, excluded: Set<UUID> = emptySet()): RouteCheck {
        if (remote == localEndpoint) return RouteCheck.Failed(TransportFailure.Invalid)
        val links = when (val listed = transport.listLinks()) {
            is TransportResult.Ok -> listed.value
            is TransportResult.Failed -> return RouteCheck.Failed(listed.kind)
        }
        val matches = links.filter {
            binds(it, remote) && it.id !in excluded && (expectedLinkId == null || it.id == expectedLinkId)
        }
        return when (matches.size) {
            0 -> RouteCheck.NotLinked
            1 -> RouteCheck.Verified(matches.single(), redeemed = false)
            else -> RouteCheck.Ambiguous
        }
    }

    /**
     * Lists first and redeems only when no exact link exists. A rejected or lost redemption is
     * resolved by listing again, never by redeeming again within the same call.
     * [beforeRedeem] runs immediately before the one mutating call and may veto it.
     */
    suspend fun redeem(
        code: String,
        remote: UUID,
        excluded: Set<UUID> = emptySet(),
        beforeRedeem: () -> Boolean = { true },
    ): RouteCheck {
        val existing = verify(remote, excluded = excluded)
        if (existing != RouteCheck.NotLinked) return existing
        if (!beforeRedeem()) return RouteCheck.NotLinked
        return when (val result = transport.redeemLink(code, localEndpoint)) {
            is TransportResult.Ok -> {
                if (!binds(result.value, remote)) return RouteCheck.Mismatched(result.value.id)
                when (val confirmed = verify(remote, result.value.id, excluded)) {
                    is RouteCheck.Verified -> confirmed.copy(redeemed = true)
                    else -> confirmed
                }
            }
            is TransportResult.Failed -> when (val after = verify(remote, excluded = excluded)) {
                RouteCheck.NotLinked -> RouteCheck.Failed(result.kind)
                else -> after
            }
        }
    }

    /** Revokes one link. A link the relay no longer has counts as revoked. */
    suspend fun revoke(linkId: UUID): Boolean = when (val result = transport.revokeLink(linkId)) {
        is TransportResult.Ok -> true
        is TransportResult.Failed -> result.kind == TransportFailure.NotFound
    }
}
