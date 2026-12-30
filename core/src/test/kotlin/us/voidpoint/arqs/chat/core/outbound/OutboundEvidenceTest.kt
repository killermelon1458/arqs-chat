package us.voidpoint.arqs.chat.core.outbound

import us.voidpoint.arqs.chat.contract.ErrorCode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.Evidence
import us.voidpoint.arqs.chat.contract.SendStatus
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.wire.createChatCodec

class OutboundEvidenceTest {
    private val h = Harness()

    private fun drain() = runBlocking { h.engine.drain() }

    private fun sentAndExpired(): java.util.UUID {
        val id = h.send()
        drain()
        h.now = h.packets(id).single().serverExpiresAtMs!! + 1
        return id
    }

    @Test fun receiptEndsResubmissionAndNeverRegresses() {
        val id = h.send()
        drain()
        assertTrue(h.engine.onDeliveryReceipt(PEER, id, read = true))
        assertTrue(h.engine.onDeliveryReceipt(PEER, id, read = false))
        assertEquals(Evidence.Read, h.message(id).evidence)
        assertEquals(SendStatus.Settled, h.message(id).status)
        assertEquals(OutboundState.Terminal, h.item(id).state)
        assertNull(h.item(id).payload)
        h.now += TTL + DAY
        assertEquals(0, h.engine.onPeerCommunication(PEER, "rel-1"))
        assertTrue(runBlocking { h.engine.retry(h.conversation, id) } is Admission.Rejected)
        drain()
        assertEquals(1, h.transport.submitted.size)
    }

    @Test fun receiptFromAnotherPeerOrForUnknownMessageHasNoEffect() {
        val id = h.send()
        assertFalse(h.engine.onDeliveryReceipt("someone-else", id, read = false))
        assertFalse(h.engine.onDeliveryReceipt(PEER, java.util.UUID.randomUUID(), read = false))
        assertEquals(Evidence.Queued, h.message(id).evidence)
        assertEquals(OutboundState.Pending, h.item(id).state)
    }

    @Test fun lateTransportFailureCannotDowngradeAReceipt() {
        val id = h.send()
        h.transport.failure = TransportFailure.Unauthorized
        h.transport.beforeReturn = { h.engine.onDeliveryReceipt(PEER, id, read = false) }
        drain()
        assertEquals(Evidence.PeerAccepted, h.message(id).evidence)
        assertEquals(SendStatus.Settled, h.message(id).status)
        assertNull(h.message(id).failure)
        assertEquals(OutboundState.Terminal, h.item(id).state)
    }

    @Test fun postExpiryResubmissionNeedsExpiryEvidencePeerAndRelationship() {
        val id = h.send()
        drain()
        assertEquals("not yet expired", 0, h.engine.onPeerCommunication(PEER, "rel-1"))
        h.now += TTL + 1
        drain()
        assertEquals("expiry alone does nothing", 1, h.transport.submitted.size)
        assertEquals(0, h.engine.onPeerCommunication("someone-else", "rel-1"))
        assertEquals(0, h.engine.onPeerCommunication(PEER, "rel-2"))
        assertEquals(1, h.engine.onPeerCommunication(PEER, "rel-1"))
        drain()
        assertEquals(2, h.transport.submitted.size)
        assertTrue(h.transport.submitted[0].id != h.transport.submitted[1].id)
        assertEquals(h.transport.submitted[0].base64Body, h.transport.submitted[1].base64Body)
        assertEquals(PacketOrigin.PostExpiry, h.packets(id).last().origin)
        assertEquals(id.toString(), h.item(id).key)
    }

    @Test fun postExpiryIsLimitedToTwoAtLeastADayApartOverTheLifetime() {
        h.policy = OutboundPolicy(ttlSeconds = 60)
        h.restart()
        val id = sentAndExpired()
        assertEquals(1, h.engine.onPeerCommunication(PEER, "rel-1"))
        drain()
        h.now += DAY - 1
        assertEquals(0, h.engine.onPeerCommunication(PEER, "rel-1"))
        h.now += 1
        h.restart()
        assertEquals(1, h.engine.onPeerCommunication(PEER, "rel-1"))
        drain()
        h.now += 10 * DAY
        h.restart()
        assertEquals(0, h.engine.onPeerCommunication(PEER, "rel-1"))
        assertEquals(2, h.item(id).postExpiryCount)
        assertEquals(3, h.transport.submitted.size)
    }

