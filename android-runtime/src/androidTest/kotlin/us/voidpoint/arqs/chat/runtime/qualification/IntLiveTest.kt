package us.voidpoint.arqs.chat.runtime.qualification

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.PairingBytes
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingSource
import us.voidpoint.arqs.chat.contract.Route
import us.voidpoint.arqs.chat.contract.SendText
import us.voidpoint.arqs.chat.contract.Verification
import us.voidpoint.arqs.chat.core.inbound.AckReason
import us.voidpoint.arqs.chat.core.inbound.DeliveryReport
import us.voidpoint.arqs.chat.core.inbound.InboundDisposition
import us.voidpoint.arqs.chat.core.inbound.PollReport
import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.ports.Submission
import us.voidpoint.arqs.chat.core.ports.SubmissionReceipt
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import us.voidpoint.arqs.chat.runtime.acceptance.CHAT_E2EE_CONFIG
import us.voidpoint.arqs.chat.runtime.pairing.PairingResult
import us.voidpoint.arqs.chat.runtime.pairing.PairingSession
import us.voidpoint.arqs.chat.runtime.pairing.PublicationResult
import us.voidpoint.arqs.chat.runtime.platform.AndroidNotificationSink
import us.voidpoint.arqs.chat.runtime.platform.ChatRuntime
import us.voidpoint.arqs.chat.runtime.platform.ConversationNotice
import us.voidpoint.arqs.chat.runtime.platform.NotificationSink
import us.voidpoint.arqs.chat.runtime.platform.PreferenceNotificationMarks
import us.voidpoint.arqs.chat.runtime.platform.PreferenceRetryLedger
import us.voidpoint.arqs.chat.runtime.platform.RuntimeDependencies
import us.voidpoint.arqs.chat.runtime.platform.TransportFactory
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.chat.runtime.security.ChatE2eeSecurityStore
import us.voidpoint.arqs.chat.runtime.storage.Appearance
import us.voidpoint.arqs.chat.runtime.storage.ChatDatabase
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.Direction
import us.voidpoint.arqs.chat.runtime.storage.EnrollmentStatus
import us.voidpoint.arqs.chat.runtime.storage.Evidence
import us.voidpoint.arqs.chat.runtime.storage.IdentityStatus
import us.voidpoint.arqs.chat.runtime.storage.InstallationEntity
import us.voidpoint.arqs.chat.runtime.storage.MessageEntity
import us.voidpoint.arqs.chat.runtime.storage.RouteState
import us.voidpoint.arqs.chat.runtime.storage.ServerEnrollmentMode
import us.voidpoint.arqs.chat.runtime.storage.ServerEntity
import us.voidpoint.arqs.chat.runtime.storage.ServerState
import us.voidpoint.arqs.chat.runtime.storage.Trust
import us.voidpoint.arqs.chat.runtime.transport.ArqsTransport
import us.voidpoint.arqs.e2ee.android.AndroidE2eeClock
import us.voidpoint.arqs.e2ee.android.AndroidKeystoreKeyProtector

private const val LIVE_ORIGIN = "https://arqs.voidpoint.us"
private const val CREDENTIAL_REF = "int-live"
private const val CREDENTIAL_FILE = "int-live-cred.json"
private const val PAIRING_IN = "int-live-in"
private const val PAIRING_OUT = "int-live-out"
private const val STATE_FILE = "int-live-state.json"
private const val POLL_SECONDS = 10
private const val POLL_ROUNDS = 6
private const val PAST_FIRST_RETRY_MS = 60_000L
private const val PAST_LINK_CONFIRM_MS = 61_000L

/**
 * One phone's half of the two-phone live cases, driven by `scripts/int-live.py`. Each invocation
 * runs the single step named by the `intLive` argument over the composed runtime and the real
 * [ArqsTransport]; state between steps is what the runtime persisted. A plain run of the test APK
 * skips it.
 *
 * The credential and the pairing artifacts are files in this package's private no-backup storage,
 * written and read by the host through `run-as`. Nothing here may report them, and no assertion
 * message may include a [PairingSession] or a [PairingResult].
 *
 * With `intRole` both halves run on one phone: each role has its own directory, database, Keystore
 * namespace, identity, credential and preferences, and a process only ever names its own. They share
 * one application UID, so this separation is by construction and not enforced by Android.
 */
@RunWith(AndroidJUnit4::class)
class IntLiveTest {
    private val role: String? = IntFixture.argument("intRole")?.also { require(it == "a" || it == "b") }

