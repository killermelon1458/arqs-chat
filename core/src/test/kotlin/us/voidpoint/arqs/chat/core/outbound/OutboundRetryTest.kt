package us.voidpoint.arqs.chat.core.outbound

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.Evidence
import us.voidpoint.arqs.chat.contract.MessageId
import us.voidpoint.arqs.chat.contract.SendStatus
import us.voidpoint.arqs.chat.contract.SendText
import us.voidpoint.arqs.chat.core.ports.TransportFailure

private val DELAYS = longArrayOf(30 * SECOND, 2 * MINUTE, 10 * MINUTE, HOUR, 6 * HOUR)

class OutboundRetryTest {
    private val h = Harness()

    private fun drain() = runBlocking { h.engine.drain() }

    private fun error(result: Admission<*>) = (result as Admission.Rejected).error.code

    @Test fun admissionIsDurableBeforeAnySubmission() {
        val id = h.send()
        assertTrue(h.transport.submitted.isEmpty())
        assertEquals(SendStatus.Queued, h.message(id).status)
        assertEquals(Evidence.Queued, h.message(id).evidence)
        assertEquals(OutboundState.Pending, h.item(id).state)
        assertNotNull(h.item(id).payload)
    }

    @Test fun failedAdmissionLeavesNothingBehind() {
        h.store.failItemInsert = true
        assertThrows(IllegalStateException::class.java) { h.send() }
        assertTrue(h.store.messages.isEmpty())
        assertTrue(h.store.items.isEmpty())
    }

    @Test fun repeatedSendIsIdempotentAndConflictsAreRejected() {
        val id = h.send("one")
        h.now += SECOND
        val again = h.engine.send(SendText(id, ConversationId(h.conversation), "one", null))
        assertEquals(MessageId(id), (again as Admission.Accepted).value)
        assertEquals(1, h.store.items.size)
        val other = h.engine.send(SendText(id, ConversationId(h.conversation), "two", null))
        assertEquals(ErrorCode.Invalid, error(other))
    }

    @Test fun admissionRejectsBlankOversizeDeletedAndUnavailable() {
        fun send(text: String, id: java.util.UUID = java.util.UUID.randomUUID()) =
            h.engine.send(SendText(id, ConversationId(h.conversation), text, null))
        assertEquals(ErrorCode.Invalid, error(send("  ")))
        assertEquals(ErrorCode.Oversize, error(send("x".repeat(h.policy.maxPayloadBytes))))
        val deleted = java.util.UUID.randomUUID()
        h.store.deleted = setOf(PEER to deleted)
        assertEquals(ErrorCode.Invalid, error(send("back", deleted)))
        h.unavailable(ErrorCode.Blocked)
        assertEquals(ErrorCode.Blocked, error(send("no")))
        assertTrue(h.store.messages.isEmpty() && h.store.items.isEmpty())
    }

    @Test fun acceptedSubmissionKeepsServerEvidenceAndExpiry() {
        val id = h.send()
        drain()
        val packet = h.packets(id).single()
        assertEquals(604_800, packet.requestedTtlSeconds)
        assertEquals(604_800, h.transport.submitted.single().ttlSeconds)
        assertEquals("encrypted.v1", h.transport.submitted.single().headers["arqs_type"])
        assertEquals(h.now + TTL, packet.serverExpiresAtMs)
        assertEquals(PacketOrigin.Initial, packet.origin)
        assertEquals(Evidence.ServerAccepted, h.message(id).evidence)
        assertEquals(SendStatus.Settled, h.message(id).status)
        assertEquals(OutboundState.Sent, h.item(id).state)
        // A missing recipient receipt alone never resubmits, within or beyond the TTL.
        h.now += 30 * DAY
        drain()
        assertEquals(1, h.transport.submitted.size)
    }

    @Test fun fiveRetriesFollowTheScheduleWithIdenticalRequestsAcrossRestarts() {
        h.transport.failure = TransportFailure.Uncertain
        val id = h.send()
        drain()
        DELAYS.forEachIndexed { index, delay ->
            assertEquals(h.now + delay, h.item(id).nextAttemptAtMs)
            assertEquals(SendStatus.Waiting, h.message(id).status)
            h.restart()
            h.now += delay - 1
            drain()
            assertEquals(index + 1, h.transport.submitted.size)
            h.now += 1
            drain()
            assertEquals(index + 2, h.transport.submitted.size)
            assertEquals(index + 1, h.packets(id).single().retryCount)
        }
        assertEquals(1, h.transport.submitted.distinct().size)
        assertEquals(1, h.sealed.size)
        assertEquals(OutboundState.ConfirmationUnknown, h.item(id).state)
        assertEquals(SendStatus.ConfirmationUnknown, h.message(id).status)
        assertTrue(h.message(id).retryable)
        assertNotNull(h.item(id).payload)
        h.restart()
        h.now += 30 * DAY
        drain()
        assertEquals(6, h.transport.submitted.size)
    }

