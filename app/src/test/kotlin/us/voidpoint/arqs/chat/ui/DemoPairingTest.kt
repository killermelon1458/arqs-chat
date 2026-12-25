package us.voidpoint.arqs.chat.ui

import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.fake.DemoEngine

/** The fake follows the stage sequence asserted by the PairingCoordinator tests. */
class DemoPairingTest {
    private suspend fun <T> ok(result: Admission<T>) = (result as Admission.Accepted).value
    private suspend fun DemoEngine.view(id: SessionId) = (pairing(id).first() as Load.Data).value
    private suspend fun DemoEngine.approve(id: SessionId) = ok(
        submit(Command.ApprovePairing(id, view(id).review!!, Verification.TrustedChannel, null, null)),
    )

    private suspend fun exchange(mode: PairingMode, invitationStage: PairingStage, pairedRoute: Route) {
        val inviter = DemoEngine()
        val responder = DemoEngine()
        val invite = ok(inviter.submit(Command.StartPairing(mode, null)))
        assertEquals(invitationStage, inviter.view(invite).stage)
        val answer = ok(responder.importPairing(ok(inviter.exportPairing(invite)), PairingSource.Camera))
        assertEquals(PairingStage.Review, responder.view(answer).stage)
        assertTrue(responder.exportPairing(answer) is Admission.Rejected)
        responder.approve(answer)
        assertEquals(PairingStage.Paired, responder.view(answer).stage)
        assertEquals(pairedRoute, responder.view(answer).route)
        val response = ok(responder.exportPairing(answer))
        assertEquals(invite, ok(inviter.importPairing(response, PairingSource.Camera)))
        assertEquals(PairingStage.Response, inviter.view(invite).stage)
        // The invitation can still be shown after a response arrives.
        ok(inviter.exportPairing(invite))
        inviter.approve(invite)
        assertEquals(PairingStage.Paired, inviter.view(invite).stage)
        assertTrue(inviter.submit(Command.CancelPairing(invite)) is Admission.Rejected)
    }

    @Test fun combinedExchange() = runTest { exchange(PairingMode.Combined, PairingStage.Invitation, Route.Pending) }

    @Test fun identityOnlyExchange() =
        runTest { exchange(PairingMode.IdentityOnly, PairingStage.IdentityOnly, Route.Missing) }

    @Test fun keepingWithoutRouteStaysPaired() = runTest {
        val engine = DemoEngine()
        val id = ok(
            engine.importPairing(
                PairingBytes("FAKE-PAIRING-invitation-Combined-${UUID.randomUUID()}".toByteArray()), PairingSource.Paste,
            ),
        )
        engine.approve(id)
        ok(engine.submit(Command.KeepIdentityOnly(id)))
        assertEquals(PairingStage.Paired, engine.view(id).stage)
        assertEquals(Route.Missing, engine.view(id).route)
        assertTrue(engine.submit(Command.RetryPairingRoute(id)) is Admission.Rejected)
    }
}
