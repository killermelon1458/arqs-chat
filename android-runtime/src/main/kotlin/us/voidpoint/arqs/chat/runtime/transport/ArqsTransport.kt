package us.voidpoint.arqs.chat.runtime.transport

import us.voidpoint.arqs.chat.core.limits.PollPace
import us.voidpoint.arqs.chat.core.connect.causes
import java.io.InterruptedIOException
import us.voidpoint.arqs.ARQSClient
import us.voidpoint.arqs.ARQSConnectionError
import us.voidpoint.arqs.ARQSError
import us.voidpoint.arqs.ARQSHTTPError
import us.voidpoint.arqs.ARQSInsecureTransportError
import us.voidpoint.arqs.ARQSProtocolError
import us.voidpoint.arqs.ARQSResponseTooLargeError
import us.voidpoint.arqs.AckStatus
import us.voidpoint.arqs.LinkCode
import us.voidpoint.arqs.LinkMode
import us.voidpoint.arqs.Link
import us.voidpoint.arqs.NodeIdentity
import us.voidpoint.arqs.TransportPolicy
import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.ports.LinkOffer
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.Submission
import us.voidpoint.arqs.chat.core.ports.SubmissionReceipt
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import java.io.Closeable
import java.net.URI
import java.net.URISyntaxException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Construction input for an enrolled ARQS node. The origin and apiKey are bound to the
 * client at construction; defaultEndpointId is the authenticated origin endpoint used as
 * the local side of link requests. [toString] redacts the credential.
 */
data class TransportConfig(
    val origin: String,
    val apiKey: String,
    val defaultEndpointId: UUID,
) {
    override fun toString(): String =
        "TransportConfig(apiKey=<redacted>, defaultEndpointId=$defaultEndpointId)"
}

/**
 * Result of enrolling a node against the ARQS origin. Operational failures are sanitized
 * and typed (no credential, response body or URL secret); cancellation and fatal errors
 * propagate rather than being swallowed.
 */
sealed interface EnrollmentResult {
    data class Success(val outcome: EnrollmentOutcome) : EnrollmentResult
    data class Failed(val failure: TransportFailure, val detail: String?) : EnrollmentResult
}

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
 *
 * Production construction and enrollment require a canonical HTTPS origin and a separately
 * supplied credential; plaintext loopback is only reachable through the explicit [testOnly]
 * construction and [enrollTestOnly] fixture paths.
 */