    @Test fun attemptsThatNeverLeftTheDeviceDoNotUseUpTheRetries() {
        h.transport.failure = TransportFailure.Temporary
        h.transport.neverSent = true
        val id = h.send()
        drain()
        repeat(30) {
            h.now += 3 * MINUTE
            drain()
        }
        assertEquals(31, h.transport.submitted.size)
        assertEquals(0, h.packets(id).single().retryCount)
        assertEquals(OutboundState.Waiting, h.item(id).state)

        h.transport.failure = null
        h.now += 3 * MINUTE
        drain()
        assertEquals(OutboundState.Sent, h.item(id).state)
    }

    @Test fun jitterStaysWithinTwentyPercent() {
        h.transport.failure = TransportFailure.Temporary
        h.random.value = 0.0
        val low = h.send()
        drain()
        assertEquals(h.now + 24 * SECOND, h.item(low).nextAttemptAtMs)
        h.store.items = emptyMap()
        h.store.packets = emptyMap()
        h.random.value = 0.999999
        val high = h.send()
        drain()
        assertTrue(h.item(high).nextAttemptAtMs!! in (h.now + 35_999)..(h.now + 36_000))
    }

    @Test fun missedRetriesDoNotBurstAndTheHorizonEndsThem() {
        h.transport.failure = TransportFailure.Temporary
        val id = h.send()
        drain()
        h.now += 12 * HOUR
        drain()
        drain()
        assertEquals(2, h.transport.submitted.size)
        assertEquals(1, h.packets(id).single().retryCount)
        h.now += 13 * HOUR
        h.restart()
        drain()
        assertEquals(2, h.transport.submitted.size)
        assertEquals(OutboundState.ConfirmationUnknown, h.item(id).state)
    }

    @Test fun serverRetryAfterDelaysTheNextRetryAndCanPassTheHorizon() {
        h.transport.failure = TransportFailure.RateLimited
        h.transport.retryAfter = 3_600
        val id = h.send()
        drain()
        assertEquals(h.now + HOUR, h.item(id).nextAttemptAtMs)
        h.transport.retryAfter = 2 * 86_400
        h.now += HOUR
        drain()
        assertEquals(OutboundState.ConfirmationUnknown, h.item(id).state)
    }

    @Test fun permanentFailuresStopAutomaticWorkButKeepTheMessage() {
        val kinds = listOf(
            TransportFailure.Invalid, TransportFailure.Oversize, TransportFailure.Unauthorized,
            TransportFailure.NotFound, TransportFailure.Conflict,
        )
        for (kind in kinds) {
            h.transport.failure = kind
            val id = h.send()
            drain()
            assertEquals(kind.name, h.item(id).lastError)
            assertEquals(OutboundState.Failed, h.item(id).state)
            assertEquals(SendStatus.Failed, h.message(id).status)
            assertNotNull(h.item(id).payload)
        }
        h.now += DAY
        drain()
        assertEquals(kinds.size, h.transport.submitted.size)
    }

    @Test fun aBlockOrOtherTrustStopsWithoutSubmittingOrRetargeting() {
        val blocked = h.send()
        h.unavailable(ErrorCode.Blocked)
        drain()
        assertEquals(OutboundState.Failed, h.item(blocked).state)
        h.path = h.path
        val moved = h.send()
        // Another relationship, also when it comes with a new link.
        h.path = h.path.copy(relationshipId = "rel-2", routeId = "route-2", generation = 2)
        drain()
        assertEquals(OutboundState.Failed, h.item(moved).state)
        assertTrue(h.transport.submitted.isEmpty())
        assertTrue(h.sealed.isEmpty())
        assertTrue(h.message(moved).text == "hello")
    }