    @Test fun postExpiryPacketHasItsOwnRetryBudgetWithOneId() {
        val id = sentAndExpired()
        h.transport.failure = TransportFailure.Uncertain
        h.engine.onPeerCommunication(PEER, "rel-1")
        drain()
        h.now += 30 * SECOND
        drain()
        assertEquals(h.transport.submitted[1], h.transport.submitted[2])
        assertEquals(1, h.packets(id).last().retryCount)
        assertEquals("earlier server custody remains", Evidence.ServerAccepted, h.message(id).evidence)
    }

    @Test fun unknownExpiryIsNeverInferredFromTheClock() {
        h.transport.reportExpiry = false
        val id = h.send()
        drain()
        assertNull(h.packets(id).single().serverExpiresAtMs)
        h.now += 30 * DAY
        // Only the one early resend; never a post-expiry resubmission guessed from age.
        assertEquals(1, h.engine.onPeerCommunication(PEER, "rel-1"))
        drain()
        h.now += 30 * DAY
        assertEquals(0, h.engine.onPeerCommunication(PEER, "rel-1"))
        assertEquals(listOf(PacketOrigin.Initial, PacketOrigin.Early), h.packets(id).map { it.origin })
    }

    @Test fun earlyResendUsesANewPacketIdAndTheSameSealedBytesOnce() {
        val id = h.send()
        drain()
        h.now += MINUTE - 1
        assertEquals("just submitted", 0, h.engine.onPeerCommunication(PEER, "rel-1"))
        h.now += 1
        assertEquals(0, h.engine.onPeerCommunication("someone-else", "rel-1"))
        assertEquals(0, h.engine.onPeerCommunication(PEER, "rel-2"))
        assertEquals(1, h.engine.onPeerCommunication(PEER, "rel-1"))
        assertEquals("queued, not yet repeated", 0, h.engine.onPeerCommunication(PEER, "rel-1"))
        drain()
        val (first, second) = h.transport.submitted
        assertTrue(first.id != second.id)
        assertEquals(first.base64Body, second.base64Body)
        assertEquals(1, h.sealed.size)
        assertEquals(id.toString(), h.item(id).key)
        assertEquals(PacketOrigin.Early, h.packets(id).last().origin)
        assertEquals(1, h.item(id).postExpiryCount)
        h.now += 2 * DAY
        h.restart()
        assertEquals("restart grants no second one", 0, h.engine.onPeerCommunication(PEER, "rel-1"))
    }

    @Test fun earlyResendCountsAgainstTheTwoAutomaticResubmissions() {
        h.policy = OutboundPolicy(ttlSeconds = 2 * 86_400)
        h.restart()
        val id = h.send()
        drain()
        h.now += MINUTE
        assertEquals(1, h.engine.onPeerCommunication(PEER, "rel-1"))
        drain()
        h.now = h.packets(id).last().serverExpiresAtMs!! + 1
        assertEquals(1, h.engine.onPeerCommunication(PEER, "rel-1"))
        drain()
        h.now += 10 * DAY
        h.restart()
        assertEquals(0, h.engine.onPeerCommunication(PEER, "rel-1"))
        assertEquals(2, h.item(id).postExpiryCount)
        assertEquals(3, h.transport.submitted.size)
    }

    @Test fun earlyResendKeepsTheSpacingFromAnEarlierAutomaticResubmission() {
        h.policy = OutboundPolicy(ttlSeconds = 60)
        h.restart()
        val id = sentAndExpired()
        assertEquals(1, h.engine.onPeerCommunication(PEER, "rel-1"))
        h.transport.reportExpiry = false
        drain()
        h.now += 30 * SECOND
        h.now += DAY - MINUTE
        assertEquals(0, h.engine.onPeerCommunication(PEER, "rel-1"))
        assertEquals(1, h.item(id).postExpiryCount)
    }

    @Test fun earlyResendNeverFollowsAReceipt() {
        val id = h.send()
        drain()
        h.now += HOUR
        h.engine.onDeliveryReceipt(PEER, id, read = false)
        assertEquals(0, h.engine.onPeerCommunication(PEER, "rel-1"))
    }

