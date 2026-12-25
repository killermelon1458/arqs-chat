package us.voidpoint.arqs.chat.runtime.qualification

import android.app.job.JobScheduler
import android.os.PowerManager
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.contract.PairingBytes
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.contract.SendText
import us.voidpoint.arqs.chat.contract.SessionId
import us.voidpoint.arqs.chat.contract.Verification
import us.voidpoint.arqs.chat.runtime.pairing.PairingCoordinator
import us.voidpoint.arqs.chat.runtime.pairing.PairingResult
import us.voidpoint.arqs.chat.runtime.pairing.PairingSession
import us.voidpoint.arqs.chat.runtime.pairing.PublicationResult
import us.voidpoint.arqs.chat.runtime.pairing.SystemPairingClock
import us.voidpoint.arqs.chat.runtime.platform.AndroidWorkScheduler
import us.voidpoint.arqs.chat.runtime.storage.Appearance
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.EnrollmentStatus
import us.voidpoint.arqs.chat.runtime.storage.IdentityStatus
import us.voidpoint.arqs.chat.runtime.storage.InstallationEntity
import us.voidpoint.arqs.chat.runtime.storage.OutboxAttemptEntity
import us.voidpoint.arqs.chat.runtime.storage.OutboxItemEntity
import us.voidpoint.arqs.chat.runtime.storage.RouteEntity
import us.voidpoint.arqs.chat.runtime.storage.RouteState
import us.voidpoint.arqs.chat.runtime.storage.ServerEnrollmentMode
import us.voidpoint.arqs.chat.runtime.storage.ServerEntity
import us.voidpoint.arqs.chat.runtime.storage.ServerState

/**
 * Identity, pairing state and the queued outbox across a real process death. `seed` writes them
 * through the accepted engines, then waits to be killed by `am force-stop` with its databases
 * open; `verify` runs in the next process. Real Keystore, E2EE library and Room files; the relay
 * is replaced by [OfflineTransport], and the two peers live in further databases of this package.
 */
@RunWith(AndroidJUnit4::class)
class ProcessDeathTest {
    private val context = IntFixture.context
    private val names = listOf("int-a.db", "int-b.db", "int-c.db")

    private class Party(val chat: ChatStore) {
        val e2ee = IntFixture.e2ee(chat)
        val coordinator =
            PairingCoordinator(chat, e2ee, IntFixture.protector(), SystemPairingClock(), IntFixture.ORIGIN)
    }

