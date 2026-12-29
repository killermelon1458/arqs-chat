package us.voidpoint.arqs.chat.runtime.pairing

import kotlinx.coroutines.runBlocking
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.core.lifecycle.LifecycleEngine
import us.voidpoint.arqs.chat.runtime.lifecycle.E2eeTrustRevoker
import us.voidpoint.arqs.chat.runtime.lifecycle.PairingRouteSessions
import us.voidpoint.arqs.chat.runtime.lifecycle.RoomLifecycleStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Route
import us.voidpoint.arqs.chat.runtime.storage.ServerEnrollmentMode
import us.voidpoint.arqs.chat.runtime.storage.ServerEntity
import us.voidpoint.arqs.chat.runtime.storage.ServerState

/**
 * A pairing is only marked active on the server account it was made under, with its route saved.
 * The coordinator here keeps the client it was built with, as maintenance does across a change.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PairingAccountTest {
    private val relay = FakeRelay()
    private val alice = TestParty(relay = relay)
    private val bob = TestParty(relay = relay)
    private val dao get() = alice.chatStore.transportDao()

    @After fun tearDown() { alice.close(); bob.close() }

    /** Approved on both sides, with bob's redemption done; alice has yet to confirm the link. */
    private fun answered(): PairingSession {
        val start = alice.startRouted()
        val accepted = bob.approve(bob.import(alice.export(start)), alice)
        bob.routeResult(accepted).ok()
        return alice.approve(alice.import(bob.export(accepted)), bob)
    }

    private fun rows(linkId: String) = alice.chatStore.supportDatabase()
        .query("SELECT serverId, status FROM route WHERE linkId = ?", arrayOf<Any>(linkId))
        .use { c -> generateSequence { if (c.moveToNext()) c.getInt(0) to c.getString(1) else null }.toList() }

    private fun cleanupTargets() = dao.dueCleanup(Long.MAX_VALUE, Int.MAX_VALUE).map { it.targetKind }

    private fun assertNeverActiveWithoutRow(session: PairingSession) {
        assertNotEquals(Route.Active, alice.session(session).route)
    }

    @Test
    fun aRouteIsSavedWithAnActivePairing() {
        val session = answered()
        val old = dao.activeServer()!!.id

        assertEquals(Route.Active, alice.routeResult(session).ok().route)

        assertEquals(listOf(old to "Active"), rows(relay.links.single().id.toString()))
    }

    @Test
    fun aRetryStartedAfterTheServerChangedDoesNotActivate() {
        val session = answered()
        alice.useAccount(origin = "https://other.example")

        alice.routeResult(session).rejected()

        assertNeverActiveWithoutRow(session)
        assertTrue("its route is given up", alice.session(session).routeAbandoned)
    }

    @Test
    fun aNewAccountAtTheSameServerDoesNotActivate() {
        val session = answered()
        alice.useAccount()

        alice.routeResult(session).rejected()

        assertNeverActiveWithoutRow(session)
    }

    @Test
    fun aServerChangedDuringTheListLeavesACleanupRecordForTheOldAccount() {
        val session = answered()
        val old = dao.activeServer()!!.id
        val link = relay.links.single().id.toString()
        alice.transport!!.onList = {
            alice.transport.onList = {}
            alice.useAccount(origin = "https://other.example")
        }

        alice.routeResult(session).rejected()

        assertNeverActiveWithoutRow(session)
        assertEquals(listOf(old to "CleanupPending"), rows(link))
        assertEquals(listOf("life.Link"), cleanupTargets())
    }

    @Test
    fun aRouteGivenUpAndAServerChangedDuringTheListStillRecordsTheLink() {
        val session = answered()
        val old = dao.activeServer()!!.id
        val link = relay.links.single().id.toString()
        alice.transport!!.onList = {
            alice.transport.onList = {}
            alice.coordinator.keepIdentityOnly(session.id).ok()
            alice.useAccount(origin = "https://other.example")
        }

        alice.routeResult(session)

        assertNeverActiveWithoutRow(session)
        assertEquals(listOf(old to "CleanupPending"), rows(link))
    }

    @Test
    fun theCleanupRecordRevokesTheLinkOnTheAccountThatHoldsIt() {
        val session = answered()
        val old = dao.activeServer()!!.id
        alice.transport!!.onList = {
            alice.transport.onList = {}
            alice.useAccount(origin = "https://other.example")
        }
        alice.routeResult(session).rejected()
        assertEquals("not revoked yet", 1, relay.links.size)

        alice.restart()
        val asked = mutableListOf<Int>()
        val lifecycle = LifecycleEngine(
            RoomLifecycleStore(alice.chatStore), E2eeTrustRevoker(alice.e2ee), PairingRouteSessions { null },
            { server -> asked += server; alice.transport.takeIf { server == old } },
            { _, _ -> false }, { _, _, _ -> Admission.Accepted(Unit) }, System::currentTimeMillis,
        )
        runBlocking { lifecycle.runCleanup() }

        assertEquals(listOf(old), asked)
        assertTrue(relay.links.isEmpty())
    }

    @Test
    fun aServerChangedBeforeRedemptionStopsIt() {
        val start = alice.startRouted()
        val accepted = bob.approve(bob.import(alice.export(start)), alice)
        bob.transport!!.onList = {
            bob.transport.onList = {}
            bob.useAccount(origin = "https://other.example")
        }

        bob.routeResult(accepted)

        assertEquals(0, bob.transport.redeemCalls)
        assertNotEquals(Route.Active, bob.session(accepted).route)
    }

    @Test
    fun withNoServerRecordedNothingIsActivated() {
        val session = answered()
        alice.retireAccount()

        alice.routeResult(session).rejected()

        assertNeverActiveWithoutRow(session)
    }
}