    @Test fun aReplacedLinkCarriesWhatWaitedUnderTheSameTrust() {
        val fresh = h.send()
        h.path = h.path.copy(routeId = "route-2", generation = 2)
        drain()
        assertEquals(1, h.transport.submitted.size)
        assertEquals("route-2", h.item(fresh).routeId)

        h.transport.failure = TransportFailure.Temporary
        val tried = h.send()
        drain()
        val envelope = h.packets(tried).single().envelope
        h.transport.failure = null
        h.path = h.path.copy(routeId = "route-3", generation = 3)
        h.now += 5 * MINUTE
        drain()
        assertEquals("route-3", h.item(tried).routeId)
        assertTrue(h.packets(tried).last().accepted)
        assertTrue("sealed once", envelope.contentEquals(h.packets(tried).last().envelope) || h.packets(tried).last().envelope.isEmpty())
        assertEquals("sealed once each", 2, h.sealed.size)
    }

    @Test fun transientUnavailabilityDefersWithoutSpendingBudget() {
        val id = h.send()
        h.unavailable(ErrorCode.Temporary, permanent = false)
        drain()
        assertEquals(OutboundState.Waiting, h.item(id).state)
        assertTrue(h.packets(id).isEmpty())
        h.path = h.path
        h.now += 5 * MINUTE
        drain()
        assertEquals(1, h.transport.submitted.size)
    }

    @Test fun sealingFailuresDeferOrStop() {
        h.sealResult = SealResult.Transient
        val id = h.send()
        drain()
        assertEquals(OutboundState.Waiting, h.item(id).state)
        h.sealResult = SealResult.Permanent
        h.now += 5 * MINUTE
        drain()
        assertEquals(OutboundState.Failed, h.item(id).state)
        assertTrue(h.transport.submitted.isEmpty())
    }

    @Test fun aggregateRetryCapHoldsAcrossRestart() {
        h.policy = OutboundPolicy(retriesPerMinute = 2)
        h.restart()
        h.transport.failure = TransportFailure.Temporary
        // Receipts, because a later text to the same person waits for an earlier one.
        repeat(4) { h.receipt() }
        drain()
        assertEquals("first submissions are not retries", 4, h.transport.submitted.size)
        h.now += 30 * SECOND
        drain()
        assertEquals(6, h.transport.submitted.size)
        h.restart()
        h.now += 59 * SECOND
        drain()
        assertEquals(6, h.transport.submitted.size)
        h.now += SECOND
        drain()
        assertEquals(8, h.transport.submitted.size)
    }

    @Test fun interruptedSubmissionResumesTheSamePacketWithItsBudgetSpent() {
        h.transport.beforeReturn = { throw CancellationException("process stopped") }
        val id = h.send()
        assertThrows(CancellationException::class.java) { drain() }
        assertEquals(OutboundState.Sending, h.item(id).state)
        h.transport.beforeReturn = {}
        h.restart()
        drain()
        assertEquals("no immediate burst", 1, h.transport.submitted.size)
        h.now += 30 * SECOND
        drain()
        assertEquals(h.transport.submitted[0], h.transport.submitted[1])
        assertEquals(1, h.packets(id).single().retryCount)
        assertEquals(OutboundState.Sent, h.item(id).state)
    }

    @Test fun interruptedFinalRetryIsExhaustedNotRepeated() {
        h.transport.failure = TransportFailure.Uncertain
        val id = h.send()
        drain()
        DELAYS.dropLast(1).forEach {
            h.now += it
            drain()
        }
        h.transport.beforeReturn = { throw CancellationException("process stopped") }
        h.now += DELAYS.last()
        assertThrows(CancellationException::class.java) { drain() }
        h.transport.beforeReturn = {}
        h.restart()
        h.now += DELAYS.last()
        drain()
        assertEquals(6, h.transport.submitted.size)
        assertEquals(OutboundState.ConfirmationUnknown, h.item(id).state)
    }

    @Test fun exhaustedUncertainPacketGetsOnlyTheEarlyResendFromPeerCommunication() {
        h.transport.failure = TransportFailure.Uncertain
        val id = h.send()
        drain()
        DELAYS.forEach {
            h.now += it
            drain()
        }
        h.now += TTL + DAY
        // No acceptance, so no expiry evidence: the packet may still be queued.
        assertEquals(1, h.engine.onPeerCommunication(PEER, "rel-1"))
        h.transport.failure = null
        drain()
        assertEquals(7, h.transport.submitted.size)
        assertTrue(h.transport.submitted[5].id != h.transport.submitted[6].id)
        assertEquals(PacketOrigin.Early, h.packets(id).last().origin)
        assertEquals(1, h.item(id).postExpiryCount)
        assertEquals(OutboundState.Sent, h.item(id).state)
        assertNotNull(h.item(id).payload)
    }