    @Test fun deletedHistoryNeverReturns() {
        val queued = h.send()
        val sent = sentAndExpired()
        h.store.messages = h.store.messages - (PEER to queued) - (PEER to sent)
        assertEquals(0, h.engine.onPeerCommunication(PEER, "rel-1"))
        assertFalse(h.engine.onDeliveryReceipt(PEER, sent, read = false))
        assertTrue(runBlocking { h.engine.retry(h.conversation, sent) } is Admission.Rejected)
        val before = h.transport.submitted.size
        drain()
        assertEquals(before, h.transport.submitted.size)
        assertTrue(h.store.messages.isEmpty())
        assertTrue(h.engine.abandon(PEER, sent))
        assertNull(h.item(sent).payload)
    }

    @Test fun aChangedNetworkSendsAWaitingTextAtOnce() {
        h.transport.failure = TransportFailure.Temporary
        val id = h.send()
        repeat(3) { drain(); h.now += 40 * SECOND }
        drain()
        val before = h.transport.submitted.size
        h.transport.failure = null

        h.engine.retryNow()
        drain()

        assertEquals(before + 1, h.transport.submitted.size)
    }

    /** What the owner saw: the first of several texts written offline came last. */
    @Test fun afterTheNetworkReturnsAnUncertainTextGoesWithinSecondsAndInOrder() {
        h.transport.failure = TransportFailure.Uncertain
        val first = h.send("1")
        drain()
        h.now += SECOND
        h.transport.failure = null
        val second = h.send("4")
        h.engine.retryNow()
        drain()
        assertEquals("the later one waits for the earlier", 1, h.transport.submitted.size)

        h.now += 5 * SECOND
        drain()
        assertEquals(3, h.transport.submitted.size)
        assertEquals(SendStatus.Settled, h.message(first).status)
        assertEquals(SendStatus.Settled, h.message(second).status)
        assertEquals("the same packet again", h.transport.submitted[0].id, h.transport.submitted[1].id)
        assertNotEquals(h.transport.submitted[1].id, h.transport.submitted[2].id)
    }

    @Test fun aLaterTextDoesNotOvertakeOneWaitingOutARetry() {
        h.transport.failure = TransportFailure.Uncertain
        repeat(2) { if (it == 0) h.send("1"); drain(); h.now += 40 * SECOND }
        val packet = h.transport.submitted.last().id
        val waiting = h.transport.submitted.size
        h.transport.failure = null
        val second = h.send("2")
        // No change of network is reported: the later text itself brings the earlier one forward.
        drain()
        assertEquals(waiting + 2, h.transport.submitted.size)
        assertEquals(packet, h.transport.submitted[waiting].id)
        assertEquals(SendStatus.Settled, h.message(second).status)
    }

    @Test fun repeatingALaterTextByHandSendsTheEarlierOneFirst() = runBlocking {
        h.transport.failure = TransportFailure.Temporary
        val first = h.send("1")
        val second = h.send("2")
        drain()
        assertEquals("shown as waiting", SendStatus.Waiting, h.message(second).status)
        h.transport.failure = null
        h.now += 10 * SECOND
        h.engine.retry(h.conversation, java.util.UUID.fromString(h.item(second).key))
        val sent = h.transport.submitted.drop(1).map { packet ->
            h.store.items.getValue(h.store.packets.values.last { it.packetId == packet.id }.itemId).key
        }
        assertEquals(listOf(first, second).map { h.item(it).key }, sent)
    }

    @Test fun waitingBehindAnEarlierTextSpendsNoneOfItsRetries() {
        h.transport.failure = TransportFailure.Uncertain
        val first = h.send("1")
        h.send("2")
        drain()
        repeat(20) { h.now += MINUTE; h.send("more $it"); drain() }
        assertTrue(h.item(first).state != OutboundState.ConfirmationUnknown)
        h.transport.failure = null
        h.engine.retryNow()
        repeat(3) { h.now += 5 * SECOND; drain() }
        assertEquals(22, h.store.items.values.count { it.state == OutboundState.Sent })
        val order = h.transport.submitted.map { it.id }.asReversed().distinct().asReversed().takeLast(22)
        assertEquals(h.store.items.keys.map { id -> h.store.packets.values.last { it.itemId == id }.packetId }, order)
    }