class ArqsTransport private constructor(
    @Volatile private var client: ARQSClient,
    val defaultEndpointId: UUID,
) : TransportPort, Closeable {

    /** Told after each request whether the server could be reached; null means it was. */
    var onConnection: (ConnectionFault?) -> Unit = {}

    /** What one inbox response may take; set from the device's memory. */
    var responseCapBytes: Long = 64L * 1024 * 1024

    /** Production construction: binds a canonical HTTPS origin and credential. */
    constructor(config: TransportConfig) : this(secureClient(config, BASE_TIMEOUT), config.defaultEndpointId) {
        make = { seconds -> secureClient(config, seconds) }
    }

    /** Null for a client handed in, which is never replaced. */
    private var make: ((Double) -> ARQSClient)? = null

    /** Clients for packets too large for the usual time limit, by that limit. */
    private val uploads = HashMap<Double, ARQSClient>()
    private var droppedAt = 0L
    private val pollPace = PollPace()
    /** Stretches upload time limits after one ran out, as [PollPace.patience] does for downloads. */
    @Volatile private var uploadPatience = 1

    /** A large packet on a slow link gets the time it needs instead of failing over and over. */
    @Synchronized
    private fun uploader(bytes: Int): ARQSClient {
        val make = make ?: return client
        val seconds = uploadTimeoutSeconds(bytes) * uploadPatience
        return if (seconds <= BASE_TIMEOUT) client else uploads.getOrPut(seconds) { make(seconds) }
    }

    @Synchronized
    override fun reconnect() {
        val make = make ?: return
        val old = uploads.values + client
        client = make(BASE_TIMEOUT)
        uploads.clear()
        old.forEach { runCatching { it.close() } }
    }

    /** A request that timed out may have left a dead connection in the pool. */
    @Synchronized
    private fun dropIfStalled(error: ARQSError) {
        if (causes(error).none { it is InterruptedIOException }) return
        val now = System.nanoTime() / 1_000_000
        if (droppedAt != 0L && now - droppedAt < 10_000) return
        droppedAt = now
        reconnect()
    }

    override suspend fun submit(packet: CarrierPacket): TransportResult<SubmissionReceipt> {
        if (packet.from != defaultEndpointId || packet.to == packet.from || packet.base64Body.isEmpty()) {
            return TransportResult.Failed(TransportFailure.Invalid)
        }
        val stalled = { error: ARQSError ->
            if (causes(error).any { it is InterruptedIOException }) uploadPatience = minOf(8, uploadPatience * 2)
            dropIfStalled(error)
        }
        return attemptMutating(onConnection, stalled) {
            val result = uploader(packet.base64Body.length).sendPacket(
                fromEndpointId = packet.from,
                toEndpointId = packet.to,
                body = packet.base64Body.takeIf { it.isNotEmpty() },
                headers = packet.headers.toJsonObject(),
                ttlSeconds = packet.ttlSeconds?.toLong(),
                packetId = packet.id,
                version = packet.version,
            )
            // Never report acceptance for a different packet identity than we sent.
            if (result.packetId != packet.id) {
                throw ARQSProtocolError("Packet ID mismatch: sent ${packet.id}, server echoed ${result.packetId}")
            }
            uploadPatience = maxOf(1, uploadPatience / 2)
            SubmissionReceipt(submissionOf(result.result), result.expiresAt)
        }
    }

    override suspend fun poll(waitSeconds: Int, limit: Int): TransportResult<List<Delivery>> {
        var unreadable = false
        val result = attempt(onConnection, ::dropIfStalled) {
        val asked = minOf(limit, pollPace.most)
        val started = System.nanoTime()
        val got = try {
            // The wait for something to arrive does not eat into the time to download it.
            client.pollInbox(
                waitSeconds, asked, requestTimeout = waitSeconds + BASE_TIMEOUT * pollPace.patience,
                maxResponseBytes = responseCapBytes,
            )
        } catch (e: ARQSError) {
            if (causes(e).any { it is InterruptedIOException }) pollPace.timedOut(asked)
            // The pinned server answers 500, every time, when it cannot render a queued packet.
            unreadable = e is ARQSHTTPError && e.statusCode == 500
            throw e
        }
        pollPace.received(
            asked, got.size, got.sumOf { it.packet.body?.length?.toLong() ?: 0L },
            (System.nanoTime() - started) / 1_000_000,
        )
        got.map { d ->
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
        // Nothing is acknowledged; the dispatcher asks for one delivery and then reports the queue stuck.
        return if (unreadable) TransportResult.Failed(TransportFailure.Invalid) else result
    }

    override suspend fun ackReceived(deliveryId: UUID): TransportResult<Unit> = attemptMutating(onConnection, ::dropIfStalled) {
        client.ackDelivery(deliveryId, AckStatus.RECEIVED)
        Unit
    }

    override suspend fun requestLink(endpoint: UUID): TransportResult<LinkOffer> {
        if (endpoint != defaultEndpointId) return TransportResult.Failed(TransportFailure.Invalid)
        return attemptMutating(onConnection, ::dropIfStalled) {
            val code = client.requestLinkCode(endpoint, LinkMode.BIDIRECTIONAL)
            validatedOffer(code, endpoint) ?: throw ARQSProtocolError("Link offer failed validation")
        }
    }

    override suspend fun redeemLink(code: String, endpoint: UUID): TransportResult<RouteLink> {
        if (endpoint != defaultEndpointId || code.isBlank()) return TransportResult.Failed(TransportFailure.Invalid)
        return attemptMutating(onConnection, ::dropIfStalled) {
            val link = client.redeemLinkCode(code, endpoint)
            validatedLink(link, endpoint) ?: throw ARQSProtocolError("Redeemed link failed validation")
        }
    }

    override suspend fun listLinks(): TransportResult<List<RouteLink>> = attempt(onConnection, ::dropIfStalled) {
        client.listLinks().mapNotNull { validatedLink(it, defaultEndpointId) }
    }

    override suspend fun revokeLink(id: UUID): TransportResult<Unit> = attemptMutating(onConnection, ::dropIfStalled) {
        client.revokeLink(id)
        Unit
    }

    override fun close() = client.close()

    companion object {
        /** Production construction: canonical HTTPS origin, credential bound separately. */
        fun fromConfig(config: TransportConfig): ArqsTransport = ArqsTransport(config)

        /**
         * Explicit test-only construction for in-process loopback HTTP fixtures. Permits a
         * plaintext loopback origin and rejects non-loopback hosts so it cannot be used to
         * send credentials off-host in production.
         */
        internal fun testOnly(config: TransportConfig, timeoutSeconds: Double = 30.0): ArqsTransport {
            require(isLoopbackPlaintextOrigin(config.origin)) {
                "testOnly construction requires an http loopback origin"
            }
            require(config.apiKey.isNotBlank()) { "apiKey must not be blank" }
            require(timeoutSeconds.isFinite() && timeoutSeconds > 0) {
                "timeoutSeconds must be positive and finite"
            }
            return ArqsTransport(
                ARQSClient(
                    baseUrl = config.origin,
                    apiKey = config.apiKey,
                    timeout = timeoutSeconds,
                ),
                config.defaultEndpointId,
            )
        }
    }
}

/**
 * Enroll a node at [origin] (production, canonical HTTPS required) and bind its credentials
 * to a transport config. Operational failures are returned as sanitized typed results;
 * cancellation and fatal errors propagate.
 */
suspend fun enroll(origin: String, nodeName: String? = null): EnrollmentResult =
    enrollImpl(origin, nodeName, requireHttps = true)

/** Test-only enrollment over an explicit loopback HTTP origin, for in-process fixtures. */
internal suspend fun enrollTestOnly(origin: String, nodeName: String? = null): EnrollmentResult =
    enrollImpl(origin, nodeName, requireHttps = false)

private suspend fun enrollImpl(origin: String, nodeName: String?, requireHttps: Boolean): EnrollmentResult {
    if (requireHttps && !isCanonicalHttpsOrigin(origin)) {
        return EnrollmentResult.Failed(
            TransportFailure.Invalid,
            "origin must be a canonical https URL (no userinfo/query/fragment/path)",
        )
    }
    if (!requireHttps && !isLoopbackPlaintextOrigin(origin)) {
        return EnrollmentResult.Failed(TransportFailure.Invalid, "Fixture requires an HTTP loopback origin")
    }
    val client = try {
        ARQSClient(
            origin,
            transportPolicy = if (origin.startsWith("http:")) TransportPolicy.ALLOW_HTTP else if (requireHttps) TransportPolicy.REQUIRE_HTTPS else TransportPolicy.PREFER_HTTPS,
            allowLocalHttpAuth = !requireHttps,
        )
    } catch (_: IllegalArgumentException) {
        return EnrollmentResult.Failed(TransportFailure.Invalid, "Invalid origin")
    }
    return try {
        val identity = client.register(nodeName)
        EnrollmentResult.Success(
            EnrollmentOutcome(identity, TransportConfig(origin, identity.apiKey, identity.defaultEndpointId)),
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: ARQSError) {
        val failure = if (neverSent(e)) TransportFailure.Temporary else e.toMutatingFailure()
        EnrollmentResult.Failed(failure, sanitizeDetail(e))
    } finally {
        client.close()
    }
}

/** Sanitized enrollment failure detail; never includes bodies, headers or credentials. */
private fun sanitizeDetail(e: ARQSError): String? = when (e) {
    is ARQSHTTPError -> "HTTP ${e.statusCode}" // no body, headers or credential
    else -> connectionFault(e)?.let { listOfNotNull(it.problem.name, it.details).joinToString("\n") }
}

private suspend fun <T> attempt(
    report: (ConnectionFault?) -> Unit,
    failed: (ARQSError) -> Unit = {},
    block: suspend () -> T,
): TransportResult<T> =
    try {
        TransportResult.Ok(block()).also { report(null) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: ARQSError) {
        report(connectionFault(e))
        failed(e)
        TransportResult.Failed(e.toTransportFailure())
    } catch (_: IllegalStateException) {
        // The client was replaced between being picked and being used; nothing left the device.
        TransportResult.Failed(TransportFailure.Temporary, neverSent = true)
    }

/** Mutating operations: a lost/unreadable response is uncertain (acceptance unknown). */
private suspend fun <T> attemptMutating(
    report: (ConnectionFault?) -> Unit,
    failed: (ARQSError) -> Unit = {},
    block: suspend () -> T,
): TransportResult<T> =
    try {
        TransportResult.Ok(block()).also { report(null) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: ARQSError) {
        report(connectionFault(e))
        failed(e)
        TransportResult.Failed(e.toMutatingFailure(), neverSent = neverSent(e))
    } catch (_: IllegalStateException) {
        TransportResult.Failed(TransportFailure.Uncertain)
    }

private const val OVERSIZE_DETAIL = "packet exceeds max packet bytes"

private fun ARQSError.toMutatingFailure(): TransportFailure = when (this) {
    is ARQSConnectionError, is ARQSProtocolError -> TransportFailure.Uncertain
    is ARQSResponseTooLargeError -> if (statusCode == 413) TransportFailure.Oversize else TransportFailure.Uncertain
    is ARQSHTTPError -> if (statusCode in 500..599) TransportFailure.Uncertain else toTransportFailure()
    else -> toTransportFailure()
}

private fun ARQSError.toTransportFailure(): TransportFailure = when (this) {
    is ARQSHTTPError -> when (statusCode) {
        // The pinned server's size rejection is a 400 told apart only by its detail text.
        400 -> if ((detail as? JsonPrimitive)?.content == OVERSIZE_DETAIL) {
            TransportFailure.Oversize
        } else {
            TransportFailure.Invalid
        }
        401, 403 -> TransportFailure.Unauthorized
        404 -> TransportFailure.NotFound
        // A queue or storage cap clears; a packet ID conflict does not.
        409 -> if (detail?.toString()?.contains("cap reached") == true) TransportFailure.RateLimited
        else TransportFailure.Conflict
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

/**
 * Maps upstream JSON headers to protocol strings. Only string-valued headers are kept;
 * non-string values (objects, arrays, numbers, booleans) are dropped rather than converted
 * or allowed to fail the batch, so a required header then appears absent and downstream
 * classifies it as invalid.
 */
private fun JsonObject.toStringMap(): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    for ((key, value) in entries) {
        if (value is JsonPrimitive && value.isString) result[key] = value.content
    }
    return result
}

private fun validatedOffer(code: LinkCode, localEndpoint: UUID): LinkOffer? = when {
    code.status != "active" -> null
    code.sourceEndpointId != localEndpoint -> null
    code.requestedMode != LinkMode.BIDIRECTIONAL -> null
    else -> LinkOffer(code.code, code.expiresAt.getEpochSecond())
}

private fun validatedLink(link: Link, localEndpoint: UUID): RouteLink? = when {
    link.status != "active" || link.endpointAId == link.endpointBId -> null
    link.mode != "bidirectional" -> null
    link.endpointAId != localEndpoint && link.endpointBId != localEndpoint -> null
    else -> RouteLink(link.linkId, link.endpointAId, link.endpointBId, true)
}

private fun parseOrigin(origin: String): URI? = try {
    URI(origin)
} catch (_: IllegalArgumentException) {
    null
} catch (_: URISyntaxException) {
    null
}

private fun isCanonicalHttpsOrigin(origin: String): Boolean {
    val uri = parseOrigin(origin) ?: return false
    return (uri.scheme == "https" || uri.scheme == "http" && uri.host.orEmpty().startsWith("192.168.")) && hasOriginShape(uri)
}

private fun isLoopbackPlaintextOrigin(origin: String): Boolean {
    val uri = parseOrigin(origin) ?: return false
    if (uri.scheme != "http" || !hasOriginShape(uri)) return false
    val host = uri.host?.lowercase()?.let { h -> h.removePrefix("[").removeSuffix("]") } ?: return false
    return host == "localhost" || host == "127.0.0.1" || host == "::1"
}

private fun hasOriginShape(uri: URI): Boolean {
    val host = uri.host ?: return false
    val port = uri.port
    if (port != -1 && port !in 1..65535) return false
    val authority = if (port == -1) host else "$host:$port"
    return uri.rawAuthority == authority &&
        uri.rawPath in listOf("", "/") && uri.rawQuery == null && uri.rawFragment == null
}

private fun requireCanonicalHttpsOrigin(origin: String): String {
    require(isCanonicalHttpsOrigin(origin)) {
        "origin must be a canonical https URL (no userinfo/query/fragment/path)"
    }
    return origin
}

internal const val BASE_TIMEOUT = 30.0

/** Enough for [bytes] at about 160 kilobits a second, in steps so that few clients are made. */
internal fun uploadTimeoutSeconds(bytes: Int): Double {
    var seconds = BASE_TIMEOUT
    while (seconds < bytes / 20_000.0) seconds *= 2
    return seconds
}

private fun secureClient(config: TransportConfig, seconds: Double) = ARQSClient(
    requireCanonicalHttpsOrigin(config.origin),
    config.apiKey.also { require(it.isNotBlank()) { "Credential required" } },
    timeout = seconds,
    transportPolicy = if (config.origin.startsWith("http:")) TransportPolicy.ALLOW_HTTP else TransportPolicy.REQUIRE_HTTPS,
    allowLocalHttpAuth = false,
).metered()
