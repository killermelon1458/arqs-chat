package us.voidpoint.arqs.chat.runtime.qualification.net

import us.voidpoint.arqs.ARQSClient
import us.voidpoint.arqs.ARQSConnectionError
import us.voidpoint.arqs.ARQSError
import us.voidpoint.arqs.ARQSHTTPError
import us.voidpoint.arqs.ARQSInsecureTransportError
import us.voidpoint.arqs.ARQSProtocolError
import us.voidpoint.arqs.ARQSResponseTooLargeError
import us.voidpoint.arqs.AckStatus
import us.voidpoint.arqs.Delivery
import us.voidpoint.arqs.LinkMode
import us.voidpoint.arqs.NodeIdentity
import us.voidpoint.arqs.PacketSendResult
import us.voidpoint.arqs.TransportPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.charset.StandardCharsets
import java.nio.file.Paths
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val NETQ_LIVE_ENV = "ARQS_NETQ_LIVE"
private const val NETQ_INVENTORY_ENV = "ARQS_NETQ_INVENTORY"
private const val NETQ_ORIGIN = "https://arqs.voidpoint.us"
private const val NETQ_LABEL_PREFIX = "arqs-chat-netq-"
private const val MAX_TTL_WAIT_MILLIS = 120_000L
private const val TTL_EXPIRY_GRACE_MILLIS = 1_000L

private fun packetRequestJson(
    packetId: UUID,
    fromEndpointId: UUID,
    toEndpointId: UUID,
    body: String,
): String = buildJsonObject {
    put("version", JsonPrimitive(1))
    put("packet_id", JsonPrimitive(packetId.toString()))
    put("from_endpoint_id", JsonPrimitive(fromEndpointId.toString()))
    put("to_endpoint_id", JsonPrimitive(toEndpointId.toString()))
    put("headers", buildJsonObject {})
    put("body", JsonPrimitive(body))
    put("data", buildJsonObject {})
    put("meta", buildJsonObject {})
}.toString()

private fun packetRequestJsonUtf8Bytes(
    packetId: UUID,
    fromEndpointId: UUID,
    toEndpointId: UUID,
    body: String,
): Int = packetRequestJson(packetId, fromEndpointId, toEndpointId, body)
    .toByteArray(StandardCharsets.UTF_8)
    .size

data class NetQQualifiedIdentity(
    val label: String,
    val nodeId: UUID,
    val client: ARQSClient,
    val defaultEndpointId: UUID,
    var inventoryRecorded: Boolean = false,
)

private data class NetQRecordedDelivery(
    val deliveryId: UUID,
    val packetId: UUID,
    val recipientNodeId: UUID,
)

private enum class NetQSendKind { NEW_ID, REOPENED_ID, TRACKED_ID }

private sealed interface NetQSendOutcome {
    data class Answered(
        val result: PacketSendResult,
        val requestStartedAt: Instant,
        val responseReceivedAt: Instant,
    ) : NetQSendOutcome

