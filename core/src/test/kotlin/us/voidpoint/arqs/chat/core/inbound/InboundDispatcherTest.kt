package us.voidpoint.arqs.chat.core.inbound

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.ports.LinkOffer
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.SubmissionReceipt
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import java.util.Base64
import java.util.UUID

class InboundDispatcherTest {

    private fun <T> await(block: suspend () -> T): T = kotlinx.coroutines.runBlocking { block() }

    private class FakeTransport(var deliveries: List<Delivery> = emptyList()) : TransportPort {
        val acked = mutableListOf<UUID>()
        var pollFailure: TransportFailure? = null
        var ackFailure: TransportFailure? = null
        var polls = 0
        var lastLimit = 0
        var largestLimit = Int.MAX_VALUE
        /** A delivery the client library cannot decode; any response holding it fails whole. */
        var unreadable: UUID? = null

        override suspend fun poll(waitSeconds: Int, limit: Int): TransportResult<List<Delivery>> {
            polls++
            lastLimit = limit
            if (limit > largestLimit) return TransportResult.Failed(TransportFailure.Oversize)
            unreadable?.let { bad ->
                val waiting = deliveries.filterNot { it.id in acked }
                return if (waiting.take(limit).any { it.id == bad }) TransportResult.Failed(TransportFailure.Invalid)
                else TransportResult.Ok(waiting.take(limit))
            }
            return pollFailure?.let { TransportResult.Failed(it) } ?: TransportResult.Ok(deliveries)
        }

        override suspend fun ackReceived(deliveryId: UUID): TransportResult<Unit> {
            ackFailure?.let { return TransportResult.Failed(it) }
            acked += deliveryId
            return TransportResult.Ok(Unit)
        }

        override suspend fun submit(packet: CarrierPacket): TransportResult<SubmissionReceipt> = error("unused")
        override suspend fun requestLink(endpoint: UUID): TransportResult<LinkOffer> = error("unused")
        override suspend fun redeemLink(code: String, endpoint: UUID): TransportResult<RouteLink> = error("unused")
        override suspend fun listLinks(): TransportResult<List<RouteLink>> = error("unused")
        override suspend fun revokeLink(id: UUID): TransportResult<Unit> = error("unused")
    }

