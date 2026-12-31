package us.voidpoint.arqs.chat.runtime.transport

import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.ports.LinkOffer
import us.voidpoint.arqs.chat.core.ports.Submission
import us.voidpoint.arqs.chat.core.ports.SubmissionReceipt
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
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
        server.routeDynamic("/packets", echoAckingPacketId("accepted"))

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
            val ok = result as TransportResult.Ok<SubmissionReceipt>
            assertSame(Submission.Accepted, ok.value.result)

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
        server.routeDynamic("/packets", echoAckingPacketId("duplicate"))

        val transport = enrollTransport(server)
        try {
            val result = transport.submit(packet(endpointA, endpointB))
            val ok = result as TransportResult.Ok<SubmissionReceipt>
            assertSame(Submission.Duplicate, ok.value.result)
        } finally {
            transport.close()
            server.close()
        }
    }

    @Test fun explicitAckSendsReceivedStatus() = runBlocking {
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
            assertTrue(req.body!!.contains("\"status\":\"received\""))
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

    @Test fun linkModeMismatchMapsToUncertain() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        server.route("/links/redeem", 200, linkBody(endpointA, endpointB, "a_to_b"))

        val transport = enrollTransport(server)
        try {
            val result = transport.redeemLink("ABCD1234", endpointA)
            assertSame(TransportFailure.Uncertain, (result as TransportResult.Failed).kind)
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
            val result = transport.redeemLink("ABCD1234", endpointA)
            assertSame(TransportFailure.NotFound, (result as TransportResult.Failed).kind)
        } finally {
            transport.close()
            server.close()
        }
    }

    @Test fun mutatingServerErrorMapsUncertain() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        server.route("/packets", 503, "{\"detail\":\"unavailable\"}")

        val transport = enrollTransport(server)
        try {
            val result = transport.submit(packet(endpointA, endpointB))
            assertSame(TransportFailure.Uncertain, (result as TransportResult.Failed).kind)
        } finally {
            transport.close()
            server.close()
        }
    }

    @Test fun connectionLostSubmitMapsUncertain() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        server.stopNow()

        val client = ArqsTransport.testOnly(TransportConfig(server.baseUrl, "key", endpointA))
        try {
            val result = client.submit(packet(endpointA, endpointB))
            assertSame(TransportFailure.Uncertain, (result as TransportResult.Failed).kind)
        } finally {
            client.close()
        }
    }

    @Test fun connectionLostPollMapsTemporary() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        server.stopNow()

        val client = ArqsTransport.testOnly(TransportConfig(server.baseUrl, "key", endpointA))
        try {
            val result = client.poll(waitSeconds = 0, limit = 5)
            assertSame(TransportFailure.Temporary, (result as TransportResult.Failed).kind)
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

    @Test fun lostSubmitResponseMapsUncertainAndRetryIsIdempotent() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        val attempts = AtomicInteger()
        server.routeDynamic("/packets") { _, body ->
            if (attempts.incrementAndGet() == 1) {
                null // drop the response: the request was processed but the client never saw it
            } else {
                val sentId = Json.parseToJsonElement(body).jsonObject["packet_id"]?.jsonPrimitive?.content.orEmpty()
                200 to "{\"result\":\"accepted\",\"packet_id\":\"$sentId\",\"delivery_id\":\"$ENDPOINT_B\",\"expires_at\":\"2030-01-02T03:04:05Z\"}"
            }
        }
        val enrolled = runBlocking { enrollTestOnly(server.baseUrl) }
        val success = enrolled as? EnrollmentResult.Success ?: error("enroll failed: $enrolled")
        val transport = ArqsTransport.testOnly(success.outcome.config, timeoutSeconds = 2.0)
        val packet = packet(endpointA, endpointB)
        try {
            val first = transport.submit(packet)
            assertSame(TransportFailure.Uncertain, (first as TransportResult.Failed).kind)
            val second = transport.submit(packet)
            assertSame(Submission.Accepted, (second as TransportResult.Ok<SubmissionReceipt>).value.result)
            assertEquals(java.time.Instant.parse("2030-01-02T03:04:05Z"), second.value.expiresAt)
            val bodies = server.allRequests().filter { it.path == "/packets" }.map { it.body!! }
            assertEquals(2, bodies.size)
            assertEquals(bodies[0], bodies[1]) // retry sends a byte-identical body
            assertTrue(bodies[0].contains("\"packet_id\":\"${packet.id}\"")) // stable packet UUID
        } finally {
            transport.close()
            server.close()
        }
    }

    @Test fun productionConstructionRejectsNonCanonicalOrPlaintextOrigin() {
        listOf(
            "http://127.0.0.1:1234", // plaintext
            "https://user:pass@example.com", // userinfo
            "https://example.com/?q=1", // query
            "https://example.com/#frag", // fragment
            "https://example.com/api", // path (not a bare origin)
        ).forEach { origin ->
            assertThrows(IllegalArgumentException::class.java) {
                ArqsTransport(TransportConfig(origin, "k", endpointA))
            }
        }
    }

    @Test fun productionEnrollRejectsPlaintextOrNonCanonicalOrigin() = runBlocking {
        val plaintext = enroll("http://127.0.0.1:1234", "fixture")
        assertTrue(plaintext is EnrollmentResult.Failed)
        assertSame(TransportFailure.Invalid, (plaintext as EnrollmentResult.Failed).failure)
        val withPath = enroll("https://example.com/api", "fixture")
        assertTrue(withPath is EnrollmentResult.Failed)
        assertSame(TransportFailure.Invalid, (withPath as EnrollmentResult.Failed).failure)
    }

    @Test fun enrollRejectsInvalidOriginSyntaxWithoutIo() = runBlocking {
        val result = enroll("https://invalid host")
        val failed = result as? EnrollmentResult.Failed
            ?: error("expected EnrollmentResult.Failed, got $result")
        assertSame(TransportFailure.Invalid, failed.failure)
        assertEquals("origin must be a canonical https URL (no userinfo/query/fragment/path)", failed.detail)
    }

    @Test fun enrollTestOnlySanitizesHttpFailureWithoutBodyOrSecret() = runBlocking {
        val server = TestServer()
        server.route("/register", 401, "{\"detail\":\"api_key sk_live_SUPERSECRET revoked\"}")
        val result = enrollTestOnly(server.baseUrl, "fixture")
        assertTrue(result is EnrollmentResult.Failed)
        val failed = result as EnrollmentResult.Failed
        assertSame(TransportFailure.Unauthorized, failed.failure)
        assertEquals("HTTP 401", failed.detail) // status only, no body/headers/credential
        assertFalse(failed.detail!!.contains("SUPERSECRET"))
        assertFalse(failed.detail!!.contains("sk_live"))
    }

    @Test fun transportConfigRedactsApiKey() {
        val config = TransportConfig("https://example.com", "sk_live_SECRET", endpointA)
        val rendered = config.toString()
        assertFalse(rendered.contains("sk_live_SECRET"))
        assertTrue(rendered.contains("<redacted>"))
        assertFalse(rendered.contains("https://example.com"))
    }

    @Test fun testOnlyRejectsNonLoopbackPlaintextOrHttpsLoopback() {
        listOf(
            "http://example.com", // non-loopback plaintext
            "http://10.0.0.5:1234", // non-loopback plaintext
            "https://127.0.0.1:1234", // https is not the plaintext loopback fixture path
        ).forEach { origin ->
            assertThrows(IllegalArgumentException::class.java) {
                ArqsTransport.testOnly(TransportConfig(origin, "k", endpointA))
            }
        }
    }

    @Test fun rateLimitedAndOversizeMapCorrectly() = runBlocking {
        val limited = TestServer()
        limited.route("/register", 200, registerBody(nodeId, endpointA))
        limited.route("/packets", 429, "{}")
        val t1 = enrollTransport(limited)
        try {
            assertSame(TransportFailure.RateLimited, (t1.submit(packet()) as TransportResult.Failed).kind)
        } finally {
            t1.close()
            limited.close()
        }
        val oversize = TestServer()
        oversize.route("/register", 200, registerBody(nodeId, endpointA))
        oversize.route("/packets", 413, "{}")
        val t2 = enrollTransport(oversize)
        try {
            assertSame(TransportFailure.Oversize, (t2.submit(packet()) as TransportResult.Failed).kind)
        } finally {
            t2.close()
            oversize.close()
        }
    }

    @Test fun aQueueCapConflictIsRetriedAndAPacketIdConflictIsNot() = runBlocking {
        for ((detail, expected) in listOf(
            "destination endpoint queue byte cap reached" to TransportFailure.RateLimited,
            "packet_id already used for different packet" to TransportFailure.Conflict,
        )) {
            val server = TestServer()
            server.route("/register", 200, registerBody(nodeId, endpointA))
            server.route("/packets", 409, "{\"detail\":\"$detail\"}")
            val transport = enrollTransport(server)
            try {
                assertSame(expected, (transport.submit(packet()) as TransportResult.Failed).kind)
            } finally {
                transport.close()
                server.close()
            }
        }
    }

    @Test fun serversOversize400IsOversizeAndOther400sStayInvalid() = runBlocking {
        for ((detail, expected) in listOf(
            "packet exceeds max packet bytes" to TransportFailure.Oversize,
            "something else" to TransportFailure.Invalid,
        )) {
            val server = TestServer()
            server.route("/register", 200, registerBody(nodeId, endpointA))
            server.route("/packets", 400, "{\"detail\":\"$detail\"}")
            val transport = enrollTransport(server)
            try {
                val result = transport.submit(packet(endpointA, endpointB))
                assertSame(expected, (result as TransportResult.Failed).kind)
            } finally {
                transport.close()
                server.close()
            }
        }
    }

    @Test fun echoedPacketIdMismatchIsNotAccepted() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        server.route("/packets", 200, "{\"result\":\"accepted\",\"packet_id\":\"$ENDPOINT_B\",\"delivery_id\":\"$ENDPOINT_B\"}")
        val transport = enrollTransport(server)
        try {
            val result = transport.submit(packet(endpointA, endpointB))
            assertSame(TransportFailure.Uncertain, (result as TransportResult.Failed).kind)
        } finally {
            transport.close()
            server.close()
        }
    }

    private fun mixedInboxBody(): String = """
        {"deliveries":[
         {"delivery_id":"44444444-4444-4444-4444-444444444444","destination_endpoint_id":"$ENDPOINT_A","queued_at":"2026-12-21T00:00:00Z","state":"delivered","packet":{"packet_id":"55555555-5555-5555-5555-555555555555","version":1,"from_endpoint_id":"$ENDPOINT_B","to_endpoint_id":"$ENDPOINT_A","headers":{"arqs_envelope":"v1","x-unknown":{"nested":true},"x-num":7},"body":"aGVsbG8=","data":{},"meta":{},"created_at":"2026-12-21T00:00:00Z"}},
         {"delivery_id":"66666666-6666-6666-6666-666666666666","destination_endpoint_id":"$ENDPOINT_A","queued_at":"2026-12-21T00:00:01Z","state":"delivered","packet":{"packet_id":"77777777-7777-7777-7777-777777777777","version":1,"from_endpoint_id":"$ENDPOINT_B","to_endpoint_id":"$ENDPOINT_A","headers":{"required_str":"yes","required_num":3},"body":"eA==","data":{},"meta":{},"created_at":"2026-12-21T00:00:02Z"}}
        ]}
    """.trimIndent()

    @Test fun guardedLinksAndSubmitDoNotReachTheServer() = runBlocking {
        TestServer().use { server ->
            server.route("/register", 200, registerBody(nodeId, endpointA))
            enrollTransport(server).use { transport ->
                assertEquals(TransportResult.Failed(TransportFailure.Invalid), transport.requestLink(endpointB))
                assertEquals(TransportResult.Failed(TransportFailure.Invalid), transport.redeemLink("code", endpointB))
                assertEquals(TransportResult.Failed(TransportFailure.Invalid), transport.submit(packet(endpointA, endpointA)))
                assertNull(server.lastRequest("/links/request"))
                assertNull(server.lastRequest("/links/redeem"))
                assertNull(server.lastRequest("/packets"))
            }
        }
    }

    @Test fun enrollmentGuardsFixtureOriginAndReportsUnreadableResponse() = runBlocking {
        val failed = enrollTestOnly("http://not-loopback.invalid") as EnrollmentResult.Failed
        assertEquals(TransportFailure.Invalid, failed.failure)
        TestServer().use { server ->
            server.route("/register", 200, "{}")
            val unreadable = enrollTestOnly(server.baseUrl) as EnrollmentResult.Failed
            assertEquals(TransportFailure.Uncertain, unreadable.failure)
        }
    }

    @Test fun cancellationOfAnInFlightPollPropagatesWithoutAck() = runBlocking {
        TestServer().use { server ->
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            server.route("/register", 200, registerBody(nodeId, endpointA))
            server.routeDynamic("/inbox") { _, _ ->
                started.complete(Unit)
                release.await(5, TimeUnit.SECONDS)
                null
            }
            enrollTransport(server).use { transport ->
                val poll = async { transport.poll(0, 5) }
                try {
                    withTimeout(5_000) { started.await() }
                    withTimeout(5_000) { poll.cancelAndJoin() }
                    assertTrue(poll.isCancelled)
                    assertNull(server.lastRequest("/packet_ack"))
                } finally {
                    release.countDown()
                }
            }
        }
    }

    @Test fun pollMapsMixedMailboxWithoutAckingAndIsNodeScoped() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        server.route("/inbox", 200, mixedInboxBody())
        val transport = enrollTransport(server)
        try {
            val result = transport.poll(waitSeconds = 0, limit = 10)
            val ok = result as TransportResult.Ok<List<Delivery>>
            assertEquals(2, ok.value.size)
            val byId = ok.value.associateBy { it.id }
            val d1 = byId.getValue(UUID.fromString("44444444-4444-4444-4444-444444444444"))
            val d2 = byId.getValue(UUID.fromString("66666666-6666-6666-6666-666666666666"))
            // string headers kept; structured/unknown and numeric headers dropped (not converted, batch still OK)
            assertEquals("v1", d1.packet.headers["arqs_envelope"])
            assertFalse(d1.packet.headers.containsKey("x-unknown"))
            assertFalse(d1.packet.headers.containsKey("x-num"))
            assertEquals("yes", d2.packet.headers["required_str"])
            assertFalse(d2.packet.headers.containsKey("required_num"))
            // node-scoped: deliveries addressed to the local endpoint
            assertEquals(endpointA, d1.packet.to)
            assertEquals(endpointA, d2.packet.to)
            // poll never ACKs
            assertTrue(server.allRequests().none { it.path == "/packet_ack" })
            // node-scoped credential used on /inbox
            val inboxReq = server.allRequests().first { it.path == "/inbox" }
            val apiKey = inboxReq.headers.entries.firstOrNull { it.key.equals("X-ARQS-API-Key", ignoreCase = true) }
            assertNotNull(apiKey)
            assertEquals("fixture-key", apiKey!!.value)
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
        val result = runBlocking { enrollTestOnly(server.baseUrl, nodeName) }
        val success = result as? EnrollmentResult.Success
            ?: error("enrollTestOnly failed: $result")
        return ArqsTransport.testOnly(success.outcome.config)
    }

    private fun registerBody(nodeId: UUID, defaultEndpointId: UUID): String =
        "{\"node_id\":\"$nodeId\",\"api_key\":\"fixture-key\",\"default_endpoint_id\":\"$defaultEndpointId\"}"

    /** /packets responder that echoes the actual sent packet_id so acceptance is trustworthy. */
    private fun echoAckingPacketId(result: String): (String, String) -> Pair<Int, String> =
        { _, body ->
            val sentId = Json.parseToJsonElement(body).jsonObject["packet_id"]?.jsonPrimitive?.content.orEmpty()
            200 to "{\"result\":\"$result\",\"packet_id\":\"$sentId\",\"delivery_id\":\"$ENDPOINT_B\"}"
        }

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

    /** The pinned server answers so for good when it cannot render a queued packet. */
    @Test fun aPollTheServerCannotAnswerIsUnreadableNotAnOutage() = runBlocking {
        val server = TestServer()
        server.route("/register", 200, registerBody(nodeId, endpointA))
        server.route("/inbox", 500, "Internal Server Error")
        val transport = enrollTransport(server)
        try {
            assertSame(TransportFailure.Invalid, (transport.poll(0, 1) as TransportResult.Failed).kind)
            server.route("/inbox", 503, "{\"detail\":\"unavailable\"}")
            assertSame(TransportFailure.Temporary, (transport.poll(0, 1) as TransportResult.Failed).kind)
        } finally {
            transport.close()
            server.close()
        }
    }

}

