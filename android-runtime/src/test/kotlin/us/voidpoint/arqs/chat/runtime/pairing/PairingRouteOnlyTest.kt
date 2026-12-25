package us.voidpoint.arqs.chat.runtime.pairing

import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ContactId
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.contract.PairingStage
import us.voidpoint.arqs.chat.contract.Route
import us.voidpoint.arqs.chat.contract.Verification
import us.voidpoint.arqs.chat.core.inbound.AckReason
import us.voidpoint.arqs.chat.core.inbound.InboundDisposition
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.runtime.storage.RouteState
import us.voidpoint.arqs.chat.runtime.storage.Trust
import us.voidpoint.arqs.e2ee.InspectedInvitation
import us.voidpoint.arqs.e2ee.InspectedResponse
import us.voidpoint.arqs.e2ee.PairingApproval

/** Authenticated route-only repair, with the review gate enabled for tests only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PairingRouteOnlyTest : RepairFixture() {
    private fun now(party: TestParty = alice) = party.clock.nowMillis / 1000

    private fun offerPayload(
        issued: Long = now(), expires: Long = issued + 600, origin: String = TEST_ORIGIN,
        endpoint: UUID = alice.transport!!.endpoint, exchange: UUID = UUID.randomUUID(),
    ) = RoutePayload.Offer(exchange, origin, issued, expires, endpoint, "CODE-X")

    private fun wrap(
        from: TestParty, payload: ByteArray, exchange: UUID, response: Boolean = false,
    ): String {
        val sealed = encodeEnvelope(from.e2ee.seal(relationship, payload).envelopeBytes())
        return PairingArtifactCodec().encode(
            if (response) {
                PairingArtifact.Response(
                    exchange, exchange, PairingMode.RouteOnly, null, null, null, sealedEnvelope = sealed,
                )
            } else {
                PairingArtifact.Invitation(exchange, PairingMode.RouteOnly, null, null, null, sealed)
            },
        )
    }

    private fun offerText(payload: RoutePayload, exchange: UUID = payload.exchangeId) =
        wrap(alice, payload.encode(), exchange)

    @Test
    fun exactOfferAndResponseRepairBothRoutesWithoutNewTrust() {
        val offered = offer()
        val text = pairingText(alice.export(offered))
        val wire = PairingArtifactCodec().decode(text)
        assertNull(wire.e2eeArtifact)
        assertNull("no cleartext route", wire.route)
        val json = String(java.util.Base64.getUrlDecoder().decode(text.removePrefix(PAIRING_WRAPPER_PREFIX)))
        for (secret in listOf(offered.linkOfferCode!!, alice.identity, alice.transport!!.endpoint.toString())) {
            assertFalse(secret in json)
        }

        val review = bob.import(alice.export(offered))
        assertEquals(PairingStage.Review, review.stage)
        assertTrue("no response before approval", bob.coordinator.exportPairing(review.id) is Admission.Rejected)
        assertTrue("no redemption before approval", bob.routeResult(review) is PairingResult.Rejected)
        assertEquals(0, bob.transport!!.redeemCalls)

        val approved = approve(bob, review)
        assertTrue("no response before the link", bob.coordinator.exportPairing(approved.id) is Admission.Rejected)
        val answered = bob.routeResult(approved).ok()
        assertEquals(Route.Active, answered.route)
        val first = pairingText(bob.export(answered))
        assertEquals("re-exportable", first, pairingText(bob.export(answered)))

        val response = alice.import(bob.export(answered))
        assertEquals(PairingStage.Response, response.stage)
        assertFalse(response.remoteCompletionKnown)
        val done = alice.routeResult(approve(alice, response)).ok()
        assertEquals(Route.Active, done.route)
        assertTrue(done.remoteCompletionKnown)

        val link = relay.links.single()
        for (party in listOf(alice, bob)) {
            assertEquals(link.id.toString(), route(party)!!.linkId)
            assertEquals(RouteState.Active, route(party)!!.status)
        }
        assertTrustUntouched()
    }

    @Test
    fun forwardedOfferNeedsAnAuthenticatedChannel() {
        val wrapper = alice.export(offer())
        val pasted = bob.import(wrapper, PairingSource.Paste)
        assertCode(ErrorCode.VerificationRequired, approveResult(bob, pasted, Verification.InPerson))
        bob.coordinator.declinePairing(pasted.id)
        val scanned = bob.import(wrapper, PairingSource.Camera)
        assertTrue(approveResult(bob, scanned, Verification.InPerson) is PairingResult.Ok)
    }

    @Test
    fun reflectedTamperedMisaddressedAndWrongOriginArtifactsAreRejected() {
        val offered = offer()
        val text = pairingText(alice.export(offered))
        assertEquals("reflected", ErrorCode.PairingMismatch, importCode(alice, text))

        val wire = PairingArtifactCodec().decode(text) as PairingArtifact.Invitation
        val bytes = decodeEnvelope(wire.sealedEnvelope!!)!!
        bytes[bytes.size - 1] = (bytes.last().toInt() xor 1).toByte()
        assertEquals(
            ErrorCode.PairingMismatch,
            importCode(bob, PairingArtifactCodec().encode(wire.copy(sealedEnvelope = encodeEnvelope(bytes)))),
        )
        assertEquals(
            "exchange", ErrorCode.PairingMismatch,
            importCode(bob, PairingArtifactCodec().encode(wire.copy(exchangeId = UUID.randomUUID()))),
        )
        assertEquals(ErrorCode.WrongOrigin, importCode(bob, offerText(offerPayload(origin = "https://evil.example"))))
        assertEquals(
            "self route", ErrorCode.PairingMismatch,
            importCode(bob, offerText(offerPayload(endpoint = bob.transport!!.endpoint))),
        )
        val exchange = UUID.randomUUID()
        val extra = String(offerPayload(exchange = exchange).encode()).dropLast(1) + ",\"x\":1}"
        assertEquals("extra key", ErrorCode.PairingMismatch, importCode(bob, wrap(alice, extra.toByteArray(), exchange)))
        val doubled = String(offerPayload(exchange = exchange).encode()).dropLast(1) + ",\"link_code\":\"B\"}"
        assertEquals("duplicate key", ErrorCode.PairingMismatch, importCode(bob, wrap(alice, doubled.toByteArray(), exchange)))
        assertEquals("no prefix", ErrorCode.PairingMismatch, importCode(bob, wrap(alice, "{}".toByteArray(), exchange)))

        val unsolicited = RoutePayload.Response(
            UUID.randomUUID(), TEST_ORIGIN, now(), now() + 600, alice.transport!!.endpoint, "0".repeat(64),
            bob.transport.endpoint, UUID.randomUUID(),
        )
        assertEquals(
            "own offer as response", ErrorCode.PairingMismatch,
            importCode(alice, wrap(bob, unsolicited.encode(), unsolicited.exchangeId, response = true)),
        )
        assertEquals(0, bob.transport.redeemCalls)
        assertTrustUntouched()
    }

    @Test
    fun aResponseMustNameThisOfferEndpointLifetimeAndLink() {
        val offered = offer()
        val good = RoutePayload.Response(
            offered.exchangeId, TEST_ORIGIN, now(), offered.offerExpiresAtEpochSeconds!!,
            alice.transport!!.endpoint, offered.offerDigest!!, bob.transport!!.endpoint, UUID.randomUUID(),
        )
        fun code(payload: RoutePayload.Response) =
            importCode(alice, wrap(bob, payload.encode(), payload.exchangeId, response = true))
        assertEquals(ErrorCode.PairingMismatch, code(good.copy(offerDigest = "0".repeat(64))))
        assertEquals(ErrorCode.PairingMismatch, code(good.copy(offerEndpoint = UUID.randomUUID())))
        assertEquals(ErrorCode.PairingMismatch, code(good.copy(answerEndpoint = alice.transport.endpoint)))
        assertEquals(ErrorCode.PairingMismatch, code(good.copy(issuedAt = now() + 1, expiresAt = good.expiresAt + 1)))

        // A link that does not exist is never adopted, whatever else links the pair.
        relay.links += RouteLink(UUID.randomUUID(), alice.transport.endpoint, bob.transport.endpoint, true)
        val imported = alice.import(pairingBytes(wrap(bob, good.encode(), good.exchangeId, response = true)))
        val result = alice.routeResult(approve(alice, imported)).ok()
        assertEquals(Route.Pending, result.route)
        assertNull(route(alice))
    }

    @Test
    fun expiryBoundsHoldAtEachLimitAndAtApproval() {
        val t = now(bob)
        fun imports(issued: Long, expires: Long) = bob.coordinator.importPairing(
            pairingBytes(offerText(offerPayload(issued, expires))), PairingSource.Paste,
        )
        assertTrue("lifetime 600", imports(t, t + 600) is PairingResult.Ok)
        assertCode(ErrorCode.Expired, imports(t, t + 601))
        assertCode(ErrorCode.Expired, imports(t, t))
        assertTrue("issued 120 ahead", imports(t + 120, t + 200) is PairingResult.Ok)
        assertCode(ErrorCode.Expired, imports(t + 121, t + 200))
        assertTrue("expired 120 ago", imports(t - 500, t - 120) is PairingResult.Ok)
        assertCode(ErrorCode.Expired, imports(t - 500, t - 121))

        val review = imports(t, t + 60).ok()
        bob.clock.nowMillis += 182_000
        assertCode(ErrorCode.Expired, approveResult(bob, review))
        assertEquals(0, bob.transport!!.redeemCalls)
    }

    @Test
    fun alteredSessionValuesFailAtApprovalUnderEveryMethod() {
        val review = bob.import(alice.export(offer()), PairingSource.Camera)
        for (changed in listOf(
            review.copy(offeredEndpoint = UUID.randomUUID().toString()),
            review.copy(linkOfferCode = "OTHER"),
            review.copy(offerDigest = "0".repeat(64)),
            review.copy(wrapperText = null),
            review.copy(wrapperText = offerText(offerPayload(exchange = review.exchangeId))),
        )) {
            bob.coordinator.store.save(changed)
            for (method in TrustMethod.entries) {
                val result = bob.coordinator.approvePairing(changed.id, changed.review!!, method, alice.identity, null)
                assertCode(ErrorCode.PairingMismatch, result)
            }
        }
        assertEquals(0, bob.transport!!.redeemCalls)
    }

    @Test
    fun contactChangeBlockRevocationAndExpiryStopTheRepair() {
        val review = bob.import(alice.export(offer()))

        change(bob) { it.copy(updatedAtMs = 2) }
        assertCode(ErrorCode.RouteUnavailable, approveResult(bob, review))
        change(bob) { it.copy(updatedAtMs = 1, blocked = true) }
        assertCode(ErrorCode.Blocked, approveResult(bob, review))
        change(bob) { it.copy(blocked = false, trust = Trust.ReplacementRequired) }
        assertCode(ErrorCode.ReplacementRequired, approveResult(bob, review))
        change(bob) { it.copy(trust = Trust.Verified) }

        bob.clock.nowMillis += 800_000
        assertCode(ErrorCode.Expired, approveResult(bob, review))
        bob.clock.nowMillis -= 800_000

        bob.e2ee.revokeRelationship(relationship)
        assertCode(ErrorCode.ReplacementRequired, approveResult(bob, review))
        assertEquals(0, bob.transport!!.redeemCalls)
        assertCode(
            ErrorCode.ReplacementRequired,
            bob.coordinator.startPairing(PairingMode.RouteOnly, bobContact),
        )
    }

    @Test
    fun aBlockOrRouteChangeAfterApprovalStopsPromotion() {
        val approved = approve(bob, bob.import(alice.export(offer())))
        change(bob) { it.copy(blocked = true) }
        assertTrue(bob.routeResult(approved) is PairingResult.Rejected)
        assertEquals(0, bob.transport!!.redeemCalls)
        change(bob) { it.copy(blocked = false) }
        bob.transport.onRedeem = { change(bob) { it.copy(updatedAtMs = 9) } }
        assertCode(ErrorCode.RouteUnavailable, bob.routeResult(approved))
        assertNull(route(bob))
    }

    @Test
    fun replacementCannotBeSmuggledThroughRepair() {
        val review = bob.import(alice.export(offer()))
        val result = bob.coordinator.approvePairing(
            review.id, review.review!!, Verification.IndependentFingerprint, alice.identity,
            ContactId(UUID.fromString(bobContact)),
        )
        assertCode(ErrorCode.PairingMismatch, result)
        assertTrustUntouched()
    }

    @Test
    fun codecKeepsRouteOnlyAndTrustArtifactsApart() {
        val codec = PairingArtifactCodec()
        val offered = codec.decode(pairingText(alice.export(offer()))) as PairingArtifact.Invitation
        for (bad in listOf(
            offered.copy(e2eeArtifact = "e2ee1:x"),
            offered.copy(route = RouteSection(TEST_ORIGIN, null, null, null)),
            offered.copy(displayName = "x"),
            offered.copy(sealedEnvelope = null),
            offered.copy(mode = PairingMode.Combined, e2eeArtifact = "e2ee1:x"),
        )) {
            assertEquals(ErrorCode.Invalid, importCode(bob, codec.encode(bad)))
        }
    }

    @Test
    fun gateIsOffByDefault() {
        val wrapper = alice.export(offer())
        TestParty(relay = relay).use { carol ->
            assertCode(ErrorCode.Unsupported, carol.coordinator.importPairing(wrapper, PairingSource.Camera))
            assertCode(ErrorCode.Unsupported, carol.coordinator.startPairing(PairingMode.RouteOnly, aliceContact))
        }
        assertTrue(relay.links.isEmpty())
    }

    @Test
    fun anAcceptedOfferCannotBeApprovedAgainByAnotherSession() {
        val wrapper = alice.export(offer())
        val first = approve(bob, bob.import(wrapper))
        bob.coordinator.store.delete(first.id)
        val replayed = bob.import(wrapper)
        assertCode(ErrorCode.PairingMismatch, approveResult(bob, replayed))
        assertNull("the refused intent is not kept", bob.session(replayed).approvalMessageId)
        assertCode(ErrorCode.PairingMismatch, approveResult(bob, replayed))
        assertEquals(0, bob.transport!!.redeemCalls)
    }

    @Test
    fun aRecordedApprovalFinishesAfterRestartAndExpiry() {
        val review = bob.import(alice.export(offer()))
        val approved = approve(bob, review)
        // As if the completion record was lost after the engine accepted the envelope.
        bob.coordinator.store.save(
            review.copy(
                approvalMessageId = approved.approvalMessageId, approvalDigest = approved.approvalDigest,
                trustMethod = approved.trustMethod,
            ),
        )
        bob.restart()
        passExpiry(bob)
        assertTrue(bob.coordinator.recoverPending().sessions.any { it.id == review.id })
        assertEquals(PairingStage.Paired, approve(bob, bob.session(review)).stage)
    }

    @Test
    fun bothSidesResumeAfterRestart() {
        val offered = offer()
        alice.restart()
        val approved = approve(bob, bob.import(alice.export(offered)))
        bob.restart()
        assertTrue(bob.coordinator.recoverPending().routePending.any { it.id == approved.id })
        val answered = bob.routeResult(approved).ok()
        bob.restart()
        val response = alice.import(bob.export(answered))
        alice.restart()
        val done = approve(alice, response)
        alice.restart()
        assertEquals(Route.Active, alice.routeResult(done).ok().route)
        assertNotNull(route(alice))
    }

    @Test
    fun aMissingServerRecordIsReportedInsteadOfSucceeding() {
        val approved = approve(bob, bob.import(alice.export(offer())))
        val server = bob.chatStore.transportDao().activeServer()!!
        bob.chatStore.transportDao().updateServer(server.copy(activeKey = null))
        assertCode(ErrorCode.RouteUnavailable, bob.routeResult(approved))
        assertTrue(bob.session(approved).needsRoute())
        bob.chatStore.transportDao().updateServer(server)
        assertEquals(Route.Active, bob.routeResult(approved).ok().route)
    }

    @Test
    fun lostRedemptionReplyListsFirstAndOtherwiseStaysPending() {
        val approved = approve(bob, bob.import(alice.export(offer())))
        bob.transport!!.redeemFailure = TransportFailure.Uncertain
        assertCode(ErrorCode.Uncertain, bob.routeResult(approved))
        assertTrue(bob.session(approved).needsRoute())
        bob.transport.redeemCommits = true
        assertEquals(Route.Active, bob.routeResult(approved).ok().route)
        assertEquals(1, relay.links.size)
    }

    @Test
    fun aLostResponseIsRepairedByANewOfferThatAdoptsTheSameLink() {
        val older = offer()
        answer(older)
        val link = relay.links.single()
        val newer = offer()
        // The superseded offer's cleanup runs at every step and never takes the link.
        cleanUp(alice, older)
        assertEquals(link, relay.links.single())
        passExpiry(alice)
        cleanUp(alice, older).ok()
        assertEquals("left for adoption, and disclosed", link, relay.links.single())
        assertEquals(setOf(link.id.toString()), alice.session(older).retainedLinkIds)
        alice.clock.nowMillis -= 800_000
        finish(answer(newer))
        assertTrue("in use, no longer a leftover", alice.coordinator.recoverPending().retainedLinkIds.isEmpty())
        assertEquals(link, relay.links.single())
        assertEquals("adopted, not redeemed again", 1, bob.transport!!.redeemCalls)
        assertEquals(link.id.toString(), route(alice)!!.linkId)
        assertEquals(0, bob.transport.revokeCalls + alice.transport!!.revokeCalls)
    }

    @Test
    fun repairingTheSamePairKeepsTheLinkAndItsRow() {
        repair()
        val link = relay.links.single()
        val row = route(bob)!!
        repair()
        assertEquals(link, relay.links.single())
        assertEquals(row.id, route(bob)!!.id)
        assertEquals(0, bob.transport!!.revokeCalls + alice.transport!!.revokeCalls)
    }

    @Test
    fun aCondemnedSamePairLinkIsRevokedBeforeRedemption() {
        val condemned = oldRoute(bob, alice.transport!!.endpoint, RouteState.CleanupPending, active = false)
        val approved = approve(bob, bob.import(alice.export(offer())))
        bob.transport!!.revokeFailure = TransportFailure.Temporary
        assertCode(ErrorCode.CleanupPending, bob.routeResult(approved))
        assertEquals("no redemption while it remains", 0, bob.transport.redeemCalls)

        bob.transport.revokeFailure = null
        assertEquals(Route.Active, bob.routeResult(approved).ok().route)
        assertFalse(linked(condemned))
        assertEquals(1L, route(bob)!!.generation)
    }

    @Test
    fun aCondemnedLinkOnTheOwnEndpointIsRevokedBeforeAnOfferIsRequested() {
        val condemned = oldRoute(alice, bob.transport!!.endpoint, RouteState.Revoked, active = false)
        val start = alice.coordinator.startPairing(PairingMode.RouteOnly, aliceContact).ok()
        alice.transport!!.revokeFailure = TransportFailure.Temporary
        assertCode(ErrorCode.CleanupPending, runBlocking { alice.coordinator.prepareRouteOffer(start.id) })
        assertNull(alice.session(start).linkOfferCode)
        alice.transport.revokeFailure = null
        runBlocking { alice.coordinator.prepareRouteOffer(start.id) }.ok()
        assertFalse(linked(condemned))
    }

    @Test
    fun promotionRevokesOnlyTheReplacedLinkAndRetriesAcrossARestart() {
        val previous = oldRoute(bob, UUID.randomUUID())
        val unrelated = RouteLink(UUID.randomUUID(), bob.transport!!.endpoint, UUID.randomUUID(), true)
        relay.links += unrelated
        repair()
        val retired = bob.chatStore.transportDao().route(previous.id)!!
        assertNull(retired.activeKey)
        assertEquals(RouteState.CleanupPending, retired.status)
        assertEquals("the job runs outside promotion", 0, bob.transport.revokeCalls)

        bob.transport.revokeFailure = TransportFailure.Temporary
        assertEquals(1, runBlocking { engine(bob).runCleanup() })
        assertTrue(linked(previous))
        bob.transport.revokeFailure = null
        bob.restart()
        bob.clock.nowMillis += 60_000
        assertEquals(0, runBlocking { engine(bob).runCleanup() })
        assertFalse(linked(previous))
        assertTrue(unrelated in relay.links)
        assertTrue(relay.links.any { it.id.toString() == route(bob)!!.linkId })
        assertEquals(RouteState.Revoked, bob.chatStore.transportDao().route(previous.id)!!.status)
        assertEquals(RouteState.Active, route(bob)!!.status)
    }

    @Test
    fun aMessageOnTheReplacedRouteIsAVisibleLossWithoutReplayState() {
        val previousPeer = UUID.randomUUID()
        oldRoute(bob, previousPeer)
        repair()
        val envelope = sealedText(alice, "old")
        val rejected = InboundDisposition.Release(AckReason.Rejected)
        assertEquals(rejected, deliver(envelope, previousPeer, bob))
        assertEquals("a redelivery counts once", rejected, deliver(envelope, previousPeer, bob))
        assertEquals(1, acceptor(bob).deferredStatus().refused)
        // A pair that never was a route is refused as before.
        assertEquals(rejected, deliver(sealedText(alice, "other"), UUID.randomUUID(), bob))
        assertEquals(1, acceptor(bob).deferredStatus().refused)
        // No replay record: the same bytes are still new on the active route.
        assertEquals(
            InboundDisposition.Release(AckReason.Committed),
            deliver(envelope, alice.transport!!.endpoint, bob),
        )
    }

    @Test
    fun aMessageOnTheReplacedRouteFromABlockedContactIsNotCounted() {
        val previousPeer = UUID.randomUUID()
        oldRoute(bob, previousPeer)
        repair()
        change(bob) { it.copy(blocked = true) }
        assertEquals(
            InboundDisposition.Release(AckReason.Rejected),
            deliver(sealedText(alice, "old"), previousPeer, bob),
        )
        assertEquals(0, acceptor(bob).deferredStatus().refused)
    }

    @Test
    fun repairingBackToAReplacedPairRevokesItsOldLinkFirst() {
        val replaced = oldRoute(bob, alice.transport!!.endpoint, RouteState.CleanupPending, active = false)
        val between = oldRoute(bob, UUID.randomUUID())
        repair()
        assertFalse(linked(replaced))
        assertEquals(alice.transport.endpoint.toString(), route(bob)!!.remoteEndpoint)
        assertEquals(0, runBlocking { engine(bob).runCleanup() })
        assertFalse(linked(between))
        assertEquals(1, relay.links.size)
    }

    @Test
    fun startingARepairAbandonsOlderAttemptsWithoutTouchingTheNewLink() {
        val older = offer()
        val newer = offer()
        assertEquals(PairingStage.Cancelled, alice.session(older).stage)
        finish(answer(newer))
        passExpiry(alice)
        cleanUp(alice, older).ok()
        assertEquals(1, relay.links.size)
        assertEquals(RouteState.Active, route(alice)!!.status)
    }

    @Test
    fun aRouteThatCameAndWentMakesAnEarlierRepairStale() {
        val review = bob.import(alice.export(offer()), PairingSource.Camera)
        val row = oldRoute(bob, UUID.randomUUID(), linked = false)
        bob.chatStore.transportDao().retireRoute(row.id, 2, 2)
        assertCode(ErrorCode.RouteUnavailable, approveResult(bob, review))
    }

    @Test
    fun aRoutePayloadOverTheCarrierIsRefusedWithoutReplayState() {
        val offered = offer()
        val envelope = decodeEnvelope(offered.sealedEnvelope!!)!!
        assertEquals(
            InboundDisposition.Release(AckReason.Rejected),
            deliver(envelope, alice.transport!!.endpoint, bob),
        )
        assertTrue(history(bob).isEmpty())
        assertEquals("still importable", PairingStage.Paired, approve(bob, bob.import(alice.export(offered))).stage)
    }

    @Test
    fun aDeferredRoutePayloadIsRefusedWithoutReplayState() {
        TestParty(relay = relay, routeOnly = true).use { carol ->
            // Carol answers Alice's invitation and seals a route payload before Alice completes.
            val invitation = alice.e2ee.createInvitation()
            val inspected = carol.e2ee.inspectArtifact(invitation.text()) as InspectedInvitation
            val accepted = carol.e2ee.acceptInvitation(inspected, PairingApproval.of(inspected.peerIdentityId))
            val envelope = carol.e2ee.seal(accepted.relationshipId, offerPayload().encode()).envelopeBytes()
            assertEquals(
                InboundDisposition.Release(AckReason.DeferredCustody),
                deliver(envelope, carol.transport!!.endpoint, alice),
            )
            val response = alice.e2ee.inspectArtifact(accepted.responseText()) as InspectedResponse
            alice.e2ee.completePairing(response, PairingApproval.of(response.peerIdentityId))

            val report = acceptor(alice).reprocessDeferred()
            assertEquals(0, report.accepted)
            assertEquals(1, report.rejected)
            val opened = alice.e2ee.open(envelope)
            assertEquals(
                "no replay record", us.voidpoint.arqs.e2ee.ReceiveOutcome.ACCEPTED,
                alice.e2ee.acceptVerified(opened.verifiedMessage!!) { _, _ -> }.outcome,
            )
        }
    }

    @Test
    fun anOfferFromAnUnfinishedPairingAsksToFinishItAndTakesNoCustody() {
        TestParty(relay = relay, routeOnly = true).use { carol ->
            val invitation = alice.e2ee.createInvitation()
            val inspected = carol.e2ee.inspectArtifact(invitation.text()) as InspectedInvitation
            val accepted = carol.e2ee.acceptInvitation(inspected, PairingApproval.of(inspected.peerIdentityId))
            val exchange = UUID.randomUUID()
            val sealed = carol.e2ee.seal(
                accepted.relationshipId, offerPayload(exchange = exchange).encode(),
            ).envelopeBytes()
            val text = PairingArtifactCodec().encode(
                PairingArtifact.Invitation(
                    exchange, PairingMode.RouteOnly, null, null, null, encodeEnvelope(sealed),
                ),
            )
            assertEquals(ErrorCode.VerificationRequired, importCode(alice, text))
            assertTrue(alice.e2ee.deferredEnvelopes().entries().isEmpty())
        }
    }

    @Test
    fun aSharedNameDoesNotMakeAnOutstandingOfferStale() {
        oldRoute(alice, bob.transport!!.endpoint, linked = false)
        val offered = offer()
        val event = us.voidpoint.arqs.chat.core.ports.ChatEvent(
            UUID.randomUUID(), java.time.Instant.ofEpochMilli(1_000),
            us.voidpoint.arqs.chat.core.ports.ChatContent.Profile(1, "Bob"),
        )
        val bytes = (us.voidpoint.arqs.chat.core.wire.createChatCodec().encode(
            event, us.voidpoint.arqs.chat.core.ports.CodecLimits(131_072, 4),
        ) as us.voidpoint.arqs.chat.core.ports.CodecResult.Value).value
        deliver(bob.e2ee.seal(relationship, bytes).envelopeBytes(), bob.transport.endpoint, alice)
        assertEquals("Bob", contact(alice).peerName)
        assertEquals(Route.Active, finish(answer(offered)).route)
    }
}