    @Test fun aReadReceiptTurnedOffWhileBeingSealedIsNotSent() {
        h.receipt(read = true)
        h.beforeSeal = {
            h.store.items.values.toList().forEach {
                h.store.items = h.store.items + (it.id to it.copy(state = OutboundState.Terminal, terminalReason = "disabled"))
            }
        }
        drain()
        assertTrue(h.transport.submitted.isEmpty())
    }

    @Test fun abandonmentIsExplicitFinalAndKeepsHistory() {
        h.transport.failure = TransportFailure.Temporary
        val id = h.send()
        drain()
        assertTrue(h.engine.abandon(PEER, id))
        assertFalse(h.engine.abandon(PEER, id))
        h.now += HOUR
        drain()
        assertEquals(1, h.transport.submitted.size)
        assertEquals("abandoned", h.message(id).failure)
        assertTrue(runBlocking { h.engine.retry(h.conversation, id) } is Admission.Rejected)
    }

    @Test fun deliveryReceiptIntentIsSentOnceWithAnImmutablePacket() {
        val target = java.util.UUID.randomUUID()
        val intent = h.receipt(target)
        h.transport.failure = TransportFailure.Temporary
        drain()
        assertEquals(ReceiptProgress.Sending, h.store.receipts.getValue(intent).second)
        h.transport.failure = null
        h.now += 30 * SECOND
        drain()
        assertEquals(h.transport.submitted[0], h.transport.submitted[1])
        assertEquals(604_800, h.transport.submitted[0].ttlSeconds)
        assertEquals(ReceiptProgress.Sent, h.store.receipts.getValue(intent).second)
        val payload = h.store.items.values.single().payload!!
        val decoded = createChatCodec().decode(
            payload, us.voidpoint.arqs.chat.core.ports.CodecLimits(4_096, 4),
        ) as us.voidpoint.arqs.chat.core.ports.CodecResult.Value
        assertEquals(
            us.voidpoint.arqs.chat.core.ports.ChatContent.Receipt(
                target, us.voidpoint.arqs.chat.core.ports.ChatContent.Receipt.Kind.Delivered,
            ),
            decoded.value.content,
        )
    }

    @Test fun rearmedReceiptIsSuppressedThenResentUnderANewPacketId() {
        val intent = h.receipt()
        drain()
        h.rearm(intent)
        drain()
        assertEquals(1, h.transport.submitted.size)
        assertEquals(ReceiptProgress.Pending, h.store.receipts.getValue(intent).second)
        h.now += HOUR
        drain()
        assertEquals(2, h.transport.submitted.size)
        assertTrue(h.transport.submitted[0].id != h.transport.submitted[1].id)
        assertEquals(1, h.store.items.size)
    }

    @Test fun interruptedOrFailedRearmLeavesTheIntentPending() {
        val intent = h.receipt()
        drain()
        h.path = h.path.copy(relationshipId = "rel-2")
        h.now += HOUR
        h.rearm(intent)

        h.beforeSeal = { throw kotlinx.coroutines.CancellationException("process stopped") }
        org.junit.Assert.assertThrows(kotlinx.coroutines.CancellationException::class.java) { drain() }
        assertEquals(ReceiptProgress.Pending, h.store.receipts.getValue(intent).second)

        h.restart()
        h.beforeSeal = { error("seal crashed") }
        drain()
        assertEquals(ReceiptProgress.Pending, h.store.receipts.getValue(intent).second)

        h.beforeSeal = {}
        h.sealResult = SealResult.Transient
        h.now += 5 * MINUTE
        drain()
        assertEquals(ReceiptProgress.Pending, h.store.receipts.getValue(intent).second)
        assertEquals(1, h.transport.submitted.size)

        h.sealResult = null
        h.now += 5 * MINUTE
        drain()
        assertEquals(2, h.transport.submitted.size)
        assertEquals(ReceiptProgress.Sent, h.store.receipts.getValue(intent).second)
    }

    @Test fun recoveryFromAnAcceptedPacketSettlesTheIntent() {
        val intent = h.receipt()
        drain()
        val item = h.store.items.values.single()
        h.store.items = mapOf(item.id to item.copy(state = OutboundState.Sending, nextAttemptAtMs = h.now))
        h.store.receipts = h.store.receipts.mapValues { it.value.copy(second = ReceiptProgress.Sending) }
        drain()
        assertEquals(1, h.transport.submitted.size)
        assertEquals(ReceiptProgress.Sent, h.store.receipts.getValue(intent).second)
    }