    private fun delivery(
        bytes: ByteArray = byteArrayOf(1, 2, 3),
        body: String = Base64.getEncoder().encodeToString(bytes),
        headers: Map<String, String> = CarrierEnvelope.REQUIRED_HEADERS,
        version: Int = 1,
    ) = Delivery(
        UUID.randomUUID(),
        CarrierPacket(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), version, body, headers, null),
    )

    @Test
    fun onlyReleaseDispositionsAreAcknowledged() {
        val releases = AckReason.values().map { InboundDisposition.Release(it) }
        val retains = RetainReason.values().map { InboundDisposition.Retain(it) }
        val all = releases + retains
        val transport = FakeTransport(all.indices.map { delivery(byteArrayOf(it.toByte())) })
        val dispatcher = InboundDispatcher(transport, { bytes, _ -> all[bytes[0].toInt()] })

        val report = await { dispatcher.pollOnce(0) } as PollReport.Processed

        assertEquals(all, report.deliveries.map { it.disposition })
        assertEquals(transport.deliveries.take(releases.size).map { it.id }, transport.acked)
    }

    @Test
    fun envelopeBytesReachAcceptanceExactlyAndBeforeAck() {
        val bytes = ByteArray(257) { it.toByte() }
        val transport = FakeTransport(listOf(delivery(bytes)))
        var seen: ByteArray? = null
        var route: PacketRoute? = null
        val dispatcher = InboundDispatcher(transport, { envelope, endpoints ->
            assertTrue("ACK must follow acceptance", transport.acked.isEmpty())
            seen = envelope
            route = endpoints
            InboundDisposition.Release(AckReason.Committed)
        })

        await { dispatcher.pollOnce(0) }

        assertArrayEquals(bytes, seen)
        val packet = transport.deliveries.single().packet
        assertEquals(PacketRoute(packet.from, packet.to), route)
        assertEquals(1, transport.acked.size)
    }

    @Test
    fun thrownAcceptanceRetainsAndDoesNotBlockLaterDeliveries() {
        val transport = FakeTransport(listOf(delivery(byteArrayOf(0)), delivery(byteArrayOf(1))))
        val dispatcher = InboundDispatcher(transport, { bytes, _ ->
            if (bytes[0].toInt() == 0) throw IllegalStateException("disk")
            InboundDisposition.Release(AckReason.Committed)
        })

        val report = await { dispatcher.pollOnce(0) } as PollReport.Processed

        assertEquals(InboundDisposition.Retain(RetainReason.Transient), report.deliveries[0].disposition)
        assertEquals(listOf(transport.deliveries[1].id), transport.acked)
    }

    @Test
    fun identityLossStopsTheBatchAndAllLaterPolls() {
        val transport = FakeTransport(listOf(delivery(), delivery()))
        var calls = 0
        val dispatcher = InboundDispatcher(transport, { _, _ -> calls++; InboundDisposition.IdentityLost })

        assertEquals(PollReport.IdentityLost, await { dispatcher.pollOnce(0) })
        assertEquals(PollReport.IdentityLost, await { dispatcher.pollOnce(0) })

        assertEquals(1, calls)
        assertEquals(1, transport.polls)
        assertTrue(transport.acked.isEmpty())
    }

    @Test
    fun recordedIdentityLossPreventsPollingEvenForInvalidCarriers() {
        val transport = FakeTransport(listOf(delivery(version = 2)))
        val lost = object : InboundAcceptance {
            override fun accept(envelope: ByteArray, route: PacketRoute): InboundDisposition = error("must not run")
            override fun identityLost() = true
        }

        assertEquals(PollReport.IdentityLost, await { InboundDispatcher(transport, lost).pollOnce(0) })
        assertEquals(0, transport.polls)
        assertTrue(transport.acked.isEmpty())
    }

    @Test
    fun failedAckIsReportedAndRedeliveryIsAcknowledgedLater() {
        val transport = FakeTransport(listOf(delivery()))
        transport.ackFailure = TransportFailure.Uncertain
        val dispatcher = InboundDispatcher(transport, { _, _ -> InboundDisposition.Release(AckReason.Duplicate) })

        assertFalse((await { dispatcher.pollOnce(0) } as PollReport.Processed).deliveries.single().acknowledged)
        transport.ackFailure = null
        assertTrue((await { dispatcher.pollOnce(0) } as PollReport.Processed).deliveries.single().acknowledged)
    }

    @Test
    fun pollFailureProcessesNothing() {
        val transport = FakeTransport(listOf(delivery()))
        transport.pollFailure = TransportFailure.Temporary
        val dispatcher = InboundDispatcher(transport, { _, _ -> error("must not run") })

        assertEquals(PollReport.PollFailed(TransportFailure.Temporary, null), await { dispatcher.pollOnce(0) })
        assertTrue(transport.acked.isEmpty())
    }

    @Test
    fun invalidCarriersAreRejectedWithoutReachingAcceptance() {
        val headers = CarrierEnvelope.REQUIRED_HEADERS
        val invalid = buildList {
            add(delivery(version = 2))
            add(delivery(body = ""))
            add(delivery(body = "not base64!"))
            add(delivery(body = "AQI")) // unpadded
            add(delivery(body = "AQ==\n"))
            add(delivery(body = "AR==")) // non-canonical trailing bits
            for (key in headers.keys) {
                add(delivery(headers = headers - key))
                add(delivery(headers = headers + (key to "other")))
            }
        }
        val transport = FakeTransport(invalid)
        val dispatcher = InboundDispatcher(transport, { _, _ -> error("must not run") }, InboundLimits(maxBatch = 100, initialBatch = 100))

        val report = await { dispatcher.pollOnce(0) } as PollReport.Processed

        assertTrue(report.deliveries.all { it.disposition == InboundDisposition.Release(AckReason.Rejected) })
        assertEquals(invalid.size, transport.acked.size)
    }

    @Test
    fun unknownHeadersAreIgnoredAndSizeIsBounded() {
        val limits = InboundLimits(maxEnvelopeBytes = 3)
        val extra = delivery(headers = CarrierEnvelope.REQUIRED_HEADERS + ("x-extra" to "1"))
        assertArrayEquals(byteArrayOf(1, 2, 3), CarrierEnvelope.envelopeOf(extra.packet, limits))
        assertNull(CarrierEnvelope.envelopeOf(delivery(byteArrayOf(1, 2, 3, 4)).packet, limits))
        assertNull(CarrierEnvelope.envelopeOf(delivery(ByteArray(300)).packet, limits))
    }

    @Test
    fun batchIsCapped() {
        val transport = FakeTransport(List(5) { delivery() })
        val dispatcher = InboundDispatcher(
            transport, { _, _ -> InboundDisposition.Release(AckReason.Committed) }, InboundLimits(maxBatch = 2),
        )

        await { dispatcher.pollOnce(0) }

        assertEquals(2, transport.acked.size)
    }

    private val release = InboundAcceptance { _, _ -> InboundDisposition.Release(AckReason.Committed) }
    private val retain = InboundAcceptance { _, _ -> InboundDisposition.Retain(RetainReason.Transient) }

    private fun limits(dispatcher: InboundDispatcher, transport: FakeTransport, polls: Int): List<Int> =
        List(polls) {
            await { dispatcher.pollOnce(0) }
            transport.lastLimit
        }

    @Test
    fun batchStartsModestAndGrowsToTheServerMaximumOnlyWhileRetainedPacketsFillIt() {
        val transport = FakeTransport(List(300) { delivery() })

        assertEquals(listOf(16, 16, 16), limits(InboundDispatcher(transport, release), transport, 3))
        assertEquals(listOf(16, 32, 64, 128, 200, 200), limits(InboundDispatcher(transport, retain), transport, 6))

        // A short batch hides nothing, so there is nothing to grow for.
        transport.deliveries = List(3) { delivery() }
        assertEquals(listOf(16, 16), limits(InboundDispatcher(transport, retain), transport, 2))
    }

    @Test
    fun oversizeAndTimeoutShrinkTheBatchWhichThenRecovers() {
        for (failure in listOf(TransportFailure.Oversize, TransportFailure.Temporary, TransportFailure.Uncertain)) {
            val transport = FakeTransport(List(16) { delivery() })
            val dispatcher = InboundDispatcher(transport, release)
            transport.pollFailure = failure
            assertEquals(listOf(16, 8, 4, 2, 1, 1), limits(dispatcher, transport, 6))
            transport.pollFailure = null
            assertEquals(listOf(1, 1, 2, 4, 8, 16), limits(dispatcher, transport, 6))
        }
        val transport = FakeTransport()
        transport.pollFailure = TransportFailure.RateLimited
        assertEquals(listOf(16, 16), limits(InboundDispatcher(transport, release), transport, 2))
    }

    @Test
    fun retainedBacklogNeverPinsTheBatchAtAFailingSize() {
        // 100 retained packets at the head, a response cap that only fits 120, a new packet behind.
        val transport = FakeTransport(List(100) { delivery(byteArrayOf(0)) } + delivery(byteArrayOf(1)))
        transport.largestLimit = 120
        val dispatcher = InboundDispatcher(transport, { bytes, _ ->
            if (bytes[0].toInt() == 0) retain.accept(bytes, PacketRoute(UUID(0, 0), UUID(0, 0)))
            else InboundDisposition.Release(AckReason.Committed)
        })

        limits(dispatcher, transport, 12)

        assertTrue(transport.acked.contains(transport.deliveries.last().id))
    }

    @Test
    fun memoryExhaustionShrinksTheBatchInsteadOfEscaping() {
        val transport = FakeTransport(List(16) { delivery() })
        var exhausted = true
        val dispatcher = InboundDispatcher(transport, { _, _ ->
            if (exhausted) throw OutOfMemoryError("injected")
            InboundDisposition.Release(AckReason.Committed)
        })

        assertEquals(PollReport.PollFailed(TransportFailure.Oversize, null), await { dispatcher.pollOnce(0) })
        assertTrue(transport.acked.isEmpty())
        exhausted = false
        assertEquals(listOf(8), limits(dispatcher, transport, 1))
        assertEquals(8, transport.acked.size)
    }

    @Test
    fun whatIsBeforeAnUnreadableDeliveryStillArrives() {
        val transport = FakeTransport(List(16) { delivery() })
        transport.unreadable = transport.deliveries[5].id
        val dispatcher = InboundDispatcher(transport, release)

        val reports = List(12) { await { dispatcher.pollOnce(0) } }

        assertEquals(transport.deliveries.take(5).map { it.id }, transport.acked)
        // The unreadable one is never acknowledged, and is reported as stuck rather than as success.
        assertEquals(PollReport.PollFailed(TransportFailure.Invalid, null, stuck = true), reports.last())
    }

    @Test
    fun onlyARepeatedFailureToReadOneDeliveryIsCalledStuck() {
        val transport = FakeTransport(listOf(delivery()))
        val dispatcher = InboundDispatcher(transport, release, InboundLimits(initialBatch = 1))
        fun stuck() = (await { dispatcher.pollOnce(0) } as PollReport.PollFailed).stuck

        transport.unreadable = transport.deliveries[0].id
        assertEquals(listOf(false, false, true), List(3) { stuck() })
        transport.unreadable = null
        assertTrue(await { dispatcher.pollOnce(0) } is PollReport.Processed)
    }

    @Test
    fun profileRevisionsAreMonotonic() {
        assertEquals(ProfileDecision.Apply, decideProfile(0, null, 0, "a"))
        assertEquals(ProfileDecision.Apply, decideProfile(1, "a", 2, "b"))
        assertEquals(ProfileDecision.NoOp, decideProfile(2, "b", 2, "b"))
        assertEquals(ProfileDecision.Conflict, decideProfile(2, "b", 2, "c"))
        assertEquals(ProfileDecision.Stale, decideProfile(2, "b", 1, "a"))
    }
}
