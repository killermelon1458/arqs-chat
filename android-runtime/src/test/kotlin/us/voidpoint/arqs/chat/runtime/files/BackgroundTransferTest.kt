package us.voidpoint.arqs.chat.runtime.files

import org.junit.Assert.assertNotEquals
import us.voidpoint.arqs.chat.contract.DownloadLimits
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.core.ports.CHAT_FEATURES
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.connect

/** What keeps the app running, and how far a background job takes a transfer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class BackgroundTransferTest {
    private val network = Network()
    private val nodes = mutableListOf<Node>()
    private fun node(quietRounds: Int = 0, resumeRounds: Int = quietRounds) =
        Node(network, CHAT_FEATURES, quietRounds = quietRounds, resumeRounds = resumeRounds).also { nodes += it }

    @After fun tearDown() = runBlocking {
        nodes.forEach {
            it.runtime.shutdown()
            it.close()
        }
    }

    private suspend fun offer(alice: Node, bob: Node, size: Int = 3_000_000): UUID {
        connect(alice, bob)
        alice.runtime.sync(); bob.runtime.sync(); alice.runtime.sync()
        val source = java.io.File.createTempFile("large", ".bin")
            .apply { writeBytes(Random(size).nextBytes(size)); deleteOnExit() }
        val id = UUID.randomUUID()
        alice.runtime.transfers.send(alice.conversationId(bob), id, "a.bin", "application/octet-stream", source) { null }
        return id
    }

    private fun Node.state(id: UUID) = chat.transferDao().byId(id.toString()).singleOrNull()?.state

    private fun Node.activity() = runtime.transfers.activity()

    @Test
    fun aFreshOfferKeepsTheSenderRunningForTenMinutes() = runBlocking {
        val alice = node()
        val bob = node()
        offer(alice, bob)
        assertEquals(1, alice.activity().offered)
        alice.now += OFFER_HOLD_MS
        assertFalse(alice.activity().running)
    }

    @Test
    fun bothSidesRunUntilTheTransferEndsOrGoesQuiet() = runBlocking {
        val alice = node()
        val bob = node()
        val id = offer(alice, bob)
        alice.runtime.sync(); bob.runtime.sync()
        assertFalse("an offer nobody took does not hold the receiver", bob.activity().running)
        bob.runtime.transfers.download(bob.conversationId(alice), id)
        assertEquals(1, bob.activity().receiving)
        bob.runtime.sync(); alice.runtime.sync()
        assertEquals(1, alice.activity().sending)

        val quiet = bob.now
        bob.now += QUIET_LIMIT_MS
        assertFalse(bob.activity().running)
        bob.now = quiet

        bob.runtime.transfers.pause(bob.conversationId(alice), id, true)
        assertFalse("paused by its own user", bob.activity().running)
        assertEquals("the notification can say it is paused", 1, bob.activity().paused)
        bob.runtime.transfers.pause(bob.conversationId(alice), id, false)

        repeat(60) { alice.runtime.sync(); bob.runtime.sync() }
        assertEquals("Done", alice.state(id))
        assertEquals("Done", bob.state(id))
        assertFalse(alice.activity().running)
        assertFalse(bob.activity().running)
    }

    @Test
    fun oneBackgroundJobSitsOutTheOtherSidesPauses() = runBlocking {
        // Both jobs run at once, as on two devices; each has to wait for the other many times.
        // Much patience: on a busy computer the other side can take long over one step.
        val alice = node(quietRounds = 100)
        val bob = node(quietRounds = 100)
        val id = offer(alice, bob, 12_000_000)
        alice.runtime.sync(); bob.runtime.sync()
        bob.runtime.transfers.download(bob.conversationId(alice), id)
        kotlinx.coroutines.coroutineScope {
            launch { bob.runtime.sync() }
            launch { alice.runtime.sync() }
        }
        assertEquals("Done", bob.state(id))
    }

    @Test
    fun aNotificationNamesNobodyUnlessAsked() = runBlocking {
        val alice = node()
        val bob = node()
        val id = offer(alice, bob)
        alice.runtime.sync(); bob.runtime.sync()
        bob.runtime.transfers.download(bob.conversationId(alice), id)
        val hidden = bob.runtime.transfers.items(false) { "Alice" }.single()
        assertEquals(null, hidden.name)
        assertEquals(null, hidden.contact)
        assertTrue(hidden.moving)
        val named = bob.runtime.transfers.items(true) { "Alice" }.single()
        assertEquals("a.bin", named.name)
        assertEquals("Alice", named.contact)
    }

    @Test
    fun anOfferDownloadsByItselfOnlyWithinTheLimitAndWaitsForWifiOnMobileData() = runBlocking {
        val alice = node()
        val bob = node()
        bob.downloads.save(null, DownloadLimits(wifi = 1L shl 30, mobile = 1L shl 20))
        val id = offer(alice, bob, 12_000_000)
        alice.runtime.sync(); bob.runtime.sync()
        bob.runtime.pumpTransfers()
        assertEquals("started without a tap", "Accepted", bob.state(id))

        // Over the mobile limit once the network is metered: nothing more is asked for.
        bob.metered = true
        assertEquals(1, bob.activity().held)
        repeat(30) { alice.runtime.sync(); bob.runtime.sync() }
        assertNotEquals("Done", bob.state(id))

        bob.runtime.transfers.useMobileData(bob.conversationId(alice), id)
        repeat(120) { bob.now += 2_000; alice.now += 2_000; alice.runtime.sync(); bob.runtime.sync() }
        assertEquals("Done", bob.state(id))
    }

    @Test
    fun aDownloadHeldForHoursIsAskedForByTheSystemAndEndsInOneBackgroundRunOnWifi() = runBlocking {
        val alice = node()
        val bob = node(resumeRounds = 20)
        bob.downloads.save(null, DownloadLimits(wifi = 1L shl 30, mobile = 1L shl 20))
        val id = offer(alice, bob, 4_000_000)
        alice.runtime.sync(); bob.runtime.sync()
        bob.runtime.pumpTransfers()
        bob.metered = true
        repeat(20) { alice.runtime.sync(); bob.runtime.sync() }
        assertTrue("the system was asked to wait for Wi-Fi", bob.scheduler.awaitingWifi)
        assertTrue(bob.runtime.wantsWifi())
        assertFalse("still on mobile data", bob.runtime.wifiDownloadDelayed())

        bob.now += 6 * 3_600_000L
        alice.now += 6 * 3_600_000L
        bob.metered = false
        assertTrue(bob.runtime.wifiDownloadDelayed())
        val run = async(Dispatchers.Default) { bob.runtime.sync() }
        // The other device is woken a little later, and answers as often as it is asked.
        delay(2_000)
        while (run.isActive) { alice.now += 2_000; bob.now += 2_000; alice.runtime.sync(); delay(100) }
        assertEquals("Done", bob.state(id))
        assertFalse("nothing left to wait for", bob.scheduler.awaitingWifi)
    }

    @Test
    fun aFileOverTheLimitOrTooBigForTheSpaceWaitsToBeAskedFor() = runBlocking {
        val alice = node()
        val bob = node()
        bob.downloads.save(null, DownloadLimits(wifi = 1L shl 20, mobile = 0))
        val id = offer(alice, bob, 3_000_000)
        alice.runtime.sync(); bob.runtime.sync()
        bob.runtime.pumpTransfers()
        assertEquals("Offered", bob.state(id))
        // Raising the limit later does not start what was already waiting.
        bob.downloads.save(null, DownloadLimits(wifi = DownloadLimits.NO_LIMIT))
        bob.runtime.sync(); bob.runtime.pumpTransfers()
        assertEquals("Offered", bob.state(id))
    }
}