    private val directory: File
        get() = IntFixture.context.noBackupFilesDir.let { base ->
            role?.let { File(base, "role-$it").apply { mkdirs() } } ?: base
        }

    private val databaseName get() = role?.let { "int-live-$it-${ChatDatabase.DATABASE_NAME}" }
        ?: ChatDatabase.DATABASE_NAME

    private fun protector() = role
        ?.let { AndroidKeystoreKeyProtector.create(IntFixture.context, namespace = "int-live-$it") }
        ?: IntFixture.protector()

    /** The context for the runtime's preference files, which have fixed names. */
    private fun preferenceContext(): Context {
        val role = role ?: return IntFixture.context
        return object : ContextWrapper(IntFixture.context) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                super.getSharedPreferences("int-live-$role-$name", mode)
        }
    }

    /** Notifications are one namespace per package, so one-phone mode posts none. */
    private fun notificationSink(): NotificationSink =
        if (role == null) {
            AndroidNotificationSink(IntFixture.context)
        } else {
            object : NotificationSink {
                override fun post(notice: ConversationNotice) = Unit
                override fun cancel(conversationId: String) = Unit
                override fun shown(): Set<String> = emptySet()
            }
        }

    @Test fun step() = runBlocking {
        val name = IntFixture.argument("intLive")
        assumeTrue("driven by scripts/int-live.py", name != null)
        IntFixture.reportProcess()
        val phone = Phone()
        try {
            when (name) {
                "setup" -> phone.setup()
                "offer" -> phone.offer()
                "respond" -> phone.respond()
                "complete" -> phone.complete()
                "send" -> phone.send(texts(), lostResponse = fault("lostResponse"), keep = fault("keep"))
                "receive" -> phone.receive(texts(), ackLost = fault("ackLost"))
                "hold" -> phone.hold(texts())
                "redelivered" -> phone.redelivered(texts())
                "confirm" -> phone.confirm(texts())
                "replay" -> phone.replay()
                "block" -> phone.block(texts().single())
                "refused" -> phone.refused(texts().single())
                "routeLost" -> phone.routeLost(texts().single())
                "disconnect" -> phone.disconnect(texts().single())
                else -> throw AssertionError("unknown step $name")
            }
        } finally {
            phone.runtime.shutdown()
        }
    }

    private fun texts(): List<String> = requireNotNull(IntFixture.argument("intText")).split(",")

    private fun fault(name: String) = IntFixture.argument("intFault") == name

    /** The real transport, reporting server-side IDs and able to lose a response or an ACK. */
    private class Observed(private val inner: ArqsTransport) : TransportPort by inner, java.io.Closeable {
        var loseResponse = false
        var loseAck = false
        var holdAck = false
        val submissions = mutableListOf<Pair<CarrierPacket, TransportResult<SubmissionReceipt>>>()
        /** Packet ID by delivery ID, of everything polled. */
        val delivered = HashMap<UUID, UUID>()

        override suspend fun submit(packet: CarrierPacket): TransportResult<SubmissionReceipt> {
            IntFixture.report("packet", packet.id)
            val result = inner.submit(packet)
            submissions += packet to result
            IntFixture.report(
                "submit",
                when (result) {
                    is TransportResult.Ok -> result.value.result.name
                    is TransportResult.Failed -> "Failed:${result.kind.name}"
                },
            )
            return if (loseResponse) TransportResult.Failed(TransportFailure.Uncertain) else result
        }

        override suspend fun poll(waitSeconds: Int, limit: Int): TransportResult<List<Delivery>> =
            inner.poll(waitSeconds, limit).also { result ->
                if (result is TransportResult.Ok) {
                    result.value.forEach {
                        delivered[it.id] = it.packet.id
                        IntFixture.report("delivery", it.id)
                    }
                }
            }

        override suspend fun ackReceived(deliveryId: UUID): TransportResult<Unit> {
            if (holdAck) {
                IntFixture.report("ready", android.os.Process.myPid())
                Thread.sleep(120_000) // the host stops the process here, after the commit and before the ACK
                throw AssertionError("the process was not stopped")
            }
            if (loseAck) return TransportResult.Failed(TransportFailure.Temporary)
            return inner.ackReceived(deliveryId)
        }

        override fun close() = inner.close()
    }

    private inner class Phone {
        val chat: ChatStore = IntFixture.open(databaseName)
        private val protector = protector()
        private val e2ee = ChatE2ee(
            ChatE2eeSecurityStore(chat), protector, config = CHAT_E2EE_CONFIG,
            clock = AndroidE2eeClock.create(IntFixture.context),
        )
        private var offset = 0L
        private var observed: Observed? = null

        private fun now() = System.currentTimeMillis() + offset

        private fun credential() = JSONObject(File(directory, CREDENTIAL_FILE).readText())

        /** As [us.voidpoint.arqs.chat.runtime.platform.AndroidChatRuntime], but without background jobs. */
        val runtime = ChatRuntime(
            RuntimeDependencies(
                chat = chat,
                e2ee = e2ee,
                keyProtector = protector,
                sessionKeyProtector = protector,
                credentials = { ref -> if (ref == CREDENTIAL_REF) credential().getString("apiKey") else null },
                notifications = notificationSink(),
                notificationMarks = PreferenceNotificationMarks(preferenceContext()),
                retries = PreferenceRetryLedger(preferenceContext()),
                scheduler = NoScheduler(),
                picturesDirectory = File(directory, "pictures"),
                transports = TransportFactory { config ->
                    Observed(ArqsTransport.fromConfig(config)).also { observed = it }
                },
                clock = ::now,
            ),
        )

        /** Builds the client of the current enrollment if the runtime has not yet. */
        private fun transport(): Observed {
            runtime.pairing()
            return requireNotNull(observed) { "no usable enrollment" }
        }

        private suspend fun activeLinks(): Int {
            val listed = transport().listLinks()
            assertTrue("listing failed: ${(listed as? TransportResult.Failed)?.kind}", listed is TransportResult.Ok)
            return (listed as TransportResult.Ok).value.size
        }

        suspend fun setup() {
            assertTrue("state left by another run", chat.installation() == null)
            val endpoint = credential().getString("endpoint")
            e2ee.initializeIdentity()
            chat.inTransaction {
                chat.installationDao().insertInstallation(
                    InstallationEntity(
                        1, IdentityStatus.Available, EnrollmentStatus.Active, null, null, 1, Appearance.System, null,
                        true, true, 1, 1,
                    ),
                )
                chat.transportDao().insertServer(
                    ServerEntity(
                        1, LIVE_ORIGIN, ServerEnrollmentMode.Public, ServerState.Active, CREDENTIAL_REF,
                        endpoint, endpoint, "active", 1, 1, null,
                    ),
                )
            }
            assertEquals("a new identity has no links", 0, activeLinks())
        }

        // Pairing

        suspend fun offer() {
            val started = ok(runtime.pairing().startPairing(PairingMode.Combined, null))
            val offered = ok(runtime.pairing().prepareRouteOffer(started.id))
            write(offered)
        }

        suspend fun respond() {
            val imported = import()
            val approved = approve(imported)
            write(approved)
            publishAndRoute(approved)
        }

        suspend fun complete() = publishAndRoute(approve(import()))

        private fun import(): PairingSession = ok(
            runtime.pairing().importPairing(PairingBytes(File(directory, PAIRING_IN).readBytes()), PairingSource.Paste),
        )

        private fun approve(session: PairingSession): PairingSession = ok(
            runtime.pairing().approvePairing(session.id, session.review!!, Verification.TrustedChannel, null, null),
        )

        private fun write(session: PairingSession) {
            val exported = runtime.pairing().exportPairing(session.id)
            assertTrue("export: ${(exported as? Admission.Rejected)?.error?.code}", exported is Admission.Accepted)
            File(directory, PAIRING_OUT).writeBytes((exported as Admission.Accepted).value.copyBytes())
        }

        private suspend fun publishAndRoute(session: PairingSession) {
            val publication = runtime.pairing().publishContact(session.id)
            assertTrue(
                "publish: ${(publication as? PublicationResult.Rejected)?.error?.code}",
                publication is PublicationResult.Published,
            )
            val routed = ok(runtime.pairing().retryPairingRoute(session.id))
            assertEquals(Route.Active, routed.route)
            runtime.onPublished()
            assertEquals(RouteState.Active, chat.transportDao().activeRoute(contact().id)?.status)
            assertEquals(1, activeLinks())
            state { it.put("contact", contact().id).put("conversation", contact().conversationId) }
        }

        private fun ok(result: PairingResult): PairingSession {
            assertTrue("pairing: ${(result as? PairingResult.Rejected)?.error?.code}", result is PairingResult.Ok)
            return (result as PairingResult.Ok).session
        }

        // Messages

        private fun contact(): ContactEntity = chat.installationDao().activeContacts().single()

        private fun conversation() = loadState().getString("conversation")

        private fun rows(text: String, direction: Direction): List<MessageEntity> =
            chat.messageDao().history(conversation()).filter { it.content == text && it.direction == direction }

        private fun incoming(text: String) = rows(text, Direction.Incoming).size

        private fun outgoing(text: String) = rows(text, Direction.Outgoing).single()

        private fun admit(text: String) = runtime.outbound.send(
            SendText(UUID.randomUUID(), ConversationId(UUID.fromString(conversation())), text, null),
        )

        /** The latest packet of the outgoing message [text]. */
        private fun packetOf(text: String): UUID {
            val row = outgoing(text)
            val item = chat.outboxDao().outboxFor(row.recipientIdentityId, "Message")
                .single { it.dedupeKey == row.messageId }
            return UUID.fromString(chat.outboxDao().attempts(item.id).last().packetId)
        }

        /** The packet the host says this step is about, sent by the other phone. */
        private fun expectedPacket() = UUID.fromString(requireNotNull(IntFixture.argument("intPacket")))

        /** Polls until the expected packet itself was released as [reason] and acknowledged. */
        private suspend fun awaitRelease(reason: AckReason) {
            val transport = transport()
            val packet = expectedPacket()
            val disposition = InboundDisposition.Release(reason)
            poll { seen ->
                seen.any {
                    transport.delivered[it.deliveryId] == packet && it.disposition == disposition && it.acknowledged
                }
            }
        }

        private fun queue(text: String) {
            val admitted = admit(text)
            assertTrue("send: ${(admitted as? Admission.Rejected)?.error?.code}", admitted is Admission.Accepted)
        }

        suspend fun send(texts: List<String>, lostResponse: Boolean, keep: Boolean) {
            val transport = transport()
            transport.loseResponse = lostResponse
            texts.forEach(::queue)
            runtime.drain()
            if (lostResponse) {
                texts.forEach { assertEquals(Evidence.Queued, outgoing(it).evidence) }
                transport.loseResponse = false
                offset += PAST_FIRST_RETRY_MS
                runtime.drain()
                val results = transport.submissions
                assertEquals("one retry of one packet", 2, results.size)
                assertEquals(results[0].first.id, results[1].first.id)
                val retried = results[1].second
                assertEquals(
                    Submission.Duplicate,
                    (retried as? TransportResult.Ok)?.value?.result,
                )
            }
            texts.forEach { assertEquals(Evidence.ServerAccepted, outgoing(it).evidence) }
            texts.forEach { IntFixture.report("message_packet", packetOf(it)) }
            if (keep) save(transport.submissions.first().first)
        }

        private suspend fun poll(done: (List<DeliveryReport>) -> Boolean): List<DeliveryReport> {
            val seen = mutableListOf<DeliveryReport>()
            repeat(POLL_ROUNDS) {
                if (done(seen)) return seen
                val report = runtime.receive(POLL_SECONDS)
                assertTrue("poll: $report", report is PollReport.Processed)
                (report as PollReport.Processed).deliveries.forEach {
                    IntFixture.report("disposition", "${it.disposition} acked=${it.acknowledged}")
                    seen += it
                }
            }
            assertTrue("expected deliveries did not arrive", done(seen))
            return seen
        }

        suspend fun receive(texts: List<String>, ackLost: Boolean) {
            transport().loseAck = ackLost
            val seen = poll { _ -> texts.all { incoming(it) > 0 } }
            texts.forEach { assertEquals(1, incoming(it)) }
            IntFixture.report("order", rowsInOrder(texts))
            if (ackLost) {
                assertTrue("an ACK got through", seen.none { it.acknowledged })
            } else {
                assertTrue("a delivery stayed unacknowledged", seen.all { it.acknowledged })
                runtime.drain()
                assertEquals(0, chat.outboxDao().pendingReceipts(Long.MAX_VALUE, 100).size)
            }
        }

        private fun rowsInOrder(texts: List<String>) = chat.messageDao().history(conversation())
            .filter { it.direction == Direction.Incoming && it.content in texts }
            .sortedBy { it.localOrder }
            .joinToString(",") { it.content }

        /** Accepts and commits, then waits before the ACK to be stopped by the host. */
        suspend fun hold(texts: List<String>) {
            transport().holdAck = true
            poll { _ -> texts.all { incoming(it) > 0 } }
            throw AssertionError("no ACK was attempted")
        }

        /** A packet for an already stored message arrives: released as duplicate, no second row. */
        suspend fun redelivered(texts: List<String>) {
            texts.forEach { assertEquals("stored before the redelivery", 1, incoming(it)) }
            awaitRelease(AckReason.Duplicate)
            texts.forEach { assertEquals(1, incoming(it)) }
            runtime.drain()
        }

        suspend fun confirm(texts: List<String>) {
            fun delivered() = texts.all { outgoing(it).evidence.let { e -> e == Evidence.PeerAccepted || e == Evidence.Read } }
            poll { _ -> delivered() }
        }

        private fun save(packet: CarrierPacket) = state {
            it.put(
                "packet",
                JSONObject()
                    .put("from", packet.from.toString())
                    .put("to", packet.to.toString())
                    .put("version", packet.version)
                    .put("body", packet.base64Body)
                    .put("headers", JSONObject(packet.headers))
                    .put("ttl", packet.ttlSeconds),
            )
        }

        /** The kept envelope again under a new packet ID, which the server cannot deduplicate. */
        suspend fun replay() {
            val packet = loadState().getJSONObject("packet")
            val headers = packet.getJSONObject("headers")
            val id = UUID.randomUUID()
            IntFixture.report("message_packet", id)
            val result = transport().submit(
                CarrierPacket(
                    id, UUID.fromString(packet.getString("from")),
                    UUID.fromString(packet.getString("to")), packet.getInt("version"), packet.getString("body"),
                    headers.keys().asSequence().associateWith(headers::getString), packet.getInt("ttl"),
                ),
            )
            assertEquals(Submission.Accepted, (result as? TransportResult.Ok)?.value?.result)
        }

        // Ending a route

        /** Blocks while [text] waits on the server: rejected locally, no row, then the link is revoked. */
        suspend fun block(text: String) {
            val contact = contact()
            val blocked = runtime.lifecycle.setBlocked(contact.id, true)
            assertTrue("$blocked", blocked is Admission.Accepted)
            awaitRelease(AckReason.Rejected)
            assertEquals(0, incoming(text))
            IntFixture.report("cleanup_outstanding", runtime.lifecycle.runCleanup())
            assertEquals("the link is still listed", 0, activeLinks())
            val admitted = admit("$text-after")
            assertEquals(ErrorCode.Blocked, (admitted as? Admission.Rejected)?.error?.code)
        }

        /** The peer ended the route and this phone has not noticed: the server must refuse. */
        suspend fun refused(text: String) {
            val transport = transport()
            queue(text)
            runtime.drain()
            val row = outgoing(text)
            IntFixture.report("send_status", "${row.sendStatus}/${row.failureReason}")
            val packet = packetOf(text)
            val result = transport.submissions.single { it.first.id == packet }.second
            // The server answers 403 without a route. A network failure would prove nothing.
            assertEquals(TransportFailure.Unauthorized, (result as? TransportResult.Failed)?.kind)
            assertEquals(Evidence.Queued, row.evidence)
        }

        /** Two listings a minute apart notice the missing link. Trust stays; new sends are refused. */
        suspend fun routeLost(text: String) {
            val contactId = loadState().getString("contact")
            runtime.maintain()
            offset += PAST_LINK_CONFIRM_MS
            val report = runtime.maintain()
            assertEquals(0, report?.failedSteps)
            assertTrue(chat.transportDao().activeRoute(contactId)?.status != RouteState.Active)
            assertEquals(Trust.Verified, chat.installationDao().contact(contactId)?.trust)
            val admitted = admit(text)
            assertEquals(ErrorCode.RouteUnavailable, (admitted as? Admission.Rejected)?.error?.code)
        }

        suspend fun disconnect(text: String) {
            val contact = contact()
            val disconnected = runtime.lifecycle.disconnect(contact.id)
            assertTrue("$disconnected", disconnected is Admission.Accepted)
            IntFixture.report("cleanup_outstanding", runtime.lifecycle.runCleanup())
            assertEquals("the link is still listed", 0, activeLinks())
            assertEquals(Trust.Verified, chat.installationDao().contact(contact.id)?.trust)
            val admitted = admit(text)
            assertEquals(ErrorCode.RouteUnavailable, (admitted as? Admission.Rejected)?.error?.code)
        }

        private fun loadState(): JSONObject = File(directory, STATE_FILE).let {
            if (it.exists()) JSONObject(it.readText()) else JSONObject()
        }

        private fun state(change: (JSONObject) -> Unit) {
            File(directory, STATE_FILE).writeText(loadState().also(change).toString())
        }
    }
}
