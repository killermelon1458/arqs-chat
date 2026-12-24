package us.voidpoint.arqs.chat.runtime.pairing

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingStage
import us.voidpoint.arqs.chat.contract.Route
import us.voidpoint.arqs.e2ee.store.RelationshipState

/** Trust and route progress separately (plan step 5). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PairingProgressionTest {
    private val alice = TestParty()
    private val bob = TestParty()

    @After fun tearDown() { alice.close(); bob.close() }

    private fun pair(mode: PairingMode): PairingSession =
        bob.approve(bob.import(alice.export(alice.start(mode))), alice)

    @Test
    fun combinedPartialOutcomeSurvivesRestartAndArtifactExpiry() {
        val paired = pair(PairingMode.Combined)
        assertEquals(Route.Pending, paired.route)
        assertFalse(paired.remoteCompletionKnown)

        bob.clock.nowMillis += 60 * 60 * 1000
        bob.restart()
        val recovery = bob.coordinator.recoverPending()
        assertEquals(listOf(paired.id), recovery.routePending.map { it.id })
        assertTrue(recovery.sessions.isEmpty())
        val stored = bob.coordinator.session(paired.id)!!
        assertEquals(PairingStage.Paired, stored.stage)
        assertTrue(stored.needsRoute())
    }

    @Test
    fun identityOnlyHasNoRouteToRecover() {
        val paired = pair(PairingMode.IdentityOnly)
        assertEquals(Route.Missing, paired.route)
        assertTrue(bob.coordinator.recoverPending().routePending.isEmpty())
    }

    @Test
    fun keepingIdentityStopsRouteRetriesWithoutTouchingTrust() {
        val paired = pair(PairingMode.Combined)
        bob.coordinator.keepIdentityOnly(paired.id)
        val stored = bob.coordinator.session(paired.id)!!
        assertEquals(PairingStage.Paired, stored.stage)
        assertEquals(Route.Missing, stored.route)
        assertFalse(stored.needsRoute())
        assertTrue(bob.coordinator.recoverPending().routePending.isEmpty())
        assertTrue(bob.e2ee.relationships().single().state == RelationshipState.ACTIVE)
    }
}
