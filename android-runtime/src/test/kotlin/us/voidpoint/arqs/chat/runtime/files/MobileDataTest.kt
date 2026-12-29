package us.voidpoint.arqs.chat.runtime.files

import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.DownloadLimits
import us.voidpoint.arqs.chat.core.ports.CHAT_FEATURES
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.connect

/** Every way a transfer meets mobile data: either side, both switches, waiting, restarts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class MobileDataTest {
    private val network = Network()
    private val nodes = mutableListOf<Node>()

    private fun node(features: List<String> = CHAT_FEATURES, mobile: Long = 1L shl 20, wifi: Long = 8L shl 20) =
        Node(network, features).also {
            nodes += it
            it.downloads.save(null, DownloadLimits(wifi, mobile))
        }

    @After fun tearDown() = runBlocking {
        nodes.forEach {
            it.runtime.shutdown()
            it.close()
        }
    }

    private lateinit var alice: Node
    private lateinit var bob: Node

    private suspend fun pair(
        aliceFeatures: List<String> = CHAT_FEATURES, bobFeatures: List<String> = CHAT_FEATURES, mobile: Long = 1L shl 20,
    ) {
        alice = node(aliceFeatures, mobile)
        bob = node(bobFeatures, mobile)
        connect(alice, bob)
        round(); round()
    }

    /** How the app names a send of alice's to bob in the download store. */
    private fun sendScope(id: UUID) =
        "${alice.chat.installationDao().contact(alice.contactId(bob))!!.relationshipId}:out:$id"

    private suspend fun send(size: Int, agreed: Boolean = false): UUID {
        val source = java.io.File.createTempFile("large", ".bin")
            .apply { writeBytes(Random(size).nextBytes(size)); deleteOnExit() }
        val id = UUID.randomUUID()
        if (agreed) alice.downloads.markConfirmed(sendScope(id))
        alice.runtime.transfers.send(alice.conversationId(bob), id, "a.bin", "application/octet-stream", source) { null }
        return id
    }

    private suspend fun round() {
        alice.now += 2_000; bob.now += 2_000
        alice.runtime.sync(); bob.runtime.sync()
    }

    private suspend fun rounds(n: Int = 60) = repeat(n) { round() }

    private fun Node.record(id: UUID) = chat.transferDao().byId(id.toString()).single()
    private fun Node.state(id: UUID) = record(id).state
    private fun download(id: UUID) = bob.runtime.transfers.download(bob.conversationId(alice), id)

    @Test
    fun anOfferOnMobileDataWithinTheWifiLimitWaitsAndStartsOnWifi() = runBlocking {
        pair()
        bob.metered = true
        val id = send(3_000_000)
        rounds(10)
        assertEquals("Offered", bob.state(id))
        assertTrue(bob.runtime.wantsWifi())
        bob.restart()
        rounds(5)
        assertEquals("still waiting after a restart", "Offered", bob.state(id))
        bob.metered = false
        rounds()
        assertEquals("Done", bob.state(id))
    }

    @Test
    fun theLocalCheckNoticesWifiThatNoCallbackReported() = runBlocking {
        pair()
        bob.metered = true
        send(3_000_000)
        rounds(10)
        assertFalse(bob.runtime.missedWifi())
        bob.metered = false
        assertTrue(bob.runtime.missedWifi())
        assertFalse("told once", bob.runtime.missedWifi())
    }

    @Test
    fun noDownloadsOnMobileDataIsAWaitToo() = runBlocking {
        pair(mobile = DownloadLimits.NEVER)
        bob.metered = true
        val id = send(900_000)
        rounds(10)
        assertEquals("Offered", bob.state(id))
        bob.metered = false
        rounds()
        assertEquals("Done", bob.state(id))
    }

    @Test
    fun aFileOverTheWifiLimitWaitsOnlyWhenToldTo() = runBlocking {
        pair()
        bob.metered = true
        val id = send(12_000_000, agreed = true)
        rounds(10)
        bob.metered = false
        rounds(5)
        assertEquals("over the Wi-Fi limit: nothing by itself", "Offered", bob.state(id))
        bob.metered = true
        bob.runtime.transfers.waitForWifi(bob.conversationId(alice), id)
        rounds(5)
        assertEquals("Offered", bob.state(id))
        bob.metered = false
        rounds(200)
        assertEquals("Done", bob.state(id))
    }

    @Test
    fun aSendMovedToMobileDataWaitsSaysSoAndGoesOnOverWifi() = runBlocking {
        pair()
        val id = send(6_000_000)
        rounds(2)
        assertNotEquals("Done", bob.state(id))
        alice.metered = true
        rounds(3)
        val moved = alice.record(id).chunkSends
        rounds(10)
        assertEquals("nothing more leaves on mobile data", moved, alice.record(id).chunkSends)
        assertNotEquals("Done", bob.state(id))
        assertEquals("WaitingForWifi", bob.record(id).peerHold)
        alice.restart()
        rounds(5)
        assertEquals("still held after a restart", moved, alice.record(id).chunkSends)
        alice.metered = false
        rounds(200)
        assertEquals("Done", bob.state(id))
        assertEquals("Running", bob.record(id).peerHold)
    }

    @Test
    fun aSendStartedOnMobileDataWaitsUntilAgreedTo() = runBlocking {
        pair()
        alice.metered = true
        val id = send(3_000_000)
        rounds(10)
        assertEquals(0L, alice.record(id).chunkSends)
        assertEquals("WaitingForWifi", bob.record(id).peerHold)
        alice.downloads.markConfirmed(sendScope(id))
        rounds()
        assertEquals("Done", bob.state(id))
    }

    @Test
    fun aSendAgreedToKeepsGoingOnMobileData() = runBlocking {
        pair()
        val id = send(3_000_000, agreed = true)
        alice.metered = true
        rounds()
        assertEquals("Done", bob.state(id))
    }

    @Test
    fun aPersonsPauseIsNotEndedByWifi() = runBlocking {
        pair()
        val id = send(6_000_000)
        rounds(2)
        bob.metered = true
        rounds(3)
        bob.runtime.transfers.pause(bob.conversationId(alice), id, true)
        bob.metered = false
        rounds(10)
        assertNotEquals("Done", bob.state(id))
        assertTrue(bob.record(id).pausedByUser)
        bob.runtime.transfers.pause(bob.conversationId(alice), id, false)
        rounds(200)
        assertEquals("Done", bob.state(id))
    }

    @Test
    fun eitherSideCancelsAWaitingTransfer() = runBlocking {
        pair()
        bob.metered = true
        val first = send(3_000_000)
        rounds(5)
        bob.runtime.transfers.cancel(bob.conversationId(alice), first)
        bob.metered = false
        rounds(10)
        assertEquals("Cancelled", bob.state(first))
        assertEquals("Cancelled", alice.state(first))
        alice.metered = true
        val second = send(2_000_000)
        rounds(5)
        alice.runtime.transfers.cancel(alice.conversationId(bob), second)
        alice.metered = false
        rounds(10)
        assertEquals("Cancelled", bob.state(second))
    }

    @Test
    fun anOlderAppIsToldOfAPauseThatEndsByItself() = runBlocking {
        pair(bobFeatures = CHAT_FEATURES - "wifi1")
        alice.metered = true
        val id = send(3_000_000)
        rounds(10)
        assertEquals("Paused", bob.record(id).peerHold)
        alice.metered = false
        rounds()
        assertEquals("Done", bob.state(id))
    }

    // Codex review of 0.25.1

    @Test
    fun aChoiceForOneFileNeverAppliesToAnotherWithTheSameId() = runBlocking {
        val never = DownloadLimits.NEVER
        val bob = node(mobile = never, wifi = never)
        val carol = node()
        val dave = node()
        connect(carol, bob)
        connect(dave, bob)
        suspend fun all() = repeat(6) {
            listOf(carol, dave, bob).forEach { it.now += 2_000; it.runtime.sync() }
        }
        all()
        val id = UUID.randomUUID()
        for (sender in listOf(carol, dave)) {
            val source = java.io.File.createTempFile("large", ".bin")
                .apply { writeBytes(Random(sender.identity.hashCode()).nextBytes(3_000_000)); deleteOnExit() }
            sender.runtime.transfers.send(sender.conversationId(bob), id, "a.bin", "a/b", source) { null }
        }
        bob.metered = true
        all()
        fun state(sender: Node) = bob.chat.transferDao().byId(id.toString())
            .single { row -> row.context == bob.chat.installationDao().contact(bob.contactId(sender))!!.relationshipId }.state
        assertEquals("Offered", state(carol))
        assertEquals("Offered", state(dave))
        bob.runtime.transfers.waitForWifi(bob.conversationId(dave), id)
        bob.metered = false
        all()
        assertEquals("never asked for", "Offered", state(carol))
        assertNotEquals("Offered", state(dave))
    }

}
