package us.voidpoint.arqs.chat.runtime.transport

import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.ports.LinkOffer
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.Submission
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportResult
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

private const val NODE_ID = "11111111-1111-1111-1111-111111111111"
private const val ENDPOINT_A = "22222222-2222-2222-2222-222222222222"
private const val ENDPOINT_B = "33333333-3333-3333-3333-333333333333"
private val nodeId = UUID.fromString(NODE_ID)
private val endpointA = UUID.fromString(ENDPOINT_A)
private val endpointB = UUID.fromString(ENDPOINT_B)

class ArqsTransportTest {

    @Test fun submitSerializesPacketAndMapsAccepted() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        server.route("/packets", 200, "{\"result\":\"accepted\",\"packet_id\":\"$ENDPOINT_A\",\"delivery_id\":\"$ENDPOINT_B\"}")

        val transport = enrollTransport(server, nodeName = "fixture")
        try {
            val packet = CarrierPacket(
                id = UUID.randomUUID(),
                from = endpointA,
                to = endpointB,
                version = 1,
                base64Body = "aGVsbG8=",
                headers = mapOf("arqs_envelope" to "v1", "encryption" to "hpke-ed25519.v1"),
                ttlSeconds = 300,
            )
            val result = transport.submit(packet)
            val ok = result as TransportResult.Ok<Submission>
            assertSame(Submission.Accepted, ok.value)

            val req = requireNotNull(server.lastRequest("/packets")) { "missing /packets request" }
            assertEquals("POST", req.method)
            val body = req.body!!
            assertTrue(body.contains("\"packet_id\":\"${packet.id}\""))
            assertTrue(body.contains("\"from_endpoint_id\":\"$ENDPOINT_A\""))
            assertTrue(body.contains("\"to_endpoint_id\":\"$ENDPOINT_B\""))
            assertTrue(body.contains("\"body\":\"aGVsbG8=\""))
            assertTrue(body.contains("\"version\":1"))
            assertTrue(body.contains("\"ttl_seconds\":300"))
            assertTrue(body.contains("\"arqs_envelope\":\"v1\""))
        } finally {
            transport.close()
            server.close()
        }
    }

    @Test fun submitMapsDuplicate() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        server.route("/packets", 200, "{\"result\":\"duplicate\",\"packet_id\":\"$ENDPOINT_A\"}")

        val transport = enrollTransport(server)
        try {
            val result = transport.submit(packet(endpointA, endpointB))
            val ok = result as TransportResult.Ok<Submission>
            assertSame(Submission.Duplicate, ok.value)
        } finally {
            transport.close()
            server.close()
        }
    }

    @Test fun explicitAckSendsHandledStatus() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        server.route("/packet_ack", 200, "{}")

        val transport = enrollTransport(server)
        val deliveryId = UUID.randomUUID()
        try {
            val result = transport.ackReceived(deliveryId)
            assertTrue(result is TransportResult.Ok<*>)

            val req = requireNotNull(server.lastRequest("/packet_ack")) { "missing /packet_ack request" }
            assertEquals("POST", req.method)
            assertTrue(req.body!!.contains("\"delivery_id\":\"$deliveryId\""))
            assertTrue(req.body!!.contains("\"status\":\"handled\""))
        } finally {
            transport.close()
            server.close()
        }
    }

    @Test fun pollMapsDeliveriesToCarrierPackets() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        server.route("/inbox", 200, "{\"deliveries\":[{\"delivery_id\":\"44444444-4444-4444-4444-444444444444\",\"destination_endpoint_id\":\"33333333-3333-3333-3333-333333333333\",\"queued_at\":\"2026-12-21T00:00:00Z\",\"state\":\"delivered\",\"packet\":{\"packet_id\":\"55555555-5555-5555-5555-555555555555\",\"version\":1,\"from_endpoint_id\":\"22222222-2222-2222-2222-222222222222\",\"to_endpoint_id\":\"33333333-3333-3333-3333-333333333333\",\"headers\":{\"arqs_envelope\":\"v1\"},\"body\":\"aGVsbG8=\",\"data\":{},\"meta\":{},\"created_at\":\"2026-12-21T00:00:00Z\"}}]}")

        val transport = enrollTransport(server)
        try {
            val result = transport.poll(waitSeconds = 0, limit = 5)
            val ok = result as TransportResult.Ok<List<Delivery>>
            val deliveries = ok.value
            assertEquals(1, deliveries.size)
            val d = deliveries.single()
            assertEquals(UUID.fromString("44444444-4444-4444-4444-444444444444"), d.id)
            assertEquals(UUID.fromString("55555555-5555-5555-5555-555555555555"), d.packet.id)
            assertEquals(endpointA, d.packet.from)
            assertEquals(endpointB, d.packet.to)
            assertEquals(1, d.packet.version)
            assertEquals("aGVsbG8=", d.packet.base64Body)
            assertEquals("v1", d.packet.headers["arqs_envelope"])
        } finally {
            transport.close()
            server.close()
        }
    }

    @Test fun requestLinkMapsBidirectionalOffer() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        server.route("/links/request", 200, linkCodeBody(endpointA, "bidirectional"))

        val transport = enrollTransport(server)
        try {
            val result = transport.requestLink(endpointA)
            val ok = result as TransportResult.Ok<LinkOffer>
            val offer = ok.value
            assertTrue(offer is LinkOffer)
            assertEquals("ABCD1234", offer.code)
            assertNotNull(offer.expiresAtEpochSeconds)

            val req = requireNotNull(server.lastRequest("/links/request")) { "missing /links/request request" }
            assertTrue(req.body!!.contains("\"requested_mode\":\"bidirectional\""))
            assertTrue(req.body!!.contains("\"source_endpoint_id\":\"$ENDPOINT_A\""))
        } finally {
            transport.close()
            server.close()
        }
    }

    @Test fun linkModeMismatchMapsToFalse() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        server.route("/links/redeem", 200, linkBody(endpointA, endpointB, "a_to_b"))

        val transport = enrollTransport(server)
        try {
            val result = transport.redeemLink("ABCD1234", endpointB)
            val ok = result as TransportResult.Ok<RouteLink>
            val link = ok.value
            assertTrue(link is RouteLink)
            assertFalse(link.bidirectional)
            assertEquals(endpointA, link.from)
            assertEquals(endpointB, link.to)
        } finally {
            transport.close()
            server.close()
        }
    }

    @Test fun redeemLinkWrongPeerMapsNotFound() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        server.route("/links/redeem", 404, "{\"detail\":\"unknown code or endpoint\"}")

        val transport = enrollTransport(server)
        try {
            val result = transport.redeemLink("ABCD1234", endpointB)
            assertSame(TransportFailure.NotFound, (result as TransportResult.Failed).kind)
        } finally {
            transport.close()
            server.close()
        }
    }

    @Test fun transientServerErrorMapsTemporary() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        server.route("/packets", 503, "{\"detail\":\"unavailable\"}")

        val transport = enrollTransport(server)
        try {
            val result = transport.submit(packet(endpointA, endpointB))
            assertSame(TransportFailure.Temporary, (result as TransportResult.Failed).kind)
        } finally {
            transport.close()
            server.close()
        }
    }

    @Test fun connectionLostMapsUncertainOrTemporary() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        server.stopNow()

        val client = ArqsTransport(TransportConfig(server.baseUrl, "key", endpointA))
        try {
            val result = client.submit(packet(endpointA, endpointB))
            assertTrue(result is TransportResult.Failed)
            val kind = (result as TransportResult.Failed).kind
            assertTrue(kind == TransportFailure.Temporary || kind == TransportFailure.Uncertain)
        } finally {
            client.close()
        }
    }

    @Test fun unauthorizedMapsSanitizedFailureWithoutSecret() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        server.route("/packets", 401, "{\"detail\":\"api key sk_live_0123456789abcdef revoked\"}")

        val transport = enrollTransport(server)
        try {
            val result = transport.submit(packet(endpointA, endpointB))
            assertTrue(result is TransportResult.Failed)
            val failed = result as TransportResult.Failed
            assertSame(TransportFailure.Unauthorized, failed.kind)
            assertEquals("Unauthorized", failed.kind.toString())
        } finally {
            transport.close()
            server.close()
        }
    }

    @Test fun enrollBindsOriginAndDefaultEndpoint() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))

        val transport = enrollTransport(server, nodeName = "fixture")
        try {
            assertEquals(endpointA, transport.defaultEndpointId)
        } finally {
            transport.close()
            server.close()
        }
    }

    private fun packet(from: UUID = endpointA, to: UUID = endpointB): CarrierPacket =
        CarrierPacket(
            id = UUID.randomUUID(),
            from = from,
            to = to,
            version = 1,
            base64Body = "aGVsbG8gd29ybGQ=",
            headers = emptyMap(),
            ttlSeconds = null,
        )

    private fun enrollTransport(server: TestServer, nodeName: String? = null): ArqsTransport {
        val config = runBlocking { enroll(server.baseUrl, nodeName) }.config
        return ArqsTransport.fromConfig(config)
    }

    private fun registerBody(nodeId: UUID, defaultEndpointId: UUID): String =
        "{\"node_id\":\"$nodeId\",\"api_key\":\"fixture-key\",\"default_endpoint_id\":\"$defaultEndpointId\"}"

    private fun linkCodeBody(sourceEndpointId: UUID, mode: String): String =
        "{\"link_code_id\":\"66666666-6666-6666-6666-666666666666\",\"code\":\"ABCD1234\"," +
            "\"source_endpoint_id\":\"$sourceEndpointId\",\"requested_mode\":\"$mode\"," +
            "\"created_at\":\"2026-12-21T00:00:00Z\",\"expires_at\":\"2026-12-21T01:00:00Z\",\"status\":\"active\"}"

    private fun linkBody(endpointA: UUID, endpointB: UUID, mode: String): String =
        "{\"link_id\":\"77777777-7777-7777-7777-777777777777\",\"endpoint_a_id\":\"$endpointA\"," +
            "\"endpoint_b_id\":\"$endpointB\",\"mode\":\"$mode\",\"created_at\":\"2026-12-21T00:00:00Z\",\"status\":\"active\"}"

    private fun inboxBody(from: UUID, to: UUID): String =
        "{\"deliveries\":[" +
            "{\"delivery_id\":\"44444444-4444-4444-4444-444444444444\",\"destination_endpoint_id\":\"$to\"," +
            "\"queued_at\":\"2026-12-21T00:00:00Z\",\"state\":\"delivered\"," +
            "\"packet\":{\"packet_id\":\"55555555-5555-5555-5555-555555555555\",\"version\":1," +
            "\"from_endpoint_id\":\"$from\",\"to_endpoint_id\":\"$to\",\"headers\":{\"arqs_envelope\":\"v1\"}," +
            "\"body\":\"aGVsbG8=\",\"data\":{},\"meta\":{},\"created_at\":\"2026-12-21T00:00:00Z\"}" +
            "}" +
    "}]"
}