    @Test fun receiptForTheWrongPeerOrBlockedContactIsNotSent() {
        val wrong = h.receipt(recipient = "someone-else")
        drain()
        assertEquals(ReceiptProgress.Failed, h.store.receipts.getValue(wrong).second)
        val blocked = h.receipt()
        h.unavailable(us.voidpoint.arqs.chat.contract.ErrorCode.Blocked)
        drain()
        assertEquals(ReceiptProgress.Failed, h.store.receipts.getValue(blocked).second)
        assertTrue(h.transport.submitted.isEmpty())
    }

    @Test fun newerProfileRevisionSupersedesAndOlderIsRejected() = runBlocking {
        h.transport.failure = TransportFailure.Temporary
        assertTrue(h.engine.queueProfile(h.conversation, 1, "A") is Admission.Accepted)
        h.engine.drain()
        assertTrue(h.engine.queueProfile(h.conversation, 2, "B") is Admission.Accepted)
        assertTrue(h.engine.queueProfile(h.conversation, 1, "A") is Admission.Rejected)
        h.transport.failure = null
        h.now += HOUR
        h.engine.drain()
        assertEquals(2, h.transport.submitted.size)
        val byKey = h.store.items.values.associateBy { it.key }
        assertEquals(OutboundState.Terminal, byKey.getValue("1").state)
        assertEquals(OutboundState.Sent, byKey.getValue("2").state)
        assertTrue(h.engine.queueProfile(h.conversation, 2, "B") is Admission.Accepted)
        h.path = h.path.copy(routeId = "route-2", generation = 2)
        assertTrue(h.engine.queueProfile(h.conversation, 2, "B") is Admission.Accepted)
        h.engine.drain()
        assertEquals(3, h.transport.submitted.size)
        assertNotNull(h.store.items.values.single { it.key == "2" }.payload)
    }

    /** Found on devices: after removing and pairing again, name and features never arrived. */
    @Test fun aProfileFollowsItsRecipientToANewConversation() = runBlocking {
        h.engine.queueProfile(h.conversation, 1, "A")
        h.engine.drain()
        val again = java.util.UUID.randomUUID()
        val path = h.path.copy(relationshipId = "rel-2", routeId = "route-2", generation = 2)
        h.store.paths[h.conversation] = PathResult.Unavailable(ErrorCode.RouteUnavailable, true)
        h.store.paths[again] = PathResult.Ready(path)

        assertTrue(h.engine.queueProfile(again, 1, "A") is Admission.Accepted)
        h.engine.drain()

        assertEquals(2, h.transport.submitted.size)
    }

    @Test fun failedProfileIsRearmedOnlyByANewRouteOrRevision() = runBlocking {
        h.transport.failure = TransportFailure.Invalid
        h.engine.queueProfile(h.conversation, 1, "A")
        h.engine.drain()
        repeat(3) {
            h.now += 24 * HOUR
            h.restart()
            h.engine.queueProfile(h.conversation, 1, "A")
            h.engine.drain()
        }
        assertEquals(1, h.transport.submitted.size)

        h.path = h.path.copy(routeId = "route-2", generation = 2)
        h.engine.queueProfile(h.conversation, 1, "A")
        h.engine.drain()
        h.engine.queueProfile(h.conversation, 1, "A")
        h.engine.drain()
        assertEquals(2, h.transport.submitted.size)

        h.engine.queueProfile(h.conversation, 2, "B")
        h.engine.drain()
        assertEquals(3, h.transport.submitted.size)
    }

    @Test fun exhaustedProfileKeepsItsSpentBudget() = runBlocking {
        h.transport.failure = TransportFailure.Temporary
        h.engine.queueProfile(h.conversation, 1, "A")
        repeat(12) {
            h.engine.drain()
            h.now += 7 * HOUR
            h.restart()
            h.engine.queueProfile(h.conversation, 1, "A")
        }
        val item = h.store.items.values.single()
        assertEquals(OutboundState.ConfirmationUnknown, item.state)
        assertTrue(h.transport.submitted.size <= 6)
        assertEquals(1, h.transport.submitted.map { it.id }.toSet().size)
    }
}
