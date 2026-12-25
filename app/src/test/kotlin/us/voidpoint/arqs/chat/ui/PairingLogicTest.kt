package us.voidpoint.arqs.chat.ui

import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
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
    @Test fun directDeviceIsOfferedOnlyForCameraScans() {
        assertTrue(Verification.InPerson in methods(PairingSource.Camera))
        listOf(PairingSource.Paste, PairingSource.File, null).forEach {
            assertEquals(listOf(Verification.TrustedChannel, Verification.IndependentFingerprint), methods(it))
        }
    }

    @Test fun nothingApprovesWithoutAnExplicitChoice() {
        assertFalse(canApprove(view(), null, ""))
        assertTrue(canApprove(view(), Verification.TrustedChannel, ""))
        assertFalse(canApprove(view(source = PairingSource.Paste), Verification.InPerson, ""))
        assertFalse(canApprove(view(), Verification.IndependentFingerprint, " "))
        assertTrue(canApprove(view(), Verification.IndependentFingerprint, "ab:cd"))
        assertFalse(canApprove(view(stage = PairingStage.Expired), Verification.TrustedChannel, ""))
    }

    @Test fun discardOnlyBeforeARouteAttempt() {
        val before = routeOptions(view(PairingStage.Paired), attempted = false)
        assertTrue(before.discard)
        assertFalse(before.removeContact)
        listOf(
            routeOptions(view(PairingStage.Paired), attempted = true),
            routeOptions(view(PairingStage.Paired, route = Route.Pending), attempted = false),
        ).forEach {
            assertFalse(it.discard)
            assertTrue(it.removeContact)
            assertTrue(it.keepIdentityOnly)
            assertTrue(it.headline.contains("not confirmed"))
        }
    }

    @Test fun linkedAndIdentityOnlyOutcomes() {
        val linked = routeOptions(view(PairingStage.Paired, route = Route.Active), true)
        assertFalse(linked.retry || linked.discard || linked.removeContact)
        val identity = routeOptions(view(PairingStage.IdentityOnly, mode = PairingMode.IdentityOnly), false)
        assertFalse(identity.retry || identity.discard)
        assertTrue(identity.detail.contains("cannot confirm"))
    }

    @Test fun panelsKeepTheInvitationOnDismissAndShowTheResponse() {
        val inviter = view(role = PairingRole.Initiator)
        assertEquals(PairingPanel.Review, panel(inviter, false, false))
        assertEquals(PairingPanel.Invitation, panel(inviter, true, false))
        assertEquals(PairingPanel.ResponseQr, panel(view(PairingStage.Response), false, false))
        assertEquals(PairingPanel.Outcome, panel(view(PairingStage.Response), false, true))
        assertEquals(PairingPanel.Ended, panel(view(PairingStage.Cancelled), false, false))
    }

    @Test fun responseIsExportedWithoutWaitingForTheRoute() = runTest {
        val engine = RecordingEngine()
        var exported = false
        var attempted = false
        var finished = false
        approveAndContinue(
            engine, backgroundScope, view(), Verification.TrustedChannel, "ignored", null,
            { exported = true }, { attempted = true }, { finished = true },
        )
        advanceUntilIdle()
        assertTrue(exported)
        assertTrue(attempted)
        assertFalse(finished)
        assertEquals("ApprovePairing", engine.calls[0])
        assertEquals("export", engine.calls[1])
        assertNull(engine.approved!!.matchedFingerprint)
    }

    @Test fun typedFingerprintIsPassedUnchanged() = runTest {
        val engine = RecordingEngine()
        approveAndContinue(
            engine, backgroundScope, view(), Verification.IndependentFingerprint, "ab-cd", null, {}, {}, {},
        )
        assertEquals("ab-cd", engine.approved!!.matchedFingerprint)
    }

    @Test fun rejectedApprovalDoesNothingElse() = runTest {
        val rejected = Admission.Rejected(ChatError(ErrorCode.VerificationRequired, false, NextAction.Review))
        val engine = RecordingEngine(rejected)
        val result = approveAndContinue(
            engine, backgroundScope, view(), Verification.TrustedChannel, "", null,
            { fail("exported") }, { fail("route") }, {},
        )
        advanceUntilIdle()
        assertEquals(rejected, result)
        assertEquals(listOf("ApprovePairing"), engine.calls)
    }
}
