package us.voidpoint.arqs.chat.runtime.transport

import us.voidpoint.arqs.ARQSClient
import us.voidpoint.arqs.ARQSConnectionError
import us.voidpoint.arqs.ARQSHTTPError
import us.voidpoint.arqs.ARQSInsecureTransportError
import us.voidpoint.arqs.ARQSProtocolError
import us.voidpoint.arqs.ARQSResponseTooLargeError
import us.voidpoint.arqs.LinkMode
import us.voidpoint.arqs.NodeIdentity
import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.ports.LinkOffer
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.Submission
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Construction input for an enrolled ARQS node. The origin and apiKey are bound to the
 * client at construction; defaultEndpointId is the authenticated origin endpoint used as
 * the local side of link requests.
 */
data class TransportConfig(
    val origin: String,
    val apiKey: String,
    val defaultEndpointId: UUID,
)

/**
 * Result of enrolling a node against the ARQS origin. The caller owns the resulting client
 * lifecycle and must close the transport when done.
 */
data class EnrollmentOutcome(
    val identity: NodeIdentity,
    val config: TransportConfig,
)

/**
 * TransportPort v1 adapter over the pinned [ARQSClient]. One client for an enrolled node,
 * with authenticated origin bound at construction. Packet UUIDs are caller-supplied and
 * stable, so a lost submission response is retried with the same packet id (idempotent).
 */
class ArqsTransport private constructor(
    private val client: ARQSClient,
    val defaultEndpointId: UUID,
) : TransportPort, Closeable {

    constructor(config: TransportConfig) : this(ARQSClient(config.origin, config.apiKey), config.defaultEndpointId)

    override suspend fun submit(packet: CarrierPacket): TransportResult<Submission> = attempt {
        val result = client.sendPacket(
            fromEndpointId = packet.from,
            toEndpointId = packet.to,
            body = packet.base64Body.takeIf { it.isNotEmpty() },
            headers = packet.headers.toJsonObject(),
            ttlSeconds = packet.ttlSeconds?.toLong(),
            packetId = packet.id,
            version = packet.version,
        )
        submissionOf(result.result)
    }

    override suspend fun poll(waitSeconds: Int, limit: Int): TransportResult<List<Delivery>> = attempt {
        client.pollInbox(waitSeconds, limit).map { d ->
            val p = d.packet
            Delivery(
                id = d.deliveryId,
                packet = CarrierPacket(
                    id = p.packetId,
                    from = p.fromEndpointId,
                    to = p.toEndpointId,
                    version = p.version,
                    base64Body = p.body.orEmpty(),
                    headers = p.headers.toStringMap(),
                    ttlSeconds = null,
                ),
            )
        }
    }

    override suspend fun ackReceived(deliveryId: UUID): TransportResult<Unit> = attempt {
        client.ackDelivery(deliveryId)
        Unit
    }

    override suspend fun requestLink(endpoint: UUID): TransportResult<LinkOffer> = attempt {
        val code = client.requestLinkCode(endpoint, LinkMode.BIDIRECTIONAL)
        LinkOffer(code.code, code.expiresAt.getEpochSecond())
    }

    override suspend fun redeemLink(code: String, endpoint: UUID): TransportResult<RouteLink> = attempt {
        val link = client.redeemLinkCode(code, endpoint)
        RouteLink(link.linkId, link.endpointAId, link.endpointBId, link.mode == "bidirectional")
    }

    override suspend fun listLinks(): TransportResult<List<RouteLink>> = attempt {
        client.listLinks().map { l ->
            RouteLink(l.linkId, l.endpointAId, l.endpointBId, l.mode == "bidirectional")
        }
    }

    override suspend fun revokeLink(id: UUID): TransportResult<Unit> = attempt {
        client.revokeLink(id)
        Unit
    }

    override fun close() = client.close()

    companion object {
        fun fromConfig(config: TransportConfig): ArqsTransport = ArqsTransport(config)
    }
}

/**
 * Enroll a node at [origin] and bind its credentials to a transport config. Suspend-safe;
 * registration obeys the client's transport policy (localhost HTTP permitted for fixtures).
 */
suspend fun enroll(origin: String, nodeName: String? = null): EnrollmentOutcome {
    val client = ARQSClient(origin)
    return try {
        val identity = client.register(nodeName)
        EnrollmentOutcome(
            identity,
            TransportConfig(origin, identity.apiKey, identity.defaultEndpointId),
        )
    } finally {
        client.close()
    }
}

private suspend fun <T> attempt(block: suspend () -> T): TransportResult<T> =
    try {
        TransportResult.Ok(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        TransportResult.Failed(e.toTransportFailure())
    }

private fun Throwable.toTransportFailure(): TransportFailure = when (this) {
    is ARQSHTTPError -> when (statusCode) {
        400 -> TransportFailure.Invalid
        401, 403 -> TransportFailure.Unauthorized
        404 -> TransportFailure.NotFound
        409 -> TransportFailure.Conflict
        413 -> TransportFailure.Oversize
        429 -> TransportFailure.RateLimited
        in 500..599 -> TransportFailure.Temporary
        else -> TransportFailure.Uncertain
    }
    is ARQSConnectionError -> TransportFailure.Temporary
    is ARQSInsecureTransportError -> TransportFailure.Unauthorized
    is ARQSProtocolError -> TransportFailure.Invalid
    is ARQSResponseTooLargeError -> TransportFailure.Oversize
    else -> TransportFailure.Uncertain
}

private fun submissionOf(result: String): Submission = when (result.lowercase()) {
    "accepted" -> Submission.Accepted
    "duplicate" -> Submission.Duplicate
    else -> throw ARQSProtocolError("Unknown submission result: $result")
}

private fun Map<String, String>.toJsonObject(): JsonObject = buildJsonObject {
    forEach { (k, v) -> put(k, JsonPrimitive(v)) }
}

private fun JsonObject.toStringMap(): Map<String, String> =
    entries.associate { it.key to (it.value as JsonPrimitive).content.toString() }