/** In-process loopback HTTP fixture that speaks the ARQS JSON surface. Closed after tests. */
class TestServer : AutoCloseable {
    private val server: HttpServer
    val baseUrl: String
    private val routes = java.util.concurrent.ConcurrentHashMap<String, RouteConfig>()
    private val dynamicRoutes =
        java.util.concurrent.ConcurrentHashMap<String, (String, String) -> Pair<Int, String>?>()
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

    fun routeDynamic(path: String, handler: (method: String, body: String) -> Pair<Int, String>?) {
        dynamicRoutes[path] = handler
    }

    fun stopNow() {
        server.stop(0)
    }

    fun lastRequest(path: String): RecordedRequest? {
        return requests.filter { it.path == path }.lastOrNull()
    }

    fun allRequests(): List<RecordedRequest> = requests.toList()

    override fun close() {
        server.stop(0)
    }

    private fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        val method = exchange.requestMethod
        val body = exchange.requestBody.bufferedReader().use { it.readText() }
        val headers = exchange.requestHeaders.entries.associate { (k, v) -> k to (v.firstOrNull().orEmpty()) }
        requests.add(RecordedRequest(method, path, body.takeIf { it.isNotEmpty() }, headers))

        val dynamic = dynamicRoutes[path]
        val response: Pair<Int, String>? = if (dynamic != null) {
            dynamic(method, body) // null = drop the response (request already recorded)
        } else {
            val config = routes[path] ?: RouteConfig(404, "{\"detail\":\"not found\"}")
            config.count.incrementAndGet()
            config.validate?.invoke(method, body)
            config.status to config.body
        }
        val resp = response ?: run {
            exchange.close() // drop the response: client sees a lost response
            return
        }
        val (status, bodyText) = resp
        val bytes = bodyText.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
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
        val headers: Map<String, String> = emptyMap(),
    )

}