    @Test fun seed() = runBlocking {
        IntFixture.requirePhase("seed")
        IntFixture.reportProcess()
        names.forEach { context.deleteDatabase(it) }
        IntFixture.clearState()
        val (alice, bob, carol) = names.map { Party(IntFixture.open(it)) }

        val before = IntFixture.aliases()
        val aliceId = alice.e2ee.initializeIdentity()
        assertEquals("one wrapping key per identity", 1, (IntFixture.aliases() - before).size)
        bob.e2ee.initializeIdentity()
        carol.e2ee.initializeIdentity()

        val endpoint = UUID.randomUUID().toString()
        alice.chat.inTransaction {
            alice.chat.installationDao().insertInstallation(
                InstallationEntity(
                    1, IdentityStatus.Available, EnrollmentStatus.Active, null, null, 1, Appearance.System, null,
                    true, true, 1, 1,
                ),
            )
            alice.chat.transportDao().insertServer(
                ServerEntity(
                    1, IntFixture.ORIGIN, ServerEnrollmentMode.Public, ServerState.Active, IntFixture.CREDENTIAL,
                    endpoint, endpoint, "active", 1, 1, null,
                ),
            )
        }

        // Alice and Bob: paired and published through the coordinator, with a route row.
        val keysBeforePairing = IntFixture.aliases().size
        val bobSession = respond(alice, bob)
        val approved = approve(alice, importResponse(alice, bob, bobSession))
        val published = alice.coordinator.publishContact(approved.id) as PublicationResult.Published
        IntFixture.report("keystore_keys_added_by_one_pairing", IntFixture.aliases().size - keysBeforePairing)
        alice.chat.transportDao().insertRoute(
            RouteEntity(
                id = "int-route", linkId = UUID.randomUUID().toString(), contactId = published.contactId,
                serverId = 1, localEndpoint = endpoint, remoteEndpoint = UUID.randomUUID().toString(),
                status = RouteState.Active, generation = 0, activeKey = published.contactId,
                createdAtMs = 1, updatedAtMs = 1, retiredAtMs = null,
            ),
        )

        // Alice and Carol: the response is imported and waits for Alice's review.
        val carolSession = respond(alice, carol)
        val review = importResponse(alice, carol, carolSession)

        // Two messages: one already attempted against an unreachable relay, one never attempted.
        val now = System.currentTimeMillis()
        val transport = OfflineTransport()
        val runtime = IntFixture.runtime(alice.chat, transport, NoScheduler()) { now }
        val conversation = ConversationId(UUID.fromString(published.conversationId))
        fun send(text: String) {
            val admitted = runtime.outbound.send(SendText(UUID.randomUUID(), conversation, text, null))
            assertTrue("$admitted", admitted is Admission.Accepted)
        }
        send("int attempted")
        runtime.drain()
        assertEquals(1, transport.submitted.size)
        send("int queued")

        val peer = approved.expectedPeerIdentityId!!
        IntFixture.saveState(
            JSONObject()
                .put("pid", Process.myPid())
                .put("now", now)
                .put("identity", aliceId)
                .put("peer", peer)
                .put("conversation", published.conversationId)
                .put("reviewSession", review.id.value.toString())
                .put("reviewFingerprint", review.fingerprint)
                .put("outbox", snapshot(alice.chat, peer))
                .put("aliases", JSONArray(IntFixture.aliases().sorted())),
        )

        if (IntFixture.argument("intHold") == "true") {
            IntFixture.report("ready", Process.myPid())
            Thread.sleep(120_000) // killed here, with the databases open
            throw AssertionError("the process was not stopped")
        }
    }

    @Test fun verify() = runBlocking {
        IntFixture.requirePhase("verify")
        IntFixture.reportProcess()
        val state = IntFixture.loadState()
        assertNotEquals("must be a new process", state.getInt("pid"), Process.myPid())
        val alice = Party(IntFixture.open(names[0]))
        val bob = Party(IntFixture.open(names[1]))
        val peer = state.getString("peer")
        val aliases = strings(state.getJSONArray("aliases"))

        assertEquals(state.getString("identity"), alice.e2ee.fingerprintHex())
        assertEquals(state.getJSONArray("outbox").toString(), snapshot(alice.chat, peer).toString())
        assertEquals("loading must not create or drop keys", aliases, IntFixture.aliases())

        val items = items(alice.chat, peer)
        val attempted = items.single { attempts(alice.chat, it).isNotEmpty() }
        val queued = items.single { it.id != attempted.id }
        val first = attempts(alice.chat, attempted).single()

        var now = state.getLong("now")
        val transport = OfflineTransport()
        val runtime = IntFixture.runtime(alice.chat, transport, NoScheduler()) { now }
        runtime.drain()
        runtime.drain()
        assertEquals("only the never-attempted message is due", 1, transport.submitted.size)
        assertEquals(1, attempts(alice.chat, queued).size)
        assertNotEquals(first.packetId, transport.submitted.single().id.toString())
        assertEquals(1, attempts(alice.chat, attempted).size)

        now += 60_000 // past the first retry delay including jitter
        transport.submitted.clear()
        runtime.drain()
        assertEquals(2, transport.submitted.size)
        assertTrue("same packet again", transport.submitted.any { it.id.toString() == first.packetId })
        val retried = attempts(alice.chat, attempted).single()
        assertArrayEquals(first.envelope, retried.envelope)
        assertEquals(first.retryCount + 1, retried.retryCount)
        assertEquals(first.retryDeadlineMs, retried.retryDeadlineMs)
        assertNotNull("the peer opens the stored envelope", bob.e2ee.open(retried.envelope).verifiedMessage)

        val id = SessionId(UUID.fromString(state.getString("reviewSession")))
        val pending = alice.coordinator.recoverPending().sessions.single { it.id == id }
        assertEquals(state.getString("reviewFingerprint"), pending.fingerprint)
        val approved = approve(alice, pending)
        assertTrue(alice.coordinator.publishContact(approved.id) is PublicationResult.Published)
        assertEquals(2, alice.chat.installationDao().activeContacts().size)
    }

