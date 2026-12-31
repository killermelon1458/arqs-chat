package us.voidpoint.arqs.chat.ui

import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

private fun view(
    stage: PairingStage = PairingStage.Review,
    role: PairingRole = PairingRole.Responder,
    source: PairingSource = PairingSource.Camera,
    route: Route = Route.Missing,
    mode: PairingMode = PairingMode.Combined,
) = PairingView(
    SessionId(UUID(0, 1)), mode, role, stage, null, "AB CD", source, ReviewHandle(UUID(0, 2)), route, false,
)

/** Records calls; the route attempt never completes, like a stalled network. */
private class RecordingEngine(val approval: Admission<Any> = Admission.Accepted(OperationId(UUID(0, 9)))) :
    ChatEngine by ScenarioEngine() {
    val calls = mutableListOf<String>()
    var approved: Command.ApprovePairing? = null

    override suspend fun exportPairing(id: SessionId): Admission<PairingBytes> {
        calls += "export"
        return Admission.Accepted(PairingBytes(byteArrayOf(1)))
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T> submit(command: Command<T>): Admission<T> {
        calls += command.javaClass.simpleName
        if (command is Command.ApprovePairing) {
            approved = command
            return approval as Admission<T>
        }
        if (command is Command.RetryPairingRoute) CompletableDeferred<Unit>().await()
        return Admission.Accepted(Unit) as Admission<T>
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class PairingLogicTest {
    @Test fun confirmationNeedsAReviewedFingerprint() {
        assertTrue(canApprove(view()))
        assertTrue(canApprove(view(source = PairingSource.Paste)))
        assertFalse(canApprove(view().copy(fingerprint = null)))
        assertFalse(canApprove(view().copy(review = null)))
        assertFalse(canApprove(view(stage = PairingStage.Expired)))
    }

    @Test fun eachRoleApprovesInItsOwnStage() {
        PairingStage.entries.forEach { stage ->
            assertEquals(stage == PairingStage.Review, canApprove(view(stage)))
            assertEquals(stage == PairingStage.Response, canApprove(view(stage, PairingRole.Initiator)))
        }
    }

    @Test fun theUnverifiedNameIsShownSafely() {
        assertNull(shownName(null))
        assertNull(shownName(" \u202E\n "))
        assertEquals("Samevil", shownName("Sam\u202E\nevil"))
        assertEquals("\uD83D\uDE00".repeat(64), shownName("\uD83D\uDE00".repeat(100)))
    }

    @Test fun successIsNeverClaimedFromLocalApproval() {
        val waiting = view(PairingStage.Paired, route = Route.Active).copy(awaitingPeer = true)
        assertEquals("Waiting for the other phone", routeOptions(waiting).headline)
        assertEquals(PairingPanel.ResponseQr, panel(waiting, false, false))
        val confirmed = waiting.copy(awaitingPeer = false, peerConfirmed = true)
        assertEquals("Pairing successful", routeOptions(confirmed).headline)
        assertEquals(PairingPanel.Outcome, panel(confirmed, false, false))
    }

    @Test fun theTimeRunsOutOnlyWhileSomethingIsStillOpen() {
        val now = Instant.parse("2026-12-30T12:00:00Z")
        fun PairingView.until(seconds: Long) = copy(expiresAt = now.plusSeconds(seconds))
        val answered = view(PairingStage.Paired).copy(awaitingPeer = true)
        val invitation = view(PairingStage.Invitation, PairingRole.Initiator)
        for (open in listOf(answered, invitation, view(PairingStage.Review))) {
            assertFalse(ranOut(open.until(1), now))
            assertTrue(ranOut(open.until(0), now))
        }
        assertTrue(ranOut(view(PairingStage.Expired), now))
        assertFalse("complete", ranOut(answered.copy(awaitingPeer = false, peerConfirmed = true).until(-60), now))
        assertFalse("approved in time", ranOut(view(PairingStage.Paired, PairingRole.Initiator).copy(awaitingPeer = true).until(-60), now))
        assertEquals("7 min left", timeLeft(invitation.until(361), now))
        assertEquals("less than a minute left", timeLeft(invitation.until(59), now))
        // Only the inviting phone knows exactly when it began.
        assertEquals("at most 7 min left", timeLeft(answered.until(361), now))
        assertNull(timeLeft(invitation.until(0), now))
    }

    @Test fun theChatListSaysWhatAnUnfinishedPairingNeeds() {
        val now = Instant.parse("2026-12-30T12:00:00Z")
        val answered = view(PairingStage.Paired).copy(awaitingPeer = true, displayHint = "Sam", expiresAt = now.plusSeconds(400))
        val entry = pairingEntry(answered, now)!!
        assertEquals("Pairing with Sam", entry.title)
        assertTrue(entry.text, entry.text.startsWith("Open ARQS Chat on their phone to finish") && entry.text.endsWith("At most 7 min left."))
        assertTrue(pairingEntry(answered, now.plusSeconds(400))!!.over)
        assertNull(pairingEntry(answered.copy(awaitingPeer = false, peerConfirmed = true), now))
        assertNull(pairingEntry(view(PairingStage.Cancelled), now))
        assertNotNull(pairingEntry(view(PairingStage.Invitation, PairingRole.Initiator), now))
        assertNotNull(pairingEntry(view(PairingStage.Paired, PairingRole.Initiator).copy(awaitingPeer = true), now))
    }

    @Test fun discardNeverDependsOnUiMemory() {
        Route.entries.forEach { assertFalse(routeOptions(view(PairingStage.Paired, route = it)).discard) }
        val pending = routeOptions(view(PairingStage.Paired, route = Route.Pending))
        assertTrue(pending.retry && pending.keepIdentityOnly && pending.removeContact)
        assertTrue(pending.headline.contains("not confirmed"))
        assertFalse(routeOptions(view(PairingStage.Paired)).retry)
    }

    @Test fun linkedAndIdentityOnlyOutcomes() {
        val linked = routeOptions(view(PairingStage.Paired, route = Route.Active))
        assertFalse(linked.retry || linked.discard || linked.removeContact)
        val identity = routeOptions(view(PairingStage.Paired, mode = PairingMode.IdentityOnly))
        assertFalse(identity.retry)
        assertTrue(identity.discard)
        assertTrue(identity.detail.contains("cannot confirm"))
    }

    @Test fun aPublishedContactIsRemovedAndNotDiscarded() {
        val published = view(PairingStage.Paired, mode = PairingMode.IdentityOnly).copy(published = true)
        assertFalse(routeOptions(published).discard)
        assertTrue(routeOptions(published).removeContact)
    }

    @Test fun panelsFollowTheCoordinatorStages() {
        fun inviter(stage: PairingStage) = view(stage, PairingRole.Initiator)
        assertEquals(PairingPanel.Invitation, panel(inviter(PairingStage.Invitation), false, false))
        assertEquals(PairingPanel.Invitation, panel(inviter(PairingStage.IdentityOnly), false, false))
        assertEquals(PairingPanel.Review, panel(inviter(PairingStage.Response), false, false))
        assertEquals(PairingPanel.Invitation, panel(inviter(PairingStage.Response), true, false))
        assertEquals(PairingPanel.Outcome, panel(inviter(PairingStage.Paired), false, false))
        assertEquals(PairingPanel.Review, panel(view(PairingStage.Review), false, false))
        assertEquals(PairingPanel.ResponseQr, panel(view(PairingStage.Paired), false, false))
        assertEquals(PairingPanel.Outcome, panel(view(PairingStage.Paired), false, true))
        assertEquals(PairingPanel.Ended, panel(view(PairingStage.Cancelled), false, false))
    }

    @Test fun responseIsExportedWithoutWaitingForTheRoute() = runTest {
        val engine = RecordingEngine()
        var exported = false
        var finished = false
        approveAndContinue(
            engine, backgroundScope, view(), null,
            { exported = true }, { finished = true },
        )
        runCurrent() // The route attempt is in the background scope, which advanceUntilIdle does not wait for.
        assertTrue(exported)
        assertEquals("RetryPairingRoute", engine.calls[2])
        assertFalse(finished)
        assertEquals("ApprovePairing", engine.calls[0])
        assertEquals("export", engine.calls[1])
        assertNull(engine.approved!!.replace)
    }

    @Test fun rejectedApprovalDoesNothingElse() = runTest {
        val rejected = Admission.Rejected(ChatError(ErrorCode.VerificationRequired, false, NextAction.Review))
        val engine = RecordingEngine(rejected)
        val result = approveAndContinue(
            engine, backgroundScope, view(), null,
            { fail("exported") }, { fail("route") },
        )
        advanceUntilIdle()
        assertEquals(rejected, result)
        assertEquals(listOf("ApprovePairing"), engine.calls)
    }
}
