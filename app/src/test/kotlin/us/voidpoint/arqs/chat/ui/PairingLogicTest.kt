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
        // An approval that is being recorded may count already, so the page to finish it stays.
        for (open in listOf(view(PairingStage.Review), view(PairingStage.Response, PairingRole.Initiator))) {
            assertTrue(ranOut(open.until(0), now))
            assertFalse(ranOut(open.copy(approvalRecorded = true).until(0), now))
            assertNull(countdown(open.copy(approvalRecorded = true).until(60), now))
        }
    }

    private val noon = Instant.parse("2026-12-31T12:00:00.250Z")

    @Test fun theCountdownIsShownWhereverTimeCanRunOut() {
        fun PairingView.until(seconds: Long) = copy(expiresAt = noon.plusSeconds(seconds))
        for (stage in listOf(PairingStage.Invitation, PairingStage.IdentityOnly, PairingStage.Response)) {
            assertEquals("Expires in 9:26", countdown(view(stage, PairingRole.Initiator).until(566), noon)!!.text)
        }
        val answered = view(PairingStage.Paired).copy(awaitingPeer = true)
        for (open in listOf(view(PairingStage.Review), answered)) {
            assertEquals("Expires in at most 9:26", countdown(open.until(566), noon)!!.text)
            assertEquals("Expires in 9:20", countdown(open.copy(statedEnd = noon.plusSeconds(560)).until(566), noon)!!.text)
        }
        val done = listOf(
            answered.copy(awaitingPeer = false, peerConfirmed = true), view(PairingStage.Paired, PairingRole.Initiator).copy(awaitingPeer = true),
            view(PairingStage.Cancelled), view(PairingStage.Expired),
        )
        for (over in done) assertNull(countdown(over.until(300), noon))
        assertNull(countdown(view(PairingStage.Review).until(0), noon))
        assertNull(countdown(view(PairingStage.Review), noon))
    }

    @Test fun theCountdownStandsOutInTheLastMinuteAndIsNotReadOutEverySecond() {
        fun at(seconds: Long) = countdown(noon.plusSeconds(seconds), noon)
        assertEquals("Expires in 10:00", at(600).text)
        assertEquals("never more than the full time", "Expires in 10:00", at(5_000).text)
        assertEquals("Expires in 1:00", at(60).text)
        assertEquals("Expires in 0:09", at(9).text)
        assertEquals("Expires in 0:00", at(-3).text)
        assertEquals(listOf(false, true), listOf(at(60).urgent, at(59).urgent))
        assertEquals(listOf("Expires in 9 minutes"), (540L..599).map { at(it).spoken }.distinct())
        assertEquals("Expires in 1 minute", at(61).spoken)
        assertEquals("Expires in less than a minute", at(59).spoken)
        // Two phones that look at different moments of one second show the same.
        assertEquals(1, listOf(0L, 400, 749).map { countdown(noon.plusSeconds(100), noon.plusMillis(it)).text }.distinct().size)
    }

    @Test fun aStatedEndThatHasPassedOnlySaysSo() {
        val open = view(PairingStage.Review).copy(expiresAt = noon.plusSeconds(120), statedEnd = noon)
        assertTrue(probablyOver(open, noon))
        assertFalse(ranOut(open, noon))
        assertTrue(canApprove(open))
        assertEquals("Time probably over", countdown(open, noon)!!.text)
        assertTrue(countdown(open, noon)!!.urgent)
        assertEquals("Tap to review and approve it.", pairingEntry(open, noon)!!.text)
        assertFalse(pairingEntry(open, noon)!!.over)
        assertTrue(ranOut(open, noon.plusSeconds(120)))
        assertFalse("its own limit has passed", probablyOver(open, noon.plusSeconds(120)))
        // The inviting phone knows for certain, whatever is stated.
        assertFalse(probablyOver(open.copy(role = PairingRole.Initiator, stage = PairingStage.Response), noon))
    }

    @Test fun theChatListSaysWhatAnUnfinishedPairingNeeds() {
        val now = Instant.parse("2026-12-30T12:00:00Z")
        val answered = view(PairingStage.Paired).copy(awaitingPeer = true, displayHint = "Sam", expiresAt = now.plusSeconds(400))
        val entry = pairingEntry(answered, now)!!
        assertEquals("Pairing with Sam", entry.title)
        assertTrue(entry.text, entry.text.startsWith("Open ARQS Chat on their phone to finish"))
        assertEquals("Expires in at most 6:40", entry.countdown!!.text)
        assertTrue(pairingEntry(answered, now.plusSeconds(400))!!.over)
        assertNull(pairingEntry(answered, now.plusSeconds(400))!!.countdown)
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