    data class Rejected(val category: String) : NetQSendOutcome
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class NetQServerQualificationTest {

    @Test
    fun packetSizeProbeMeasurementsMatchUtf8RequestEncoding() {
        val packetId = UUID.fromString("11111111-1111-4111-8111-111111111111")
        val fromEndpointId = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
        val toEndpointId = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
        assertEquals(
            """{"version":1,"packet_id":"$packetId","from_endpoint_id":"$fromEndpointId","to_endpoint_id":"$toEndpointId","headers":{},"body":"x","data":{},"meta":{}}""",
            packetRequestJson(packetId, fromEndpointId, toEndpointId, "x"),
        )

        val boundaryBytes = listOf(NETQ_REFERENCE_PACKET_LIMIT_BYTES, NETQ_REFERENCE_PACKET_LIMIT_BYTES + 1)
            .map { packetRequestJsonUtf8Bytes(packetId, fromEndpointId, toEndpointId, netQBodyForPayloadBytes(it)) }
        assertEquals(listOf(262_321, 262_322), boundaryBytes)
    }

    @Test
    fun netQServerQualification() = runBlocking {
        assumeTrue(
            "Set $NETQ_LIVE_ENV=true only for coordinator-authorized live qualification",
            System.getenv(NETQ_LIVE_ENV) == "true",
        )

        val inventoryPath = System.getenv(NETQ_INVENTORY_ENV)
            ?: throw AssertionError("ARQS_NETQ_INVENTORY is required for live NETQ")
        if (inventoryPath.isBlank()) {
            fail("ARQS_NETQ_INVENTORY is required for live NETQ")
        }
        val expectedInventory = Paths.get(
            System.getProperty("user.home"),
            "logs",
            "arqs-chat",
            "NETQ",
            "cleanup-inventory.json",
        ).toAbsolutePath().normalize()
        if (Paths.get(inventoryPath).toAbsolutePath().normalize() != expectedInventory) {
            fail("ARQS_NETQ_INVENTORY must point to the protected NETQ cleanup inventory")
        }
        val inventory = NetQCleanupInventory.forPath(inventoryPath)

        val runIds = inventory.runIds()
        if (runIds.size != 1) {
            fail("expected exactly one prepared inventory run, found ${runIds.size}")
        }
        val runId = runIds.single()
        assertEquals("prepared", inventory.runState(runId))
        assertTrue(inventory.outstandingResources(runId).isEmpty())
        assertTrue(inventory.identities(runId).isEmpty())

        val labels = inventory.plannedIdentityLabels(runId)
        if (labels.size != 2) {
            fail("expected exactly two planned test identity labels, found ${labels.size}")
        }
        labels.forEach { label ->
            assertTrue(label.startsWith(NETQ_LABEL_PREFIX))
        }

        val qualified = mutableListOf<NetQQualifiedIdentity>()
        val createdEndpoints = mutableMapOf<UUID, UUID>()
        val deletedEndpoints = mutableSetOf<UUID>()
        val recordedLinks = mutableMapOf<UUID, List<UUID>>()
        val revokedLinks = mutableSetOf<UUID>()
        val recordedDeliveries = mutableMapOf<UUID, NetQRecordedDelivery>()
        val recordedPackets = mutableSetOf<UUID>()
        val linkCodesByOwner = mutableMapOf<UUID, Int>()
        val findings = mutableListOf<String>()
        // Outcomes that fail the test after all cases and cleanup have run.
        val unexpected = mutableListOf<String>()
        // Only server-reported expiry; estimates must never release a packet from cleanup.
        val reportedExpiry = mutableMapOf<UUID, Instant>()
        val deletionTotals = mutableMapOf<String, Long>()
        var caseFailure: Throwable? = null
        var cancellation: CancellationException? = null
        val cleanupFailures = mutableListOf<String>()
        // An anomaly may expose unrelated inbound data on a dedicated test identity.
        var mayDeleteIdentities = true
        var sendAttempts = 0

        fun clientFor(nodeId: UUID): ARQSClient =
            qualified.first { it.nodeId == nodeId }.client

        suspend fun attempt(tag: String, block: suspend () -> Unit): Boolean {
            try {
                block()
                return true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                cleanupFailures += "sanitized cleanup failure during $tag"
                return false
            }
        }

        suspend fun cleanupAttempt(tag: String, block: suspend () -> Unit): Boolean =
            try {
                attempt(tag, block)
            } catch (_: CancellationException) {
                cleanupFailures += "sanitized cleanup cancellation during $tag"
                false
            }

        fun errorCategory(error: ARQSError): String = when (error) {
            is ARQSHTTPError -> "http-${error.statusCode}"
            is ARQSConnectionError -> "connection"
            is ARQSProtocolError -> "protocol"
            is ARQSResponseTooLargeError -> "too-large"
            is ARQSInsecureTransportError -> "insecure-transport"
            else -> "unknown"
        }

        suspend fun observeCategory(block: suspend () -> Unit): String {
            return try {
                block()
                "no-error"
            } catch (e: ARQSError) {
                errorCategory(e)
            }
        }

        fun isOutstanding(resourceType: String, resourceId: UUID): Boolean =
            inventory.outstandingResources(runId).any {
                it.type == resourceType && it.id == resourceId.toString()
            }

        suspend fun recordDelivery(deliveryId: UUID, packetId: UUID, recipientNodeId: UUID) {
            if (deliveryId in recordedDeliveries) return
            recordedDeliveries[deliveryId] = NetQRecordedDelivery(deliveryId, packetId, recipientNodeId)
            inventory.addDelivery(
                runId = runId,
                deliveryId = deliveryId.toString(),
                recipientNodeId = recipientNodeId.toString(),
                packetId = packetId.toString(),
            )
        }

        fun flag(finding: String) {
            findings += "UNEXPECTED $finding"
            unexpected += finding
        }

        fun expireTrackedPacket(packetId: UUID) {
            recordedDeliveries.values
                .filter { it.packetId == packetId && isOutstanding("delivery", it.deliveryId) }
                .forEach { inventory.markDeliveryExpired(runId, it.deliveryId.toString(), Instant.now()) }
            if (isOutstanding("packet", packetId)) {
                inventory.markPacketExpired(runId, packetId.toString(), Instant.now())
            }
        }

        // Inventory is written before the request. Anything but an answer or a 4xx is uncertain.
        suspend fun submit(
            kind: NetQSendKind,
            packetId: UUID,
            body: String,
            ttlSeconds: Long? = null,
        ): NetQSendOutcome {
            val from = qualified.first()
            val to = qualified.last()
            val startedAt = Instant.now()
            val estimatedExpiry = ttlSeconds?.let { startedAt.plusSeconds(it).toString() }
            when (kind) {
                NetQSendKind.NEW_ID -> {
                    recordedPackets += packetId
                    inventory.addPacket(
                        runId = runId,
                        packetId = packetId.toString(),
                        fromNodeId = from.nodeId.toString(),
                        toNodeId = to.nodeId.toString(),
                        expiresAt = estimatedExpiry,
                    )
                }
                NetQSendKind.REOPENED_ID -> {
                    reportedExpiry.remove(packetId)
                    inventory.reopenExpiredPacket(runId, packetId.toString(), requireNotNull(estimatedExpiry))
                }
                NetQSendKind.TRACKED_ID -> Unit
            }
            sendAttempts += 1
            val result = try {
                from.client.sendPacket(
                    fromEndpointId = from.defaultEndpointId,
                    toEndpointId = to.defaultEndpointId,
                    body = body,
                    ttlSeconds = ttlSeconds,
                    packetId = packetId,
                )
            } catch (e: ARQSHTTPError) {
                if (!netQIsDefinitiveRejection(e.statusCode)) {
                    mayDeleteIdentities = false
                    throw e
                }
                if (kind != NetQSendKind.TRACKED_ID) {
                    inventory.markPacketRejected(runId, packetId.toString())
                    if (kind == NetQSendKind.NEW_ID) recordedPackets.remove(packetId)
                }
                return NetQSendOutcome.Rejected(netQRejectionCategory(e.statusCode, e.detail.toString()))
            } catch (e: Exception) {
                mayDeleteIdentities = false
                throw e
            }
            val receivedAt = Instant.now()
            if (result.packetId != packetId) {
                mayDeleteIdentities = false
                fail("send response ID did not match the test packet")
            }
            result.deliveryId?.let { recordDelivery(it, packetId, to.nodeId) }
            result.expiresAt?.let {
                reportedExpiry[packetId] = it
                if (isOutstanding("packet", packetId)) {
                    inventory.updatePacketExpiry(runId, packetId.toString(), it.toString())
                }
            }
            return NetQSendOutcome.Answered(result, startedAt, receivedAt)
        }

        suspend fun poll(wait: Int): List<Delivery> {
            val recipient = qualified.last()
            val deliveries = try {
                recipient.client.pollInbox(wait = wait, limit = 10)
            } catch (e: Exception) {
                mayDeleteIdentities = false
                throw e
            }
            if (deliveries.any { it.packet.packetId !in recordedPackets }) {
                mayDeleteIdentities = false
                fail("unexpected delivery observed on a dedicated test identity")
            }
            deliveries.forEach { recordDelivery(it.deliveryId, it.packet.packetId, recipient.nodeId) }
            return deliveries
        }

        // Polls, ACKs every tracked delivery of this packet and records it as acknowledged.
        suspend fun acknowledge(packetId: UUID): List<Delivery> {
            val matching = poll(wait = 5).filter { it.packet.packetId == packetId }
            val related = recordedDeliveries.values.filter { it.packetId == packetId }
            related.filter { isOutstanding("delivery", it.deliveryId) }.forEach {
                qualified.last().client.ackDelivery(it.deliveryId, AckStatus.RECEIVED)
                inventory.markDeliveryAcknowledged(runId, it.deliveryId.toString())
            }
            if (related.isEmpty()) {
                flag("accepted test packet produced no recorded delivery")
            } else if (isOutstanding("packet", packetId)) {
                inventory.markPacketAcknowledged(runId, packetId.toString())
            }
            return matching
        }

        // Waits out a short server-reported expiry; falls back to ACK when that is not possible.
        suspend fun awaitExpiry(packetId: UUID): Boolean {
            val expiry = reportedExpiry[packetId]
            val waitMillis = expiry?.let { Duration.between(Instant.now(), it).toMillis().coerceAtLeast(0) }
            if (waitMillis == null || waitMillis > MAX_TTL_WAIT_MILLIS) {
                flag("short-TTL expiry: incomplete - no expiry within the bounded wait")
                acknowledge(packetId)
                return false
            }
            delay(waitMillis + TTL_EXPIRY_GRACE_MILLIS)
            if (poll(wait = 0).any { it.packet.packetId == packetId }) {
                flag("test packet remained deliverable after its advertised expiry")
                acknowledge(packetId)
                return false
            }
            expireTrackedPacket(packetId)
            return true
        }

        try {
            labels.forEach { label ->
                val enrollmentClient = ARQSClient(
                    NETQ_ORIGIN,
                    transportPolicy = TransportPolicy.REQUIRE_HTTPS,
                    allowLocalHttpAuth = false,
                )
                try {
                    val nodeIdentity: NodeIdentity = enrollmentClient.register(nodeName = label)
                    val enrolled = NetQQualifiedIdentity(
                        label = label,
                        nodeId = nodeIdentity.nodeId,
                        client = enrollmentClient,
                        defaultEndpointId = nodeIdentity.defaultEndpointId,
                    )
                    qualified += enrolled
                    inventory.recordIdentity(
                        runId = runId,
                        label = label,
                        nodeId = nodeIdentity.nodeId.toString(),
                        apiKey = nodeIdentity.apiKey,
                        defaultEndpointId = nodeIdentity.defaultEndpointId.toString(),
                    )
                    enrolled.inventoryRecorded = true
                } catch (e: Exception) {
                    if (qualified.none { it.client === enrollmentClient }) enrollmentClient.close()
                    throw e
                }
            }
            assertEquals(2, qualified.size)
            findings += "enrollment: two dedicated identities measured"

            val first = qualified.first()
            val second = qualified.last()

            qualified.forEach { identity ->
                val endpoint = identity.client.createEndpoint(endpointName = "${identity.label}-endpoint")
                createdEndpoints[identity.nodeId] = endpoint.endpointId
                inventory.addEndpoint(
                    runId = runId,
                    nodeId = identity.nodeId.toString(),
                    endpointId = endpoint.endpointId.toString(),
                )
            }
            findings += "endpoint creation: measured"

            for ((nodeId, endpointId) in createdEndpoints) {
                attempt("delete-endpoint-$endpointId") {
                    clientFor(nodeId).deleteEndpoint(endpointId)
                    deletedEndpoints += endpointId
                    if (isOutstanding("endpoint", endpointId)) {
                        inventory.markEndpointDeleted(runId, nodeId.toString(), endpointId.toString())
                    }
                }
            }
            findings += "endpoint removal: measured"

            val linkCode = first.client.requestLinkCode(first.defaultEndpointId, LinkMode.BIDIRECTIONAL)
            val requestedMode = linkCode.requestedMode.name.lowercase()
            linkCodesByOwner[first.nodeId] = (linkCodesByOwner[first.nodeId] ?: 0) + 1
            inventory.addLinkCode(
                runId = runId,
                linkCodeId = linkCode.linkCodeId.toString(),
                sourceEndpointId = first.defaultEndpointId.toString(),
                requestedMode = requestedMode,
                expiresAt = linkCode.expiresAt.toString(),
            )
            assertEquals(LinkMode.BIDIRECTIONAL, linkCode.requestedMode)
            assertTrue(linkCode.expiresAt.isAfter(linkCode.createdAt))

            val link = second.client.redeemLinkCode(linkCode.code, second.defaultEndpointId)
            inventory.addLink(
                runId = runId,
                linkId = link.linkId.toString(),
                ownerNodeIds = listOf(first.nodeId.toString(), second.nodeId.toString()),
            )
            val expectedEndpoints =
                link.endpointAId == first.defaultEndpointId ||
                link.endpointBId == first.defaultEndpointId
            val expectedPeerEndpoint =
                link.endpointAId == second.defaultEndpointId ||
                link.endpointBId == second.defaultEndpointId
            if (!expectedEndpoints || !expectedPeerEndpoint) {
                mayDeleteIdentities = false
                fail("redeemed link does not match the two dedicated test endpoints")
            }
            recordedLinks[link.linkId] = listOf(first.nodeId, second.nodeId)
            assertEquals("bidirectional", link.mode)
            assertEquals("active", link.status)
            inventory.markLinkCodeUsed(runId, linkCode.linkCodeId.toString())
            findings += "link mode and expiry: measured"

            // Duplicate and conflicting content, both while the packet is still retained.
            val duplicatePacketId = UUID.randomUUID()
            val duplicateBody = "netq duplicate retry"
            // Deliberately ignore the first answer, then retry with the same packet ID and body.
            val original = submit(NetQSendKind.NEW_ID, duplicatePacketId, duplicateBody)
            if (original is NetQSendOutcome.Rejected) {
                flag("duplicate case: new packet rejected ${original.category}")
            } else {
                when (val retry = submit(NetQSendKind.TRACKED_ID, duplicatePacketId, duplicateBody)) {
                    is NetQSendOutcome.Rejected -> flag("identical resend: ${retry.category}")
                    is NetQSendOutcome.Answered ->
                        if (retry.result.result == "duplicate") {
                            findings += "duplicate after simulated lost response: duplicate"
                        } else {
                            flag("identical resend: result=${retry.result.result}")
                        }
                }
                when (val conflict = submit(NetQSendKind.TRACKED_ID, duplicatePacketId, "netq conflicting content")) {
                    is NetQSendOutcome.Rejected -> {
                        findings += "same packet ID, different content: ${conflict.category}"
                        if (!conflict.category.startsWith("http-409")) flag("conflict category ${conflict.category}")
                    }
                    is NetQSendOutcome.Answered ->
                        flag("same packet ID, different content: result=${conflict.result.result}")
                }
                val echoed = acknowledge(duplicatePacketId)
                if (echoed.any { it.packet.body != duplicateBody }) {
                    flag("retained packet content changed after conflicting resend")
                }
            }

            // Short TTL, identical resend after expiry, then the same body under a new ID.
            val ttlPacketId = UUID.randomUUID()
            val ttlBody = "netq short ttl"
            when (val ttlSend = submit(NetQSendKind.NEW_ID, ttlPacketId, ttlBody, ttlSeconds = 1)) {
                is NetQSendOutcome.Rejected -> flag("short-TTL send: ${ttlSend.category}")
                is NetQSendOutcome.Answered -> {
                    findings += "short TTL: " + netQTtlFinding(
                        1, ttlSend.requestStartedAt, ttlSend.responseReceivedAt, ttlSend.result.expiresAt,
                    )
                    val window = netQTtlWindow(
                        1, ttlSend.requestStartedAt, ttlSend.responseReceivedAt, ttlSend.result.expiresAt,
                    )
                    if (window != NetQTtlWindow.AS_REQUESTED) flag("short-TTL expiry window ${window.name.lowercase()}")
                    if (awaitExpiry(ttlPacketId)) {
                        findings += "short-TTL expiry: no delivery observed after advertised expiry"
                        val resend = submit(NetQSendKind.REOPENED_ID, ttlPacketId, ttlBody, ttlSeconds = 1)
                        when (resend) {
                            is NetQSendOutcome.Rejected -> flag("resend after expiry: ${resend.category}")
                            is NetQSendOutcome.Answered -> {
                                val deliveryId = resend.result.deliveryId
                                findings += "resend after expiry: result=${resend.result.result} " +
                                    "new_delivery_id=${deliveryId != null && deliveryId != ttlSend.result.deliveryId} " +
                                    "expiry_changed=${resend.result.expiresAt != ttlSend.result.expiresAt}"
                                // A retained (duplicate) record reports its already-passed expiry.
                                awaitExpiry(ttlPacketId)
                            }
                        }
                        val freshId = UUID.randomUUID()
                        when (val fresh = submit(NetQSendKind.NEW_ID, freshId, ttlBody, ttlSeconds = 60)) {
                            is NetQSendOutcome.Rejected -> flag("new ID after expiry: ${fresh.category}")
                            is NetQSendOutcome.Answered -> {
                                findings += "new ID after expiry: result=${fresh.result.result}"
                                if (fresh.result.result != "accepted") flag("new ID after expiry was not accepted")
                                acknowledge(freshId)
                            }
                        }
                    }
                }
            }

            // Server-side accounting boundary of the reference limit: exact, then one byte over.
            for (payloadBytes in listOf(NETQ_REFERENCE_PACKET_LIMIT_BYTES, NETQ_REFERENCE_PACKET_LIMIT_BYTES + 1)) {
                val body = netQBodyForPayloadBytes(payloadBytes)
                val packetId = UUID.randomUUID()
                val probe = "packet-size probe payload_bytes=$payloadBytes " +
                    "body_utf8_bytes=${body.toByteArray(StandardCharsets.UTF_8).size} " +
                    "request_json_utf8_bytes=" + packetRequestJsonUtf8Bytes(
                        packetId,
                        first.defaultEndpointId,
                        second.defaultEndpointId,
                        body,
                    )
                when (val sent = submit(NetQSendKind.NEW_ID, packetId, body)) {
                    is NetQSendOutcome.Rejected -> {
                        findings += "$probe outcome=${sent.category}"
                        if (!netQIsSizeCategory(sent.category)) flag("$probe non-size rejection ${sent.category}")
                    }
                    is NetQSendOutcome.Answered -> {
                        val echoed = acknowledge(packetId)
                        if (echoed.size == 1 && echoed.single().packet.body == body) {
                            findings += "$probe outcome=accepted_echo_verified"
                        } else {
                            flag("$probe outcome=accepted_echo_not_verified")
                        }
                    }
                }
            }

            // Requested TTL bounds: the approved seven days, then one very large value.
            for (ttlSeconds in listOf(NETQ_SEVEN_DAY_TTL_SECONDS, NETQ_LARGE_TTL_SECONDS)) {
                val packetId = UUID.randomUUID()
                when (val sent = submit(NetQSendKind.NEW_ID, packetId, "netq ttl bound", ttlSeconds)) {
                    is NetQSendOutcome.Rejected -> {
                        findings += "ttl_seconds=$ttlSeconds rejected ${sent.category}"
                        if (ttlSeconds == NETQ_SEVEN_DAY_TTL_SECONDS) flag("seven-day TTL rejected ${sent.category}")
                    }
                    is NetQSendOutcome.Answered -> {
                        findings += netQTtlFinding(
                            ttlSeconds, sent.requestStartedAt, sent.responseReceivedAt, sent.result.expiresAt,
                        )
                        acknowledge(packetId)
                    }
                }
            }

            findings +=
                "packet inventory records: ${recordedPackets.size} potentially created packets, " +
                    "$sendAttempts send attempts"

            val categories = mutableListOf<String>()
            val unauthenticatedClient = ARQSClient(
                NETQ_ORIGIN,
                apiKey = UUID.randomUUID().toString(),
                transportPolicy = TransportPolicy.REQUIRE_HTTPS,
                allowLocalHttpAuth = false,
            )
            try {
                categories += observeCategory { unauthenticatedClient.listEndpoints() }
            } finally {
                unauthenticatedClient.close()
            }
            categories.filterNot { it in setOf("http-401", "http-403") }.forEach { category ->
                flag("authorization category: $category")
            }
            findings += "sanitized authorization error category: ${categories.single()}"
        } catch (e: CancellationException) {
            cancellation = e
        } catch (e: AssertionError) {
            caseFailure = e
        } catch (e: ARQSError) {
            caseFailure = AssertionError("ARQS operation failed with category ${errorCategory(e)}")
        } catch (e: Exception) {
            caseFailure = AssertionError("qualification failed (${e.javaClass.simpleName})")
        } finally {
            withContext(NonCancellable) {
                // Packets past their server-reported expiry can no longer be ACKed.
                for ((packetId, expiry) in reportedExpiry) {
                    if (expiry.plusMillis(TTL_EXPIRY_GRACE_MILLIS).isBefore(Instant.now())) {
                        cleanupAttempt("record-expiry-$packetId") { expireTrackedPacket(packetId) }
                    }
                }
                for (delivery in recordedDeliveries.values) {
                    if (!isOutstanding("delivery", delivery.deliveryId)) continue
                    cleanupAttempt("ack-delivery-${delivery.deliveryId}") {
                        clientFor(delivery.recipientNodeId).ackDelivery(delivery.deliveryId, AckStatus.RECEIVED)
                        inventory.markDeliveryAcknowledged(runId, delivery.deliveryId.toString())
                    }
                }
                for (packetId in recordedPackets) {
                    val relatedDeliveries = recordedDeliveries.values.filter { it.packetId == packetId }
                    if (isOutstanding("packet", packetId) && relatedDeliveries.isNotEmpty() &&
                        relatedDeliveries.none { isOutstanding("delivery", it.deliveryId) }
                    ) {
                        cleanupAttempt("mark-packet-acknowledged-$packetId") {
                            inventory.markPacketAcknowledged(runId, packetId.toString())
                        }
                    }
                }
                for ((linkId, owners) in recordedLinks) {
                    if (linkId !in revokedLinks) {
                        cleanupAttempt("revoke-link-$linkId") {
                            clientFor(owners.first()).revokeLink(linkId)
                            revokedLinks += linkId
                            if (isOutstanding("link", linkId)) {
                                inventory.markLinkRevoked(runId, linkId.toString())
                            }
                        }
                    }
                }
                for ((nodeId, endpointId) in createdEndpoints) {
                    if (endpointId !in deletedEndpoints) {
                        cleanupAttempt("delete-endpoint-$endpointId") {
                            clientFor(nodeId).deleteEndpoint(endpointId)
                            deletedEndpoints += endpointId
                        }
                    }
                    if (endpointId in deletedEndpoints && isOutstanding("endpoint", endpointId)) {
                        cleanupAttempt("record-endpoint-deletion-$endpointId") {
                            inventory.markEndpointDeleted(runId, nodeId.toString(), endpointId.toString())
                        }
                    }
                }
                if (mayDeleteIdentities) {
                    val unresolvedMessagesOrLinks = inventory.outstandingResources(runId)
                        .any { it.type in setOf("packet", "delivery", "link") }
                    if (unresolvedMessagesOrLinks) {
                        mayDeleteIdentities = false
                        cleanupFailures += "identity deletion deferred while tracked messages or links remain"
                    }
                }
                if (mayDeleteIdentities) {
                    for (identity in qualified) {
                        cleanupAttempt("delete-identity-${identity.nodeId}") {
                            if (!identity.inventoryRecorded) {
                                val alreadyRecorded = try {
                                    inventory.identities(runId).any { it.nodeId == identity.nodeId.toString() }
                                } catch (_: Exception) {
                                    false
                                }
                                if (alreadyRecorded) {
                                    identity.inventoryRecorded = true
                                } else {
                                    try {
                                        inventory.recordIdentity(
                                            runId = runId,
                                            label = identity.label,
                                            nodeId = identity.nodeId.toString(),
                                            apiKey = identity.client.apiKey
                                                ?: throw IllegalStateException("enrollment credential is unavailable"),
                                            defaultEndpointId = identity.defaultEndpointId.toString(),
                                        )
                                        identity.inventoryRecorded = true
                                    } catch (_: Exception) {
                                        val unpersistedDeletion = identity.client.deleteIdentity()
                                        check(
                                            unpersistedDeletion.deleted && unpersistedDeletion.nodeId == identity.nodeId
                                        ) {
                                            "unpersisted identity cleanup could not be verified"
                                        }
                                        findings += "identity deleted after inventory persistence failure"
                                        return@cleanupAttempt
                                    }
                                }
                            }
                            val result = identity.client.deleteIdentity()
                            check(result.deleted) { "identity deletion did not report deleted" }
                            check(result.nodeId == identity.nodeId) { "identity deletion node mismatch" }
                            val recorded = inventory.identity(runId, identity.nodeId.toString())
                            val ownedLinkCodes = linkCodesByOwner[identity.nodeId] ?: 0
                            val expectedEndpointsDeleted = recorded.endpointIds.count {
                                UUID.fromString(it) !in deletedEndpoints
                            }.toLong()
                            check(result.endpointsDeleted == expectedEndpointsDeleted) {
                                "identity deletion endpoint count mismatch"
                            }
                            val identityLinkCount = recordedLinks.values.count { identity.nodeId in it }
                            val identityPacketCount =
                                if (identity.nodeId == qualified.firstOrNull()?.nodeId) recordedPackets.size else 0
                            val identityDeliveryCount = recordedDeliveries.values.count {
                                it.recipientNodeId == identity.nodeId
                            }
                            val identitySendEventCount = if (identity.nodeId == qualified.firstOrNull()?.nodeId) {
                                sendAttempts
                            } else {
                                0
                            }
                            check(result.linksDeleted in 0L..identityLinkCount.toLong()) {
                                "identity deletion link count exceeds this identity's inventory"
                            }
                            check(result.routesDeleted in 0L..(identityLinkCount * 2L)) {
                                "identity deletion route count exceeds this identity's inventory"
                            }
                            check(result.linkCodesDeleted in 0L..ownedLinkCodes.toLong()) {
                                "identity deletion link-code count exceeds this identity's inventory"
                            }
                            check(result.packetsDeleted in 0L..identityPacketCount.toLong()) {
                                "identity deletion packet count exceeds this identity's inventory"
                            }
                            check(result.deliveriesDeleted in 0L..identityDeliveryCount.toLong()) {
                                "identity deletion delivery count exceeds this identity's inventory"
                            }
                            check(result.sendEventsDeleted in 0L..identitySendEventCount.toLong()) {
                                "identity deletion send-event count exceeds this identity's inventory"
                            }
                            val currentTotals = mapOf(
                                "links" to result.linksDeleted,
                                "routes" to result.routesDeleted,
                                "link_codes" to result.linkCodesDeleted,
                                "packets" to result.packetsDeleted,
                                "deliveries" to result.deliveriesDeleted,
                                "send_events" to result.sendEventsDeleted,
                            )
                            val totalLimits = mapOf(
                                "links" to recordedLinks.size.toLong(),
                                "routes" to (recordedLinks.size * 2L),
                                "link_codes" to linkCodesByOwner.values.sumOf { it.toLong() },
                                "packets" to recordedPackets.size.toLong(),
                                "deliveries" to recordedDeliveries.size.toLong(),
                                "send_events" to sendAttempts.toLong(),
                            )
                            currentTotals.forEach { (resource, count) ->
                                val total = (deletionTotals[resource] ?: 0L) + count
                                check(total <= totalLimits.getValue(resource)) {
                                    "identity deletion $resource total exceeds the cleanup inventory"
                                }
                                deletionTotals[resource] = total
                            }
                            inventory.markIdentityDeleted(
                                runId = runId,
                                nodeId = identity.nodeId.toString(),
                                confirmation = NetQIdentityDeletionConfirmation(
                                    deleted = true,
                                    nodeId = identity.nodeId.toString(),
                                    endpointsDeleted = result.endpointsDeleted,
                                    linkCodesDeleted = result.linkCodesDeleted,
                                ),
                            )
                            findings +=
                                "identity deletion ${identity.label}: endpoints=${result.endpointsDeleted}," +
                                    "links=${result.linksDeleted},routes=${result.routesDeleted}," +
                                    "codes=${result.linkCodesDeleted},packets=${result.packetsDeleted}," +
                                    "deliveries=${result.deliveriesDeleted},send-events=${result.sendEventsDeleted}"
                        }
                    }
                }
                for (identity in qualified) {
                    cleanupAttempt("close-client-${identity.label}") {
                        identity.client.close()
                    }
                }
                cleanupAttempt("record-run-state") {
                    val outstanding = inventory.outstandingResources(runId).size
                    if (
                        cleanupFailures.isEmpty() &&
                        qualified.size == 2 &&
                        inventory.plannedIdentityLabels(runId).isEmpty() &&
                        outstanding == 0
                    ) {
                        inventory.updateRunState(runId, "complete")
                    } else {
                        inventory.updateRunState(runId, "cleanup_required")
                        findings += "cleanup required: outstanding=$outstanding " +
                            "identity_deletion_skipped=${!mayDeleteIdentities}"
                    }
                }
                if (findings.isNotEmpty()) {
                    System.out.println(findings.joinToString("\n"))
                }
            }
        }

        if (cleanupFailures.isNotEmpty()) {
            val cleanupError = AssertionError(
                cleanupFailures.joinToString("; ") +
                    "; outstanding cleanup: ${inventory.outstandingResources(runId).size}" +
                    (caseFailure?.let { "; case failure: ${it.message}" } ?: "") +
                    unexpected.joinToString("") { "; unexpected: $it" },
            )
            val interrupted = cancellation
            if (interrupted == null) throw cleanupError
            interrupted.addSuppressed(cleanupError)
        }
        cancellation?.let { throw it }
        caseFailure?.let { failure ->
            throw AssertionError(
                "${failure.message}; outstanding cleanup: ${inventory.outstandingResources(runId).size}",
                failure,
            )
        }
        val remaining = inventory.outstandingResources(runId)
        if (remaining.isNotEmpty()) {
            fail("outstanding cleanup remains: ${remaining.size}")
        }
        if (unexpected.isNotEmpty()) {
            fail("unexpected outcomes: ${unexpected.joinToString("; ")}")
        }
    }
}
