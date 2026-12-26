package us.voidpoint.arqs.chat.ui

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
        assertEquals("Waiting for the other device", routeOptions(waiting).headline)
        assertEquals(PairingPanel.ResponseQr, panel(waiting, false, false))
        val confirmed = waiting.copy(awaitingPeer = false, peerConfirmed = true)
        assertEquals("Pairing successful", routeOptions(confirmed).headline)
        assertEquals(PairingPanel.Outcome, panel(confirmed, false, false))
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
