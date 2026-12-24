package us.voidpoint.arqs.chat.runtime.qualification.net

import us.voidpoint.arqs.ARQSClient
import us.voidpoint.arqs.ARQSConnectionError
import us.voidpoint.arqs.ARQSError
import us.voidpoint.arqs.ARQSHTTPError
import us.voidpoint.arqs.ARQSInsecureTransportError
import us.voidpoint.arqs.ARQSProtocolError
import us.voidpoint.arqs.ARQSResponseTooLargeError
import us.voidpoint.arqs.AckStatus
import us.voidpoint.arqs.LinkMode
import us.voidpoint.arqs.NodeIdentity
import us.voidpoint.arqs.TransportPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

// The pinned server rejects oversize packets with 400 and this detail, not only 413.
private fun isSizeRejection(error: ARQSHTTPError): Boolean =
    error.statusCode == 413 ||
        (error.statusCode == 400 && error.detail.toString().contains("exceeds max packet bytes"))

private fun packetBodyForBytes(size: Int): String = "x".repeat(size)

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

        val bodies = listOf(262_144, 262_145).map(::packetBodyForBytes)
        assertEquals(listOf(262_144, 262_145), bodies.map { it.toByteArray(StandardCharsets.UTF_8).size })
        val jsonBytes = bodies.map { body ->
            packetRequestJsonUtf8Bytes(packetId, fromEndpointId, toEndpointId, body)
        }
        assertTrue(jsonBytes.zip(bodies).all { (requestBytes, body) ->
            requestBytes > body.toByteArray(StandardCharsets.UTF_8).size
        })
        assertEquals(1, jsonBytes.last() - jsonBytes.first())
        assertEquals(listOf(262_365, 262_366), jsonBytes)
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

            val duplicatePacketId = UUID.randomUUID()
            val duplicateBody = "netq duplicate retry"
            recordedPackets += duplicatePacketId
            inventory.addPacket(
                runId = runId,
                packetId = duplicatePacketId.toString(),
                fromNodeId = first.nodeId.toString(),
                toNodeId = second.nodeId.toString(),
            )
            sendAttempts += 1
            // Deliberately ignore the first response, then retry with the same packet ID and body.
            try {
                first.client.sendPacket(
                    fromEndpointId = first.defaultEndpointId,
                    toEndpointId = second.defaultEndpointId,
                    body = duplicateBody,
                    packetId = duplicatePacketId,
                )
            } catch (e: Exception) {
                mayDeleteIdentities = false
                throw e
            }
            sendAttempts += 1
            val duplicateSend = try {
                first.client.sendPacket(
                    fromEndpointId = first.defaultEndpointId,
                    toEndpointId = second.defaultEndpointId,
                    body = duplicateBody,
                    packetId = duplicatePacketId,
                )
            } catch (e: Exception) {
                mayDeleteIdentities = false
                throw e
            }
            duplicateSend.deliveryId?.let { recordDelivery(it, duplicatePacketId, second.nodeId) }
            assertEquals(duplicatePacketId, duplicateSend.packetId)
            assertEquals("duplicate", duplicateSend.result)

            val duplicateDeliveries = second.client.pollInbox(wait = 5, limit = 10)
            for (delivery in duplicateDeliveries) {
                if (delivery.packet.packetId != duplicatePacketId) {
                    mayDeleteIdentities = false
                    fail("unexpected delivery observed on a dedicated test identity")
                }
                recordDelivery(delivery.deliveryId, duplicatePacketId, second.nodeId)
                second.client.ackDelivery(delivery.deliveryId, AckStatus.RECEIVED)
                inventory.markDeliveryAcknowledged(runId, delivery.deliveryId.toString())
            }
            if (recordedDeliveries.values.none { it.packetId == duplicatePacketId }) {
                mayDeleteIdentities = false
                fail("accepted test packet produced no recorded delivery")
            }
            inventory.markPacketAcknowledged(runId, duplicatePacketId.toString())
            findings += "duplicate after simulated lost response: measured"

            val ttlPacketId = UUID.randomUUID()
            val ttlRequestStartedAt = Instant.now()
            val expectedTtlExpiry = ttlRequestStartedAt.plusSeconds(1)
            recordedPackets += ttlPacketId
            inventory.addPacket(
                runId = runId,
                packetId = ttlPacketId.toString(),
                fromNodeId = first.nodeId.toString(),
                toNodeId = second.nodeId.toString(),
                expiresAt = expectedTtlExpiry.toString(),
            )
            sendAttempts += 1
            val ttlSend = try {
                first.client.sendPacket(
                    fromEndpointId = first.defaultEndpointId,
                    toEndpointId = second.defaultEndpointId,
                    body = "netq short ttl",
                    ttlSeconds = 1,
                    packetId = ttlPacketId,
                )
            } catch (e: Exception) {
                mayDeleteIdentities = false
                throw e
            }
            val ttlResponseReceivedAt = Instant.now()
            ttlSend.deliveryId?.let { recordDelivery(it, ttlPacketId, second.nodeId) }
            val ttlExpiryResult = ttlSend.expiresAt
            if (ttlExpiryResult == null) mayDeleteIdentities = false
            assertNotNull(ttlExpiryResult)
            val ttlExpiry = requireNotNull(ttlExpiryResult)
            inventory.updatePacketExpiry(runId, ttlPacketId.toString(), ttlExpiry.toString())

            val ttlFromRequestStartMillis = Duration.between(ttlRequestStartedAt, ttlExpiry).toMillis()
            val ttlRequestDurationMillis = Duration.between(ttlRequestStartedAt, ttlResponseReceivedAt).toMillis()
            val maxExpectedTtlMillis = ttlRequestDurationMillis + 1_000L
            findings += "short-TTL advertised expiry: ${ttlFromRequestStartMillis}ms from request start"
            val ttlWaitMillis = Duration.between(Instant.now(), ttlExpiry).toMillis().coerceAtLeast(0)
            val ttlWindowMatchesRequest =
                ttlFromRequestStartMillis in 0..maxExpectedTtlMillis
            if (!ttlWindowMatchesRequest) {
                findings += "short-TTL expiry: incomplete - reported expiry is outside the requested TTL window"
                cleanupFailures += "reported TTL is inconsistent with the one-second request"
                mayDeleteIdentities = false
            }
            if (ttlWaitMillis > MAX_TTL_WAIT_MILLIS) {
                findings += "short-TTL expiry: incomplete - reported expiry exceeds bounded wait"
                cleanupFailures += "TTL expiry exceeds the bounded live-test wait"
                mayDeleteIdentities = false
            }
            if (!ttlWindowMatchesRequest || ttlWaitMillis > MAX_TTL_WAIT_MILLIS) {
                mayDeleteIdentities = false
            } else {
                delay(ttlWaitMillis + TTL_EXPIRY_GRACE_MILLIS)
                val afterExpiry = second.client.pollInbox(wait = 0, limit = 10)
                if (afterExpiry.any { it.packet.packetId !in recordedPackets }) {
                    mayDeleteIdentities = false
                    fail("unexpected delivery observed on a dedicated test identity")
                }
                val lateDelivery = afterExpiry.firstOrNull { it.packet.packetId == ttlPacketId }
                if (lateDelivery != null) {
                    recordDelivery(lateDelivery.deliveryId, ttlPacketId, second.nodeId)
                    second.client.ackDelivery(lateDelivery.deliveryId, AckStatus.RECEIVED)
                    inventory.markDeliveryAcknowledged(runId, lateDelivery.deliveryId.toString())
                    inventory.markPacketAcknowledged(runId, ttlPacketId.toString())
                    fail("test packet remained deliverable after its advertised expiry")
                }
                recordedDeliveries.values
                    .filter { it.packetId == ttlPacketId && isOutstanding("delivery", it.deliveryId) }
                    .forEach { inventory.markDeliveryExpired(runId, it.deliveryId.toString(), Instant.now()) }
                inventory.markPacketExpired(runId, ttlPacketId.toString(), Instant.now())
                findings += "short-TTL expiry: no delivery observed after advertised expiry"
            }

            for (bodySizeBytes in listOf(262_144, 262_145)) {
                val body = packetBodyForBytes(bodySizeBytes)
                val bodyUtf8Bytes = body.toByteArray(StandardCharsets.UTF_8).size
                assertEquals(bodySizeBytes, bodyUtf8Bytes)
                val packetId = UUID.randomUUID()
                val requestJsonUtf8Bytes = packetRequestJsonUtf8Bytes(
                    packetId = packetId,
                    fromEndpointId = first.defaultEndpointId,
                    toEndpointId = second.defaultEndpointId,
                    body = body,
                )
                recordedPackets += packetId
                inventory.addPacket(
                    runId = runId,
                    packetId = packetId.toString(),
                    fromNodeId = first.nodeId.toString(),
                    toNodeId = second.nodeId.toString(),
                )
                sendAttempts += 1
                val boundarySend = try {
                    first.client.sendPacket(
                        fromEndpointId = first.defaultEndpointId,
                        toEndpointId = second.defaultEndpointId,
                        body = body,
                        packetId = packetId,
                    )
                } catch (e: ARQSHTTPError) {
                    if (!isSizeRejection(e)) {
                        mayDeleteIdentities = false
                        throw e
                    }
                    inventory.markPacketRejected(runId, packetId.toString())
                    recordedPackets.remove(packetId)
                    findings +=
                        "packet-size probe body_utf8_bytes=$bodyUtf8Bytes " +
                            "request_json_utf8_bytes=$requestJsonUtf8Bytes outcome=http-${e.statusCode}-size"
                    continue
                } catch (e: Exception) {
                    mayDeleteIdentities = false
                    throw e
                }
                if (boundarySend.packetId != packetId) {
                    mayDeleteIdentities = false
                    fail("packet-size response ID did not match the test packet")
                }
                boundarySend.deliveryId?.let { recordDelivery(it, packetId, second.nodeId) }

                val deliveries = try {
                    second.client.pollInbox(wait = 5, limit = 10)
                } catch (e: Exception) {
                    mayDeleteIdentities = false
                    throw e
                }
                val matchingDeliveries = deliveries.filter { it.packet.packetId == packetId }
                if (deliveries.any { it.packet.packetId != packetId }) {
                    mayDeleteIdentities = false
                    fail("unexpected delivery observed on a dedicated test identity")
                }
                matchingDeliveries.forEach { delivery ->
                    recordDelivery(delivery.deliveryId, packetId, second.nodeId)
                    second.client.ackDelivery(delivery.deliveryId, AckStatus.RECEIVED)
                    inventory.markDeliveryAcknowledged(runId, delivery.deliveryId.toString())
                }
                recordedDeliveries.values
                    .filter { it.packetId == packetId && isOutstanding("delivery", it.deliveryId) }
                    .forEach { delivery ->
                        second.client.ackDelivery(delivery.deliveryId, AckStatus.RECEIVED)
                        inventory.markDeliveryAcknowledged(runId, delivery.deliveryId.toString())
                    }
                assertEquals("accepted boundary packet must have one matching delivery", 1, matchingDeliveries.size)
                assertEquals(body, matchingDeliveries.single().packet.body)
                assertEquals(
                    bodyUtf8Bytes,
                    requireNotNull(matchingDeliveries.single().packet.body)
                        .toByteArray(StandardCharsets.UTF_8)
                        .size,
                )
                inventory.markPacketAcknowledged(runId, packetId.toString())
                findings +=
                    "packet-size probe body_utf8_bytes=$bodyUtf8Bytes " +
                        "request_json_utf8_bytes=$requestJsonUtf8Bytes outcome=accepted_echo_verified"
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
            categories.forEach { category ->
                assertTrue(
                    "unexpected sanitized authorization category: $category",
                    category in setOf("http-401", "http-403"),
                )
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
                if (findings.isNotEmpty()) {
                    System.out.println(findings.joinToString("\n"))
                }
                if (
                    cleanupFailures.isEmpty() &&
                    qualified.size == 2 &&
                    inventory.plannedIdentityLabels(runId).isEmpty() &&
                    inventory.outstandingResources(runId).isEmpty()
                ) {
                    inventory.updateRunState(runId, "complete")
                }
            }
        }

        if (cleanupFailures.isNotEmpty()) {
            val cleanupError = AssertionError(cleanupFailures.joinToString("; "))
            val interrupted = cancellation
            if (interrupted == null) throw cleanupError
            interrupted.addSuppressed(cleanupError)
        }
        cancellation?.let { throw it }
        caseFailure?.let { throw it }
        val remaining = inventory.outstandingResources(runId)
        if (remaining.isNotEmpty()) {
            fail("outstanding cleanup remains: ${remaining.size}")
        }
    }
}