    @Test fun throwingItemsDoNotAbortOrStarveTheDrain() {
        val sealFails = h.send("poison")
        h.now += 1
        val badRow = h.send("bad row")
        h.now += 1
        val good = h.send("good")
        h.store.unreadable = setOf(h.item(badRow).id)
        h.beforeSeal = { check("poison" !in String(it)) { "seal crashed" } }
        runBlocking { h.engine.drain(limit = 2) }
        runBlocking { h.engine.drain(limit = 2) }
        assertEquals(1, h.transport.submitted.size)
        assertEquals(OutboundState.Sent, h.item(good).state)
        assertEquals(h.now + 5 * MINUTE, h.item(sealFails).nextAttemptAtMs)
        assertEquals(h.now + 5 * MINUTE, h.item(badRow).nextAttemptAtMs)
        h.beforeSeal = {}
        h.store.unreadable = emptySet()
        h.now += 5 * MINUTE
        drain()
        assertEquals(3, h.transport.submitted.size)
    }

    @Test fun manualRetryOfExhaustedPacketRepeatsItWithoutResettingTheBudget() = runBlocking {
        h.transport.failure = TransportFailure.Uncertain
        val id = h.send()
        h.engine.drain()
        DELAYS.forEach {
            h.now += it
            h.engine.drain()
        }
        assertTrue(h.engine.retry(h.conversation, id) is Admission.Accepted)
        assertEquals(7, h.transport.submitted.size)
        assertEquals(OutboundState.ConfirmationUnknown, h.item(id).state)
        assertEquals(5, h.packets(id).single().retryCount)
        h.transport.failure = null
        assertTrue(h.engine.retry(h.conversation, id) is Admission.Accepted)
        assertEquals(1, h.transport.submitted.distinct().size)
        assertEquals(OutboundState.Sent, h.item(id).state)
        assertNull(h.item(id).nextAttemptAtMs)
    }

    @Test fun manualRetryBeforeExpiryReusesTheRequestAndAfterExpiryUsesANewPacketId() = runBlocking {
        val id = h.send()
        h.engine.drain()
        h.now += TTL - 1
        assertTrue(h.engine.retry(h.conversation, id) is Admission.Accepted)
        assertEquals(h.transport.submitted[0], h.transport.submitted[1])
        h.now = h.packets(id).single().serverExpiresAtMs!!
        assertTrue(h.engine.retry(h.conversation, id) is Admission.Accepted)
        val (old, new) = h.transport.submitted[1] to h.transport.submitted[2]
        assertTrue(old.id != new.id)
        assertEquals(old.base64Body, new.base64Body)
        assertEquals(PacketOrigin.Manual, h.packets(id).last().origin)
        assertEquals(1, h.store.messages.size)
    }

    @Test fun manualRetryAfterRepairReauthorizesAndResealsOnlyForANewRelationship() = runBlocking {
        h.transport.failure = TransportFailure.NotFound
        val id = h.send()
        h.engine.drain()
        h.transport.failure = null
        h.path = h.path.copy(routeId = "route-2", generation = 2)
        assertTrue(h.engine.retry(h.conversation, id) is Admission.Accepted)
        assertEquals(1, h.sealed.size)
        assertTrue(h.transport.submitted[0].id != h.transport.submitted[1].id)
        h.path = h.path.copy(relationshipId = "rel-2", routeId = "route-3")
        assertTrue(h.engine.retry(h.conversation, id) is Admission.Accepted)
        assertEquals(listOf("rel-1", "rel-2"), h.sealed)
        assertEquals("rel-2", h.item(id).relationshipId)
        assertEquals(id.toString(), h.item(id).key)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(h.item(id).payload!!)
        assertEquals(digest.joinToString("") { "%02x".format(it) }, h.message(id).digest)
        assertEquals("hello", h.message(id).text)
    }

    @Test fun manualRetryIsRefusedWhenRateLimitedBlockedOrUnknown() = runBlocking {
        h.policy = OutboundPolicy(retriesPerMinute = 1)
        h.restart()
        val id = h.send()
        h.engine.drain()
        assertTrue(h.engine.retry(h.conversation, id) is Admission.Accepted)
        assertEquals(ErrorCode.RateLimited, error(h.engine.retry(h.conversation, id)))
        assertEquals(2, h.transport.submitted.size)
        assertEquals(ErrorCode.Invalid, error(h.engine.retry(h.conversation, java.util.UUID.randomUUID())))
        h.unavailable(ErrorCode.Blocked)
        assertEquals(ErrorCode.Blocked, error(h.engine.retry(h.conversation, id)))
    }
}