    /** Run while the script holds the device in Doze or the package in standby. */
    @Test fun restricted() = runBlocking {
        IntFixture.requirePhase("restricted")
        IntFixture.reportProcess()
        val state = IntFixture.loadState()
        val idle = context.getSystemService(PowerManager::class.java).isDeviceIdleMode
        IntFixture.report("device_idle_mode", idle)
        if (IntFixture.argument("intExpectIdle") == "true") assertTrue("device is not in Doze", idle)

        val alice = Party(IntFixture.open(names[0]))
        val bob = Party(IntFixture.open(names[1]))
        assertEquals(state.getString("identity"), alice.e2ee.fingerprintHex())
        val items = items(alice.chat, state.getString("peer"))
        assertEquals(2, items.size)
        val envelope = attempts(alice.chat, items.first()).last().envelope
        assertNotNull(bob.e2ee.open(envelope).verifiedMessage)

        val jobs = context.getSystemService(JobScheduler::class.java)
        assertNotNull(jobs.getPendingJob(AndroidWorkScheduler.PERIODIC))
        assertNotNull(jobs.getPendingJob(AndroidWorkScheduler.DUE))
    }

    private fun respond(initiator: Party, responder: Party): PairingSession {
        val started = ok(initiator.coordinator.startPairing(PairingMode.IdentityOnly, null))
        val invitation = export(initiator, started)
        val imported = ok(responder.coordinator.importPairing(invitation, PairingSource.Paste))
        approve(responder, imported)
        return imported
    }

    private fun importResponse(initiator: Party, responder: Party, session: PairingSession): PairingSession =
        ok(initiator.coordinator.importPairing(export(responder, session), PairingSource.Paste))

    private fun export(party: Party, session: PairingSession): PairingBytes =
        (party.coordinator.exportPairing(session.id) as Admission.Accepted<PairingBytes>).value

    private fun approve(party: Party, session: PairingSession): PairingSession = ok(
        party.coordinator.approvePairing(session.id, session.review!!, Verification.TrustedChannel, null, null),
    )

    private fun ok(result: PairingResult): PairingSession {
        assertTrue("$result", result is PairingResult.Ok)
        return (result as PairingResult.Ok).session
    }

    private fun items(chat: ChatStore, peer: String): List<OutboxItemEntity> =
        chat.outboxDao().outboxFor(peer, "Message").sortedBy { it.id }

    private fun attempts(chat: ChatStore, item: OutboxItemEntity): List<OutboxAttemptEntity> =
        chat.outboxDao().attempts(item.id)

    /** Everything about the queue that a restart must not change. */
    private fun snapshot(chat: ChatStore, peer: String) = JSONArray(
        items(chat, peer).map { item ->
            JSONArray(
                listOf(
                    item.id, item.state.name, item.attemptCount, item.nextAttemptAtMs.toString(),
                    item.payload?.contentHashCode().toString(),
                ) + attempts(chat, item).map {
                    "${it.packetId}/${it.envelope.contentHashCode()}/${it.retryCount}/" +
                        "${it.retryDeadlineMs}/${it.nextRetryAtMs}"
                },
            )
        },
    )

    private fun strings(array: JSONArray) = (0 until array.length()).mapTo(HashSet()) { array.getString(it) }
}