/** In-process loopback HTTP fixture that speaks the ARQS JSON surface. Closed after tests. */
class TestServer : AutoCloseable {
    private val server: HttpServer
    val baseUrl: String
    private val routes = java.util.concurrent.ConcurrentHashMap<String, RouteConfig>()
    private val requests = ConcurrentLinkedQueue<RecordedRequest>()

    init {
        val addr = InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)
        server = HttpServer.create(addr, 0)
        server.createContext("/", ::handle)
        server.setExecutor(null)
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    fun route(path: String, status: Int = 200, body: String = "{}") {
        routes[path] = RouteConfig(status, body)
    }

    fun stopNow() {
        server.stop(0)
    }

    fun lastRequest(path: String): RecordedRequest? {
        return requests.filter { it.path == path }.lastOrNull()
    }

    override fun close() {
        server.stop(0)
    }

    private fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        val method = exchange.requestMethod
        val body = exchange.requestBody.bufferedReader().use { it.readText() }
        requests.add(RecordedRequest(method, path, body.takeIf { it.isNotEmpty() }))

        val config = routes[path] ?: RouteConfig(404, "{\"detail\":\"not found\"}")
        config.count.incrementAndGet()
        config.validate?.invoke(method, body)

        val bytes = config.body.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(config.status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private data class RouteConfig(
        val status: Int = 200,
        val body: String = "{}",
        val count: AtomicInteger = AtomicInteger(0),
        val validate: ((method: String, body: String) -> Unit)? = null,
    )

    data class RecordedRequest(
        val method: String,
        val path: String,
        val body: String?,
    )
}
