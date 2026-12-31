package us.voidpoint.arqs.chat.runtime.pairing

import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.ports.LinkOffer
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.SubmissionReceipt
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import java.util.UUID

/** In-memory model of the relay's single-use link codes and links. */
internal class FakeRelay {
    val links = mutableListOf<RouteLink>()
    private val codes = mutableMapOf<String, UUID>()
    private val made = mutableSetOf<String>()
    private var issued = 0

    /** Every code that was not used runs out. */
    fun expireCodes() = codes.clear()

    /** Lifetime of an issued code, the server's default. */
    var codeExpiresAt: () -> Long? = { System.currentTimeMillis() / 1000 + 600 }

    inner class Client(val endpoint: UUID = UUID.randomUUID()) : TransportPort {
        var redeemCalls = 0
        var revokeCalls = 0
        var listFailure: TransportFailure? = null
        var requestFailure: TransportFailure? = null
        /** Failure returned by redemption; [redeemCommits] models a lost response. */
        var redeemFailure: TransportFailure? = null
        var redeemCommits = false
        var revokeFailure: TransportFailure? = null
        var redeemOverride: RouteLink? = null
        var onRedeem: () -> Unit = {}
        var onList: () -> Unit = {}
        /** Links the next listings leave out although they exist. */
        var omitted: Set<UUID> = emptySet()

        override suspend fun requestLink(endpoint: UUID): TransportResult<LinkOffer> {
            requestFailure?.let { return TransportResult.Failed(it) }
            val code = "CODE${++issued}"
            codes[code] = endpoint
            made += code
            return TransportResult.Ok(LinkOffer(code, codeExpiresAt()))
        }

        override suspend fun redeemLink(code: String, endpoint: UUID): TransportResult<RouteLink> {
            redeemCalls++
            onRedeem()
            redeemOverride?.let { if (it !in links) links += it; return TransportResult.Ok(it) }
            redeemFailure?.let {
                if (redeemCommits) link(code, endpoint)
                return TransportResult.Failed(it)
            }
            return link(code, endpoint)?.let { TransportResult.Ok(it) }
                ?: TransportResult.Failed(if (code in made) TransportFailure.Conflict else TransportFailure.NotFound)
        }

        private fun link(code: String, endpoint: UUID): RouteLink? {
            val source = codes[code] ?: return null
            // The relay keeps one active link per endpoint pair and leaves the code unused.
            if (links.any { setOf(it.from, it.to) == setOf(source, endpoint) }) return null
            codes.remove(code)
            return RouteLink(UUID.randomUUID(), source, endpoint, true).also { links += it }
        }

        override suspend fun listLinks(): TransportResult<List<RouteLink>> {
            onList()
            listFailure?.let { return TransportResult.Failed(it) }
            return TransportResult.Ok(links.filter { (it.from == endpoint || it.to == endpoint) && it.id !in omitted })
        }

        override suspend fun revokeLink(id: UUID): TransportResult<Unit> {
            revokeCalls++
            revokeFailure?.let { return TransportResult.Failed(it) }
            return if (links.removeAll { it.id == id }) TransportResult.Ok(Unit)
            else TransportResult.Failed(TransportFailure.NotFound)
        }

        override suspend fun submit(packet: CarrierPacket): TransportResult<SubmissionReceipt> = error("pairing never submits")
        override suspend fun poll(waitSeconds: Int, limit: Int): TransportResult<List<Delivery>> = error("unused")
        override suspend fun ackReceived(deliveryId: UUID): TransportResult<Unit> = error("unused")
    }
}
