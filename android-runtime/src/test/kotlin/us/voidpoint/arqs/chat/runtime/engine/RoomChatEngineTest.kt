package us.voidpoint.arqs.chat.runtime.engine

import us.voidpoint.arqs.chat.core.lifecycle.CleanupKind
import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import us.voidpoint.arqs.NodeIdentity
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.ports.Submission
import us.voidpoint.arqs.chat.core.ports.SubmissionReceipt
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import us.voidpoint.arqs.chat.runtime.acceptance.CHAT_E2EE_CONFIG
import us.voidpoint.arqs.chat.runtime.acceptance.DeferredLedger
import us.voidpoint.arqs.chat.runtime.pairing.FakePairingClock
import us.voidpoint.arqs.chat.runtime.pairing.GcmTestProtector
import us.voidpoint.arqs.chat.runtime.platform.ChatRuntime
import us.voidpoint.arqs.chat.runtime.platform.Deferral
import us.voidpoint.arqs.chat.runtime.platform.NotificationMarks
import us.voidpoint.arqs.chat.runtime.platform.RetryLedger
import us.voidpoint.arqs.chat.runtime.platform.RuntimeDependencies
import us.voidpoint.arqs.chat.runtime.platform.RuntimeTiming
import us.voidpoint.arqs.chat.runtime.platform.harness.FakeScheduler
import us.voidpoint.arqs.chat.runtime.platform.harness.FakeSink
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.pairing.FakeRelay
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.chat.runtime.security.ChatE2eeSecurityStore
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.IdentityStatus as StoredIdentity
import us.voidpoint.arqs.chat.runtime.storage.ServerState
import us.voidpoint.arqs.chat.contract.GroupSupport
import us.voidpoint.arqs.chat.contract.GroupState
import us.voidpoint.arqs.chat.runtime.storage.StorageTestFixture
import us.voidpoint.arqs.chat.runtime.transport.ConnectionFault
import us.voidpoint.arqs.chat.runtime.transport.EnrollmentOutcome
import us.voidpoint.arqs.chat.runtime.transport.EnrollmentResult
import us.voidpoint.arqs.chat.runtime.transport.TransportConfig
import us.voidpoint.arqs.e2ee.ApplicationContext
import us.voidpoint.arqs.e2ee.E2eeClock

private const val API_KEY = "secret-api-key"

/** One installation running the production engine over a real database and E2EE engine. */
private class Device(private val network: Network, private val groups: Boolean = false) : AutoCloseable {
    private val clients = HashMap<UUID, FakeRelay.Client>()
    private var client = newClient()
    private val endpoint get() = client.endpoint
    private fun newClient() = network.links.Client().also { clients[it.endpoint] = it }

    /** Runs once, while a new server credential is being stored. */
    var onStore: (() -> Unit)? = null

    /** Runs once, after the next list of links has been read. */
    var onListLinks: (() -> Unit)? = null

    /** A saved pairing that can no longer be read. */
    fun damagePairings() = chatStore.supportDatabase().execSQL("UPDATE pairing_session SET protectedPayload = zeroblob(64)")

    /** A new enrollment gets a new endpoint from the server. */
    fun newServerAccount() { client = newClient() }
    private val fixture = StorageTestFixture()
    private val protector = GcmTestProtector()
    private val pairingClock = FakePairingClock(System.currentTimeMillis())
    private val pictures = Files.createTempDirectory("engine-pictures").toFile()
    private val preferences = RuntimeEnvironment.getApplication()
        .getSharedPreferences("credentials-${UUID.randomUUID()}", Context.MODE_PRIVATE)
    /** The key that protects the server credential; null once the phone has lost it. */
    var vaultKey: SecretKeySpec? = SecretKeySpec(ByteArray(32) { 7 }, "AES")
    private val marks = object : NotificationMarks { override var lastOrder = 0L }
    private val retries = object : RetryLedger {
        val entries = HashMap<String, Deferral>()
        override fun get(key: String) = entries[key]
        override fun put(key: String, value: Deferral) { entries[key] = value }
        override fun remove(key: String) { entries -= key }
        override fun keys() = entries.keys.toSet()
    }
    val sink = FakeSink()
    private val scheduler = FakeScheduler()
    var enrollFailure: TransportFailure? = null
    /** The server keeps a packet this long instead of what was asked. */
    var keptFor: Long? = null
    var offline = false
    /** How far the phone's clock is set ahead, as the E2EE library sees it. */
    var clockAhead = 0L
    private val wallClock = object : E2eeClock {
        private val system = E2eeClock.system()
        override fun wallMillis() = system.wallMillis() + clockAhead
        override fun monotonic() = system.monotonic()
        override fun isWallClockReliable() = true
    }
    var enrollments = 0
    var polls = 0
    @Volatile var packetsSent = 0
    /** Makes enrollment hang until completed. */
    var enrollGate: CompletableDeferred<Unit>? = null
    var enrollDetail: String? = null
    val connection = MutableStateFlow<ConnectionFault?>(null)

    private fun transport(client: FakeRelay.Client): TransportPort = object : TransportPort {
        private val endpoint = client.endpoint
        override suspend fun requestLink(endpoint: UUID) = client.requestLink(endpoint)
        override suspend fun redeemLink(code: String, endpoint: UUID) = client.redeemLink(code, endpoint)
        override suspend fun listLinks() =
            client.listLinks().also { onListLinks?.also { onListLinks = null }?.invoke() }
        override suspend fun revokeLink(id: UUID) = client.revokeLink(id)

        override suspend fun submit(packet: CarrierPacket): TransportResult<SubmissionReceipt> {
            if (offline) return TransportResult.Failed(TransportFailure.Temporary)
            packetsSent++
            synchronized(network) {
                network.inboxes.getOrPut(packet.to) { mutableListOf() } += Delivery(UUID.randomUUID(), packet)
            }
            return TransportResult.Ok(
                SubmissionReceipt(
                    Submission.Accepted,
                    Instant.now().plusMillis(keptFor ?: (packet.ttlSeconds!!.toLong() * 1_000)),
                ),
            )
        }

        override suspend fun poll(waitSeconds: Int, limit: Int): TransportResult<List<Delivery>> =
            TransportResult.Ok(
                synchronized(network) {
                    polls++
                    network.inboxes[endpoint]?.take(limit).orEmpty()
                },
            )

        override suspend fun ackReceived(deliveryId: UUID): TransportResult<Unit> {
            synchronized(network) { network.inboxes[endpoint]?.removeAll { it.id == deliveryId } }
            return TransportResult.Ok(Unit)
        }
    }

    lateinit var engine: RoomChatEngine

    init {
        boot(fixture.open())
    }

    private lateinit var chatStore: ChatStore

    private fun boot(chat: ChatStore) {
        chatStore = chat
        val vault = CredentialVault(preferences, existing = { vaultKey }) {
            onStore?.also { onStore = null }?.invoke()
            vaultKey ?: SecretKeySpec(ByteArray(32) { 9 }, "AES").also { vaultKey = it }
        }
        val e2ee = ChatE2ee(
            ChatE2eeSecurityStore(chat), protector,
            ApplicationContext.of("us.voidpoint.arqs.chat.test"), CHAT_E2EE_CONFIG, wallClock,
        )
        val dependencies = RuntimeDependencies(
            chat = chat, e2ee = e2ee, keyProtector = protector, sessionKeyProtector = protector, credentials = vault, notifications = sink,
            notificationMarks = marks, retries = retries, scheduler = scheduler,
            picturesDirectory = pictures, transports = { transport(clients.getValue(it.defaultEndpointId)) }, pairingClock = pairingClock,
            io = Dispatchers.Default, groups = groups,
            timing = RuntimeTiming(pollFloorMs = 20, pollBackoffMaxMs = 100, drainFloorMs = 20, linkConfirmMs = 50),
        )
        engine = RoomChatEngine(
            dependencies, ChatRuntime(dependencies), vault,
            { origin ->
                enrollments++
                enrollGate?.await()
                enrollFailure?.let { EnrollmentResult.Failed(it, enrollDetail) } ?: EnrollmentResult.Success(
                    EnrollmentOutcome(
                        NodeIdentity(UUID.randomUUID(), API_KEY, endpoint),
                        TransportConfig(origin, API_KEY, endpoint),
                    ),
                )
            },
            CoroutineScope(SupervisorJob() + Dispatchers.Default),
            connection,
        ).also { it.start() }
    }

    /** Process death: the database is reopened under a new engine. */
    suspend fun restart() {
        engine.close()
        boot(fixture.reopen())
        ready()
    }

    suspend fun ready() = await { engine.loaded.value }

    /** What the runtime's deferred ledger records when received data is dropped. */
    fun pendingLinkCleanups() = chatStore.transportDao().dueCleanup(Long.MAX_VALUE, Int.MAX_VALUE)
        .count { it.targetKind.endsWith(CleanupKind.Link.name) }
    fun dropReceivedData() = DeferredLedger(chatStore, System::currentTimeMillis).refused("0".repeat(64))

    /** Read receipts that could still be sent. */
    fun unsentReadReceipts(): Int = chatStore.supportDatabase().query(
        "SELECT (SELECT COUNT(*) FROM receipt_intent WHERE kind = 'Read' AND state IN ('Pending', 'Sending')) + " +
            "(SELECT COUNT(*) FROM outbox WHERE kind = 'Receipt' AND dedupeKey LIKE 'Read:%' " +
            "AND state NOT IN ('Sent', 'Terminal'))",
        emptyArray<Any>(),
    ).use { it.moveToFirst(); it.getInt(0) }

    /** Links the server holds that were made by or to any account this device has had. */
    fun serverLinks() = network.links.links.filter { it.from in clients || it.to in clients }

    fun routeRows(linkId: UUID): Int = chatStore.supportDatabase()
        .query("SELECT COUNT(*) FROM route WHERE linkId = ?", arrayOf<Any>(linkId.toString()))
        .use { it.moveToFirst(); it.getInt(0) }

    fun linksLeftBehind() = engine.diagnostics.value.linksLeftBehind

    fun movePairingClock(millis: Long) { pairingClock.nowMillis += millis }

    /** The pairing clock stands still; real time passes between a disable and a new pairing. */
    fun catchUp() { pairingClock.nowMillis = System.currentTimeMillis() }

    /** What a process that died during enrollment leaves behind. */
    fun recordPendingEnrollment() {
        val transport = chatStore.transportDao()
        transport.updateServer(transport.activeServer()!!.copy(enrollmentState = ServerState.Pending))
    }

    fun recordIdentityLost() {
        val dao = chatStore.installationDao()
        dao.updateInstallation(chatStore.installation()!!.copy(identityStatus = StoredIdentity.Lost))
    }

    fun scheduled() = scheduler.periodic

    /** Trust left with nothing that shows it: neither a contact nor the record of its approval. */
    fun loseContactAndSessions() {
        val database = chatStore.supportDatabase()
        // At once, as the running app would make the contact anew from a session that is still there.
        database.beginTransaction()
        try {
            for (table in listOf("conversation", "contact", "pairing_session")) database.execSQL("DELETE FROM $table")
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    /** Two listings far enough apart to confirm that a link is missing. */
    suspend fun checkLinks() {
        engine.runtime.maintain()
        delay(100)
        engine.runtime.maintain()
    }

    fun visibleConversation() = engine.runtime.notifications.visibleConversationId

    fun storedCredentials(): String = preferences.all.values.joinToString()

    override fun close() {
        runBlocking { engine.close() }
        fixture.close()
        pictures.deleteRecursively()
    }
}

private suspend fun await(condition: suspend () -> Boolean) = withTimeout(20_000) {
    while (!condition()) delay(10)
}

private fun <T> Admission<T>.ok(): T = when (this) {
    is Admission.Accepted -> value
    is Admission.Rejected -> throw AssertionError("rejected: $error")
}

private fun Admission<*>.code(): ErrorCode = (this as Admission.Rejected).error.code

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], application = Application::class)
class RoomChatEngineTest {
    private val network = Network()
    private val devices = mutableListOf<Device>()

    private fun device() = Device(network).also { devices += it }

    @After fun tearDown() = devices.forEach { it.close() }

    private suspend fun Device.setUp(name: String) {
        ready()
        engine.submit(Command.Initialize(name)).ok()
        await { engine.installation.value.enrollment == EnrollmentStatus.Active }
    }

    private suspend fun Device.pairing(id: SessionId): PairingView =
        (engine.pairing(id).first { it !is Load.Loading } as Load.Data).value

    private suspend fun Device.approve(id: SessionId, replace: Boolean = false) {
        val view = pairing(id)
        val earlier = engine.conversations.value.singleOrNull()?.contact.takeIf { replace }
        engine.submit(
            Command.ApprovePairing(id, view.review!!, earlier),
        ).ok()
    }

    private suspend fun Device.contact(): ContactView =
        (engine.contact(engine.conversations.value.single().contact).first { it !is Load.Loading } as Load.Data).value

    private suspend fun Device.messages(): List<Message> = (
        engine.history(engine.conversations.value.single().id, HistoryWindow(null, 50))
            .first { it !is Load.Loading } as Load.Data
        ).value.messages

    private suspend fun Device.send(text: String, replyTo: MessageId? = null): MessageId =
        engine.send(SendText(UUID.randomUUID(), engine.conversations.value.single().id, text, replyTo)).ok()

    private suspend fun Device.received(text: String) =
        await { engine.conversations.value.singleOrNull()?.preview == text }

    /** The screens' sequence for a combined pairing. */
    private suspend fun pair(inviter: Device, responder: Device, again: Boolean = false) {
        val invitation = inviter.engine.submit(Command.StartPairing(PairingMode.Combined)).ok()
        val offered = inviter.engine.exportPairing(invitation).ok()
        val before = responder.engine.conversations.value.size
        val scanned = responder.engine.importPairing(offered, PairingSource.Camera).ok()
        assertEquals("import establishes nothing", before, responder.engine.conversations.value.size)
        responder.approve(scanned, again)
        val response = responder.engine.exportPairing(scanned).ok()
        responder.engine.submit(Command.RetryPairingRoute(scanned)).ok()
        assertEquals(invitation, inviter.engine.importPairing(response, PairingSource.Camera).ok())
        inviter.approve(invitation, again)
        inviter.engine.submit(Command.RetryPairingRoute(invitation)).ok()
        await { inviter.engine.conversations.value.singleOrNull()?.route == Route.Active }
        await { responder.engine.conversations.value.singleOrNull()?.route == Route.Active }
    }

    private suspend fun connected(): Pair<Device, Device> {
        val alice = device()
        val bob = device()
        alice.setUp("Alice")
        bob.setUp("Bob")
        pair(alice, bob)
        alice.engine.setForeground(true)
        bob.engine.setForeground(true)
        return alice to bob
    }

    /** A further pairing of devices that may already have contacts. */
    private suspend fun pairAlso(inviter: Device, responder: Device) {
        val inviterContacts = inviter.engine.conversations.value.size
        val responderContacts = responder.engine.conversations.value.size
        val invitation = inviter.engine.submit(Command.StartPairing(PairingMode.Combined)).ok()
        val scanned = responder.engine
            .importPairing(inviter.engine.exportPairing(invitation).ok(), PairingSource.Camera).ok()
        responder.engine.submit(Command.ApprovePairing(scanned, responder.pairing(scanned).review!!, null)).ok()
        val response = responder.engine.exportPairing(scanned).ok()
        responder.engine.submit(Command.RetryPairingRoute(scanned)).ok()
        inviter.engine.importPairing(response, PairingSource.Camera).ok()
        inviter.engine.submit(Command.ApprovePairing(invitation, inviter.pairing(invitation).review!!, null)).ok()
        inviter.engine.submit(Command.RetryPairingRoute(invitation)).ok()
        for ((device, before) in listOf(inviter to inviterContacts, responder to responderContacts)) {
            await {
                device.engine.conversations.value.let { list ->
                    list.size == before + 1 && list.all { it.route == Route.Active }
                }
            }
        }
    }

    @Test fun aGroupIsCreatedAndJoinedThroughTheEngine() = runBlocking<Unit> {
        val three = listOf("Alice", "Bob", "Carol").map { name ->
            Device(network, groups = true).also { devices += it; it.setUp(name) }
        }
        val (alice, bob, carol) = three
        pairAlso(alice, bob)
        pairAlso(alice, carol)
        pairAlso(bob, carol)
        three.forEach { it.engine.setForeground(true) }
        assertTrue(alice.engine.groupsAvailable)
        await { alice.engine.conversations.value.all { it.groupSupport == GroupSupport.Yes } }

        val members = alice.engine.conversations.value.map { it.contact }
        val conversation = alice.engine.submit(Command.CreateGroup(UUID.randomUUID(), members, "Trip")).ok()
        await { alice.engine.groups.value.singleOrNull()?.conversation == conversation }
        for (invitee in listOf(bob, carol)) {
            await { invitee.engine.groups.value.singleOrNull()?.canAccept == true }
            assertEquals("Trip", invitee.engine.groups.value.single().title)
            invitee.engine.submit(Command.AcceptGroup(invitee.engine.groups.value.single().conversation)).ok()
        }
        for (device in three) await { device.engine.groups.value.single().state == GroupState.Active }
        assertEquals("no direct message came of it", listOf(null, null), alice.engine.conversations.value.map { it.preview })

        suspend fun Device.page(id: ConversationId) =
            (engine.history(id, HistoryWindow(null, 50)).first { it !is Load.Loading } as Load.Data).value.messages
        val first = alice.engine.send(SendText(UUID.randomUUID(), conversation, "hello both", null)).ok()
        for (device in listOf(bob, carol)) await { device.engine.groups.value.single().unread == 1 }
        await { alice.page(conversation).single().evidence == Evidence.PeerAccepted }
        assertEquals("hello both", alice.engine.groups.value.single().preview)
        assertEquals(2, alice.page(conversation).single().deliveries.size)

        val bobs = bob.engine.groups.value.single().conversation
        val incoming = bob.page(bobs).single()
        assertEquals(alice.engine.groups.value.single().members.single { it.isSelf }.fingerprint, incoming.sender)
        bob.engine.submit(Command.SaveDraft(bobs, Draft("part of an answer", first, incoming.sender))).ok()
        await { bob.engine.groups.value.single().draft?.replySender == incoming.sender }
        bob.engine.submit(Command.MarkShown(bobs, setOf(incoming.id), ForegroundToken(UUID.randomUUID()))).ok()
        await { bob.engine.groups.value.single().unread == 0 }
        await { alice.page(conversation).single().deliveries.count { it.evidence == Evidence.Read } == 1 }
        assertEquals("read by all only", Evidence.PeerAccepted, alice.page(conversation).single().evidence)

        bob.engine.send(SendText(UUID.randomUUID(), bobs, "hello back", first, incoming.sender)).ok()
        await { alice.page(conversation).size == 2 }
        val reply = alice.page(conversation).single { it.text == "hello back" }.reply!!
        assertEquals("hello both", reply.preview)
        assertEquals(incoming.sender, reply.sender)
        assertEquals(
            1, (alice.engine.search(SearchQuery("back", null, 10)).first { it !is Load.Loading } as Load.Data).value.hits.size,
        )

        bob.engine.submit(Command.SetGroupMute(bobs, true)).ok()
        await { bob.engine.groups.value.single().muted }
        carol.engine.submit(Command.LeaveGroup(carol.engine.groups.value.single().conversation)).ok()
        await { carol.engine.groups.value.single().state == GroupState.Left }
        await { alice.page(conversation).any { it.notice == MessageNotice.MemberLeft } }

        // Blocking the last other member leaves the group.
        await { alice.engine.groups.value.single().members.any { it.answer == GroupAnswer.Left } }
        val bobAtAlice = alice.engine.groups.value.single().members.single { it.label != "Alice" && it.answer != GroupAnswer.Left }
        alice.engine.submit(Command.SetBlocked(bobAtAlice.contact!!, true)).ok()
        await { alice.engine.groups.value.single().state == GroupState.Left }
        assertEquals("the blocked person is not told", GroupState.Active, bob.engine.groups.value.single().state)
        assertTrue(bob.engine.groups.value.single().members.single { it.label == "Alice" }.answer == GroupAnswer.Accepted)

        val row = alice.page(conversation).first { it.text == "hello both" }
        alice.engine.submit(Command.ConfirmDelete(conversation, row.id, row.order)).ok()
        await { alice.page(conversation).none { it.text == "hello both" } }
    }

    @Test fun aBuildWithoutGroupsRefusesThem() = runBlocking<Unit> {
        val alice = device()
        alice.setUp("Alice")
        assertFalse(alice.engine.groupsAvailable)
        assertEquals(
            ErrorCode.Unsupported,
            alice.engine.submit(Command.CreateGroup(UUID.randomUUID(), emptyList(), null)).code(),
        )
    }

    @Test fun aFileIsNotReadBeforeItHasArrived() = runBlocking<Unit> {
        val (alice, bob) = connected()
        alice.send("hello")
        bob.received("hello")
        val conversation = alice.conversationId()
        // Until Bob has said what his app takes.
        await { alice.engine.fileAllowance(conversation, "big.bin", "application/octet-stream") is Admission.Accepted }
        val source = java.io.File.createTempFile("big", ".bin")
            .apply { writeBytes(ByteArray(1_000_000) { it.toByte() }); deleteOnExit() }
        val id = alice.engine.sendFile(
            SendFile(UUID.randomUUID(), conversation, "big.bin", "application/octet-stream", ByteArray(0), source = source),
        ).ok()
        suspend fun Device.file() = messages().single { it.id == id }
        await { bob.messages().any { it.id == id } }
        suspend fun see() = bob.engine.submit(
            Command.MarkShown(bob.conversationId(), setOf(id), ForegroundToken(UUID.randomUUID())),
        ).ok()
        see()
        assertEquals("only the text stays unread", 1, bob.engine.conversations.value.single().unread)
        delay(3_000)
        assertFalse(alice.file().evidence.let { it == Evidence.Read || it == Evidence.PeerAccepted })
        bob.engine.submit(Command.DownloadFile(bob.conversationId(), id)).ok()
        await { alice.file().evidence == Evidence.PeerAccepted }
        await { bob.file().attachment!!.available }
        see()
        await { alice.file().evidence == Evidence.Read }
    }

    @Test fun turningPrivacySwitchesOffAlsoCoversWhatIsAlreadyWaiting() = runBlocking<Unit> {
        val (alice, bob) = connected()
        alice.send("private words")
        bob.received("private words")
        await { bob.sink.posted.any { it.text == "private words" } }
        val conversation = bob.engine.conversations.value.single().id
        val preferences = bob.engine.preferences.value
        bob.engine.submit(Command.UpdatePreferences(preferences.copy(notificationPreviews = false))).ok()
        assertEquals(null, bob.sink.posted.last().text)
        assertEquals(null, bob.sink.posted.last().title)

        await { alice.messages().first().evidence == Evidence.PeerAccepted }
        bob.offline = true
        val incoming = bob.messages().first()
        bob.engine.submit(Command.MarkShown(conversation, setOf(incoming.id), ForegroundToken(UUID.randomUUID()))).ok()
        await { bob.unsentReadReceipts() > 0 }
        bob.engine.submit(
            Command.UpdatePreferences(preferences.copy(notificationPreviews = false, sendReadReceipts = false)),
        ).ok()
        assertEquals(0, bob.unsentReadReceipts())
    }

    @Test fun aLostServerKeyCanBeReplacedKeepingIdentityAndHistory() = runBlocking<Unit> {
        val (alice, bob) = connected()
        alice.send("before the loss")
        bob.received("before the loss")
        val identity = alice.engine.installation.value.fingerprint
        val enrollments = alice.enrollments

        alice.vaultKey = null
        alice.restart()
        await { alice.engine.installation.value.serverKeyLost }
        assertEquals("reading must not create a key", null, alice.vaultKey)
        assertEquals("and nothing is enrolled unasked", enrollments, alice.enrollments)

        alice.newServerAccount()
        alice.engine.submit(Command.ConnectAgain).ok()
        await { !alice.engine.installation.value.serverKeyLost }
        await { alice.engine.installation.value.enrollment == EnrollmentStatus.Active }
        assertEquals(enrollments + 1, alice.enrollments)
        assertEquals(identity, alice.engine.installation.value.fingerprint)
        await { alice.engine.conversations.value.singleOrNull()?.route != Route.Active }
        assertEquals("before the loss", alice.messages().single().text)

        // Disconnecting must not bring back cleanup at the account whose key is gone.
        alice.engine.submit(Command.Disconnect(alice.engine.conversations.value.single().contact)).ok()
        delay(500)
        assertEquals(0, alice.pendingLinkCleanups())
        alice.engine.setForeground(true)
        alice.catchUp()
        bob.catchUp()
        pair(alice, bob, again = true)
        alice.send("after connecting again")
        bob.received("after connecting again")
        assertEquals(1, alice.engine.conversations.value.size)
    }

    @Test fun aContactWithANewServerAccountIsReachedAgainThroughACode() = runBlocking<Unit> {
        val (alice, bob) = connected()
        alice.send("before")
        bob.received("before")
        val trust = alice.contact().fingerprint
        bob.vaultKey = null
        bob.restart()
        await { bob.engine.installation.value.serverKeyLost }
        bob.newServerAccount()
        bob.engine.submit(Command.ConnectAgain).ok()
        await { bob.engine.installation.value.enrollment == EnrollmentStatus.Active }
        bob.engine.setForeground(true)
        // Goes to the old account, which nobody reads any more.
        alice.send("while away")

        val contact = bob.engine.conversations.value.single().contact
        bob.engine.submit(Command.GetLinkCode(contact)).ok()
        await { bob.engine.linkFixes.value.singleOrNull()?.code != null }
        await { bob.engine.fixingLink.value != null }
        val code = bob.engine.linkFixes.value.single().code!!
        alice.engine.submit(Command.EnterLinkCode(alice.engine.conversations.value.single().contact, code.lowercase())).ok()

        for (device in listOf(alice, bob)) await {
            device.engine.linkFixes.value.singleOrNull()?.result == LinkFixResult.Fixed
        }
        await { bob.engine.conversations.value.single().route == Route.Active }
        assertEquals(trust, alice.contact().fingerprint)
        assertEquals(1, alice.engine.conversations.value.size)
        bob.send("again")
        alice.received("again")
        alice.send("and back")
        bob.received("and back")
        assertEquals(1, bob.serverLinks().size)
        alice.engine.submit(Command.AcknowledgeLinkFix(alice.engine.conversations.value.single().contact)).ok()
        await { alice.engine.linkFixes.value.isEmpty() && alice.engine.unfinished.value == null }
    }

    @Test fun contactsWhoBothMovedToAnotherServerNeedNoNewPairing() = runBlocking<Unit> {
        val (alice, bob) = connected()
        val trust = alice.contact().fingerprint
        alice.switchServer()
        bob.switchServer()
        val contact = alice.engine.conversations.value.single().contact
        alice.engine.submit(Command.GetLinkCode(contact)).ok()
        await { alice.engine.linkFixes.value.singleOrNull()?.code != null }
        val code = alice.engine.linkFixes.value.single().code!!
        bob.engine.submit(Command.EnterLinkCode(bob.engine.conversations.value.single().contact, code)).ok()
        for (device in listOf(alice, bob)) await {
            device.engine.linkFixes.value.singleOrNull()?.result == LinkFixResult.Fixed
        }
        assertEquals(trust, alice.contact().fingerprint)
        alice.send("from the new server")
        bob.received("from the new server")
        bob.send("here too")
        alice.received("here too")
    }

    @Test fun aServerChangedWhileAnEnrollmentIsBeingStoredIsNotMarkedActive() = runBlocking<Unit> {
        val alice = device()
        alice.ready()
        alice.onStore = {
            runBlocking { alice.engine.submit(Command.SetServer("https://second.example")).ok() }
        }
        alice.engine.submit(Command.Initialize("Alice")).ok()

        await { alice.enrollments == 2 }
        await { alice.engine.installation.value.enrollment == EnrollmentStatus.Active }
        assertEquals("https://second.example", alice.engine.installation.value.serverOrigin)
        assertEquals(null, alice.engine.installation.value.error)
    }

    private suspend fun Device.switchServer() {
        val before = enrollments
        newServerAccount()
        engine.submit(Command.ConfirmServerSwitch("https://second.example")).ok()
        await { enrollments == before + 1 }
        await { engine.installation.value.enrollment == EnrollmentStatus.Active }
    }

    @Test fun anInvitationMadeAtAnotherServerIsNotExportedAgain() = runBlocking<Unit> {
        val alice = device()
        alice.setUp("Alice")
        val invitation = alice.engine.submit(Command.StartPairing(PairingMode.Combined)).ok()
        alice.engine.exportPairing(invitation).ok()

        alice.switchServer()

        assertEquals(ErrorCode.WrongOrigin, alice.engine.exportPairing(invitation).code())
    }

    @Test fun aServerChangedWhileALinkIsBeingCheckedLeavesNoActiveRouteWithoutARow() = runBlocking<Unit> {
        val alice = device()
        val bob = device()
        alice.setUp("Alice")
        bob.setUp("Bob")
        val invitation = alice.engine.submit(Command.StartPairing(PairingMode.Combined)).ok()
        val scanned = bob.engine.importPairing(alice.engine.exportPairing(invitation).ok(), PairingSource.Camera).ok()
        bob.approve(scanned)
        val response = bob.engine.exportPairing(scanned).ok()
        bob.engine.submit(Command.RetryPairingRoute(scanned)).ok()
        alice.engine.importPairing(response, PairingSource.Camera).ok()
        alice.approve(invitation)
        alice.onListLinks = { runBlocking { alice.switchServer() } }

        alice.engine.submit(Command.RetryPairingRoute(invitation))

        assertEquals(null, alice.onListLinks)
        assertTrue(alice.pairing(invitation).route != Route.Active)
    }

    /**
     * The server is changed while maintenance waits for an earlier list, with the clock behind the
     * second pairing's start, so that giving up its route by time misses it. The link stays on the
     * old server, which this phone can no longer reach, and the user is told.
     */
    @Test fun aServerChangedBeforeAWaitingPairingIsRetriedDoesNotActivateItAndSaysSo() = runBlocking<Unit> {
        val (alice, _) = connected()
        alice.engine.setForeground(false)
        val carol = device()
        carol.setUp("Carol")
        alice.movePairingClock(10_000)
        val invitation = alice.engine.submit(Command.StartPairing(PairingMode.Combined)).ok()
        val scanned = carol.engine.importPairing(alice.engine.exportPairing(invitation).ok(), PairingSource.Camera).ok()
        carol.approve(scanned)
        val response = carol.engine.exportPairing(scanned).ok()
        carol.engine.submit(Command.RetryPairingRoute(scanned)).ok()
        val carols = carol.serverLinks().single()
        alice.engine.importPairing(response, PairingSource.Camera).ok()
        alice.movePairingClock(-10_000)
        alice.onListLinks = { runBlocking { alice.switchServer() } }

        alice.approve(invitation)
        alice.engine.setForeground(true)

        // Past the offer's code, after which the pairing's cleanup ends.
        await { alice.onListLinks == null }
        alice.movePairingClock(13 * 60_000)
        await {
            alice.engine.setForeground(false)
            alice.engine.setForeground(true)
            alice.linksLeftBehind() > 0
        }

        assertTrue(alice.pairing(invitation).route != Route.Active)
        assertEquals("nothing records it as this account's route", 0, alice.routeRows(carols.id))
    }

    @Test fun anotherPersonsContactIsNotReplaced() = runBlocking<Unit> {
        val (alice, _) = connected()
        val bobs = alice.engine.conversations.value.single().contact
        val carol = device()
        carol.setUp("Carol")
        val invitation = carol.engine.submit(Command.StartPairing(PairingMode.Combined)).ok()
        val scanned = alice.engine.importPairing(carol.engine.exportPairing(invitation).ok(), PairingSource.Camera).ok()

        val result = alice.engine.submit(Command.ApprovePairing(scanned, alice.pairing(scanned).review!!, bobs))

        assertTrue(result.toString(), result is Admission.Rejected)
        assertEquals(1, alice.engine.conversations.value.size)
    }

    @Test fun aSetAsidePairingStaysOnShow() = runBlocking<Unit> {
        val alice = device()
        alice.setUp("Alice")
        val invitation = alice.engine.submit(Command.StartPairing(PairingMode.Combined)).ok()
        alice.engine.exportPairing(invitation).ok()
        alice.damagePairings()
        alice.restart()
        await { alice.engine.diagnostics.value.unreadablePairings.isNotEmpty() }
        val unreadable = alice.engine.diagnostics.value.unreadablePairings.single()

        alice.engine.submit(Command.SetAsidePairing(unreadable.rowId, unreadable.keyLost)).ok()

        assertEquals(1, alice.engine.diagnostics.value.setAsidePairings)
        alice.restart()
        await { alice.engine.diagnostics.value.setAsidePairings == 1 }
    }

    @Test fun aTextThatExpiredUnconfirmedCanBeSentAgainUnderTheSameId() = runBlocking<Unit> {
        val (alice, bob) = connected()
        bob.engine.setForeground(false)
        alice.keptFor = 2_000
        val id = alice.send("are you there")
        await { alice.messages().single().evidence == Evidence.ServerAccepted }
        assertEquals("not while the server still holds it", false, alice.messages().single().unconfirmed)
        // The server drops it before anyone collects it.
        network.inboxes.values.forEach { it.clear() }
        delay(2_100)
        alice.engine.setForeground(false)
        alice.engine.setForeground(true)
        await { alice.messages().single().unconfirmed }
        alice.keptFor = null
        assertTrue(alice.engine.submit(Command.RetryMessage(alice.conversationId(), id)) is Admission.Accepted)
        bob.engine.setForeground(true)
        bob.received("are you there")
        await { alice.messages().single().evidence.let { it == Evidence.PeerAccepted || it == Evidence.Read } }
        assertEquals(id, bob.messages().single().id)
        assertEquals(false, alice.messages().single().unconfirmed)
    }

    @Test fun aCorrectedClockCanBeConfirmedSoThatInvitationsWorkAgain() = runBlocking<Unit> {
        val alice = device()
        val bob = device()
        alice.setUp("Alice")
        bob.setUp("Bob")
        alice.clockAhead = 86_400_000
        val early = alice.engine.submit(Command.StartPairing(PairingMode.Combined)).ok()
        alice.engine.submit(Command.CancelPairing(early)).ok()
        alice.clockAhead = 0
        val refused = alice.engine.submit(Command.StartPairing(PairingMode.Combined))
        assertEquals(ErrorCode.ClockChanged, refused.code())

        alice.engine.submit(Command.ConfirmClock).ok()

        pair(alice, bob)
    }

    @Test fun aBlockedContactCanStillBeFoundAndUnblockedAfterRemoval() = runBlocking<Unit> {
        val (alice, _) = connected()
        val contact = alice.engine.conversations.value.single().contact
        alice.engine.submit(Command.SetBlocked(contact, true)).ok()
        alice.engine.submit(Command.ConfirmRemove(contact, false)).ok()
        await { alice.engine.conversations.value.isEmpty() }
        await { alice.engine.diagnostics.value.held.singleOrNull()?.blocked == true }

        alice.engine.submit(Command.SetBlocked(contact, false)).ok()

        await { alice.engine.diagnostics.value.held.none { it.blocked } }
        assertEquals("unblocking brings nothing back", 0, alice.engine.conversations.value.size)
    }

    private fun Device.conversationId() = engine.conversations.value.single().id

    @Test fun setupCreatesIdentityAndEnrollsWithoutStoringTheKeyInClearText() = runBlocking<Unit> {
        val alice = device()
        alice.ready()
        assertEquals(IdentityStatus.Uninitialized, alice.engine.installation.value.identity)
        val conversation = ConversationId(UUID.randomUUID())
        assertEquals(
            ErrorCode.SetupRequired,
            alice.engine.send(SendText(UUID.randomUUID(), conversation, "early", null)).code(),
        )
        alice.setUp("Alice")
        val installation = alice.engine.installation.value
        assertEquals(IdentityStatus.Available, installation.identity)
        assertEquals("Alice", installation.displayName)
        assertEquals(DEFAULT_SERVER_ORIGIN, installation.serverOrigin)
        assertNotNull(installation.fingerprint)
        assertFalse(alice.storedCredentials().contains(API_KEY))
        assertFalse(alice.storedCredentials().isEmpty())

        alice.restart()
        assertEquals(installation.fingerprint, alice.engine.installation.value.fingerprint)
        assertEquals(EnrollmentStatus.Active, alice.engine.installation.value.enrollment)
        assertEquals("an enrolled installation does not enroll again", 1, alice.enrollments)
    }

    @Test fun savingAndResettingTheServerLimitsSucceeds() = runBlocking<Unit> {
        val alice = device()
        alice.setUp("Alice")
        alice.engine.submit(Command.SetLimits(null, 1200)).ok()
        alice.engine.submit(Command.SetLimits(null, null)).ok()
        assertEquals(ErrorCode.Invalid, alice.engine.submit(Command.SetLimits(1, null)).code())
    }

    @Test fun onlyStorageFailuresSaySoAndOthersCarryDetailsWithoutMessages() {
        assertEquals(ErrorCode.StorageUnavailable, failure(android.database.sqlite.SQLiteFullException("x")).code)
        assertEquals(ErrorCode.StorageUnavailable, failure(RuntimeException(java.io.IOException("x"))).code)
        val error = failure(IllegalStateException("secret name", ClassCastException("secret text")))
        assertEquals(ErrorCode.Unexpected, error.code)
        val details = error.details.orEmpty()
        assertTrue(details, "ClassCastException" in details && "secret" !in details)
    }

    @Test fun failedEnrollmentIsRetryableAndAnUncertainOneWaitsForTheUser() = runBlocking<Unit> {
        val alice = device()
        alice.ready()
        alice.enrollFailure = TransportFailure.Uncertain
        alice.engine.submit(Command.Initialize("Alice")).ok()
        await { alice.engine.installation.value.enrollment == EnrollmentStatus.Uncertain }
        assertEquals(ErrorCode.Uncertain, alice.engine.installation.value.error?.code)
        alice.restart()
        delay(200)
        assertEquals("never repeated on its own", 1, alice.enrollments)

        alice.enrollFailure = TransportFailure.Temporary
        alice.engine.submit(Command.RetryEnrollment).ok()
        await { alice.engine.installation.value.enrollment == EnrollmentStatus.Unreachable }
        val invitation = alice.engine.submit(Command.StartPairing(PairingMode.Combined)).ok()
        assertEquals(ErrorCode.RouteUnavailable, alice.engine.exportPairing(invitation).code())

        alice.enrollFailure = null
        alice.engine.submit(Command.RetryEnrollment).ok()
        await { alice.engine.installation.value.enrollment == EnrollmentStatus.Active }
        alice.engine.exportPairing(invitation).ok()
        assertNull(alice.engine.installation.value.error)
    }

    @Test fun twoInstallationsPairAndExchangeMessagesWithDeliveryStates() = runBlocking<Unit> {
        val (alice, bob) = connected()
        assertEquals("Bob-side peer", 1, bob.engine.conversations.value.size)
        assertEquals(alice.engine.installation.value.fingerprint, bob.contact().fingerprint)
        assertEquals(bob.engine.installation.value.fingerprint, alice.contact().fingerprint)
        // The display names cross the link.
        await { bob.engine.conversations.value.single().title == "Alice" }
        await { alice.engine.conversations.value.single().title == "Bob" }

        val sent = alice.send("hello bob")
        bob.received("hello bob")
        assertEquals(1, bob.engine.conversations.value.single().unread)
        await { alice.messages().first().evidence == Evidence.PeerAccepted }
        assertTrue(bob.sink.posted.isNotEmpty())

        val incoming = bob.messages().first()
        assertEquals(sent, incoming.id)
        assertEquals(Direction.Incoming, incoming.direction)
        val token = ForegroundToken(UUID.randomUUID())
        val bobConversation = bob.engine.conversations.value.single().id
        bob.engine.submit(Command.MarkShown(bobConversation, setOf(incoming.id), token)).ok()
        assertEquals(0, bob.engine.conversations.value.single().unread)
        await { alice.messages().first().evidence == Evidence.Read }

        bob.send("hello alice", incoming.id)
        alice.received("hello alice")
        val reply = alice.messages().first().reply
        assertEquals(ReplyAvailability.Available, reply?.availability)
        assertEquals("hello bob", reply?.preview)

        val hits = (alice.engine.search(SearchQuery("BOB", null, 10)).first { it !is Load.Loading } as Load.Data).value
        assertEquals(1, hits.hits.size)
    }

    @Test fun historyAndDraftsSurviveProcessDeathAndMessagingContinues() = runBlocking<Unit> {
        val (alice, bob) = connected()
        alice.send("before")
        bob.received("before")
        val conversation = alice.engine.conversations.value.single().id
        alice.engine.submit(Command.SaveDraft(conversation, Draft("half typed", null))).ok()

        alice.restart()
        assertEquals("half typed", alice.engine.conversations.value.single().draft?.text)
        assertEquals("before", alice.messages().single().text)
        alice.engine.setForeground(true)
        alice.send("after")
        bob.received("after")
    }

    @Test fun blockingAndDisconnectingStopSendingAndRemovalHidesTheContact() = runBlocking<Unit> {
        val (alice, bob) = connected()
        val contact = alice.engine.conversations.value.single().contact
        alice.engine.submit(Command.SetNickname(contact, "Robert")).ok()
        await { alice.engine.conversations.value.single().title == "Robert" }

        alice.engine.submit(Command.SetBlocked(contact, true)).ok()
        await { alice.contact().blocked }
        val conversation = alice.engine.conversations.value.single().id
        val blocked = alice.engine.send(SendText(UUID.randomUUID(), conversation, "no", null))
        assertTrue(blocked is Admission.Rejected)
        await { network.links.links.isEmpty() }

        alice.engine.submit(Command.SetBlocked(contact, false)).ok()
        assertTrue(
            "unblocking restores no link",
            alice.engine.send(SendText(UUID.randomUUID(), conversation, "no", null)) is Admission.Rejected,
        )
        alice.engine.submit(Command.ConfirmRemove(contact, deleteHistory = true)).ok()
        await { alice.engine.conversations.value.isEmpty() }
        assertEquals(1, bob.engine.conversations.value.size)
    }

    @Test fun aSecureConnectionFailureIsShownAndClears() = runBlocking<Unit> {
        val alice = device()
        alice.ready()
        alice.enrollFailure = TransportFailure.Temporary
        alice.enrollDetail = "Insecure\njavax.net.ssl.SSLException"
        alice.engine.submit(Command.Initialize("Alice")).ok()
        await { alice.engine.diagnostics.value.connection == ConnectionProblem.Insecure }
        assertEquals(EnrollmentStatus.Unreachable, alice.engine.installation.value.enrollment)

        alice.enrollFailure = null
        alice.engine.submit(Command.RetryEnrollment).ok()
        await { alice.engine.diagnostics.value.connection == null }
        alice.connection.value = ConnectionFault(ConnectionProblem.Unreachable)
        await { alice.engine.diagnostics.value.connection == ConnectionProblem.Unreachable }
    }

    @Test fun setupIsRepeatedByItselfUntilTheServerCanBeTalkedTo() = runBlocking<Unit> {
        val alice = device()
        alice.enrollFailure = TransportFailure.Temporary
        alice.enrollDetail = ConnectionProblem.TlsVersion.name
        alice.engine.setForeground(true)
        alice.engine.submit(Command.Initialize("Alice")).ok()
        await { alice.engine.diagnostics.value.connection == ConnectionProblem.TlsVersion }

        alice.enrollFailure = null
        await { alice.engine.installation.value.enrollment == EnrollmentStatus.Active }
        await { alice.engine.diagnostics.value.connection == null }
    }

    @Test fun droppedDataIsReportedUntilAcknowledged() = runBlocking<Unit> {
        val alice = device()
        alice.setUp("Alice")
        alice.dropReceivedData()
        await { alice.engine.diagnostics.value.lostMessages == 1 }
        alice.restart()
        assertEquals(1, alice.engine.diagnostics.value.lostMessages)
        alice.engine.submit(Command.AcknowledgeLostMessages(alice.engine.diagnostics.value.lossMark)).ok()
        await { alice.engine.diagnostics.value.lostMessages == 0 }
    }

    /** True when polls still happen over a period that spans several of them. */
    private suspend fun Device.polling(): Boolean {
        val before = polls
        delay(500)
        return polls > before
    }

    @Test fun instantDeliveryPollsWhileNotVisible() = runBlocking<Unit> {
        val alice = device()
        alice.setUp("Alice")
        assertFalse(alice.polling())
        alice.engine.setInstantDelivery(true)
        await { alice.polling() }
        alice.engine.setForeground(true)
        alice.engine.setForeground(false)
        assertTrue("leaving the app keeps it polling", alice.polling())
        alice.engine.setInstantDelivery(false)
        await { !alice.polling() }
    }

    @Test fun aSlowEnrollmentDoesNotDelayAStop() = runBlocking<Unit> {
        val alice = device()
        alice.ready()
        alice.enrollGate = CompletableDeferred()
        alice.engine.submit(Command.Initialize("Alice")).ok()
        await { alice.enrollments == 1 }
        val before = alice.scheduled()
        alice.engine.setForeground(true)
        await { alice.scheduled() > before }
        delay(200)
        val started = alice.scheduled()
        // Stopping hands persisted work to the scheduler while the enrollment still hangs.
        alice.engine.setForeground(false)
        await { alice.scheduled() > started }
        alice.enrollGate!!.complete(Unit)
    }

    @Test fun aResetRemovesTheOldContactsBeforeTheNewIdentityShows() = runBlocking<Unit> {
        val (alice, _) = connected()
        val old = alice.engine.installation.value.fingerprint
        alice.recordIdentityLost()
        alice.engine.submit(Command.ConfirmReset).ok()
        await { alice.engine.installation.value.identity == IdentityStatus.Available }
        assertTrue(alice.engine.conversations.value.isEmpty())
        assertTrue(old != alice.engine.installation.value.fingerprint)
    }

    @Test fun anEnrollmentLeftPendingByADeadProcessIsNotRepeatedOnItsOwn() = runBlocking<Unit> {
        val alice = device()
        alice.ready()
        alice.enrollFailure = TransportFailure.Temporary
        alice.engine.submit(Command.Initialize("Alice")).ok()
        await { alice.engine.installation.value.enrollment == EnrollmentStatus.Unreachable }
        alice.recordPendingEnrollment()
        alice.restart()
        alice.engine.setForeground(true)
        await { alice.engine.installation.value.enrollment == EnrollmentStatus.Uncertain }
        delay(200)
        assertEquals(1, alice.enrollments)
        alice.enrollFailure = null
        alice.engine.submit(Command.RetryEnrollment).ok()
        await { alice.engine.installation.value.enrollment == EnrollmentStatus.Active }
    }

    @Test fun theVisibleConversationIsRecordedBeforeTheCallReturns() = runBlocking<Unit> {
        val alice = device()
        alice.ready()
        val id = ConversationId(UUID.randomUUID())
        alice.engine.setVisibleConversation(id)
        assertEquals(id.value.toString(), alice.visibleConversation())
        alice.engine.setVisibleConversation(null)
        assertNull(alice.visibleConversation())
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun aStoredPictureCanBeReadBack() = runBlocking<Unit> {
        val alice = device()
        alice.setUp("Alice")
        val bytes = ByteArrayOutputStream().also {
            Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        alice.engine.submit(Command.SetOwnAvatar(AvatarInput(bytes))).ok()
        await { alice.engine.installation.value.avatar != null }
        assertTrue(bytes.contentEquals(alice.engine.avatar(alice.engine.installation.value.avatar!!)))
        assertNull(alice.engine.avatar(AvatarRef("../credentials")))
    }

    @Test fun aFileIsSentShownKeptAcrossARestartAndCleanedUpWithItsMessage() = runBlocking<Unit> {
        val (alice, bob) = connected()
        await { alice.engine.conversations.value.single().acceptsFiles }
        await { bob.engine.conversations.value.single().acceptsFiles }
        val conversation = alice.engine.conversations.value.single().id
        val allowance = alice.engine.fileAllowance(conversation, "../photo.png", "image/png").ok()
        // The contact takes chunked transfers; what one packet holds is what bytes alone may carry.
        val single = us.voidpoint.arqs.chat.files.FileLimits()
            .singlePacket(us.voidpoint.arqs.chat.files.FileFrame.maxMetadataBytes("photo.png", "image/png")).bytes.toInt()
        assertTrue(allowance.maxBytes > single)

        val over = ByteArray(single + 1)
        assertEquals(
            ErrorCode.Oversize,
            alice.engine.sendFile(SendFile(UUID.randomUUID(), conversation, "photo.png", "image/png", over)).code(),
        )
        val bytes = ByteArray(single) { (it % 251).toByte() }
        val action = SendFile(UUID.randomUUID(), conversation, "../photo.png", "image/png", bytes)
        val id = alice.engine.sendFile(action).ok()
        assertEquals("a repeated request admits once", id, alice.engine.sendFile(action).ok())

        await { bob.messages().any { it.attachment != null } }
        val received = bob.messages().single { it.attachment != null }
        assertEquals("photo.png", received.text)
        assertEquals(Attachment("photo.png", "image/png", bytes.size.toLong(), true), received.attachment)
        await { alice.messages().single { it.id == id }.evidence == Evidence.PeerAccepted }

        bob.restart()
        alice.restart()
        val bobConversation = bob.engine.conversations.value.single().id
        assertArrayEquals(bytes, bob.engine.fileBytes(bobConversation, received.id, Direction.Incoming))
        assertArrayEquals(bytes, alice.engine.fileBytes(conversation, id, Direction.Outgoing))

        // What the app made of it stays as long as the file does, and goes with it.
        val kept = bob.engine.kept(bobConversation, received.id, Direction.Incoming)!!
        assertFalse(kept.exists())
        File(kept, "preview").apply { parentFile!!.mkdirs() }.writeText("small")
        val left = File(kept.parentFile, "f-${UUID.randomUUID()}").apply { mkdirs() }
        bob.engine.runtime.maintain()
        assertTrue(File(kept, "preview").exists())
        assertFalse("made of a file that is gone", left.exists())
        assertNull("unknown", bob.engine.kept(bobConversation, MessageId(UUID.randomUUID()), Direction.Incoming))

        bob.engine.submit(Command.ConfirmDelete(bobConversation, received.id, received.order)).ok()
        assertNull(bob.engine.fileBytes(bobConversation, received.id, Direction.Incoming))
        assertNull(bob.engine.kept(bobConversation, received.id, Direction.Incoming))
        bob.engine.runtime.maintain()
        assertFalse(kept.exists())
    }

    @Test fun aCaptionAndItsFileAreQueuedTogetherOrNotAtAll() = runBlocking<Unit> {
        val (alice, bob) = connected()
        await { alice.engine.conversations.value.single().acceptsFiles }
        val conversation = alice.engine.conversations.value.single().id
        fun caption(text: String) = SendText(UUID.randomUUID(), conversation, text, null)
        fun file(bytes: ByteArray, text: SendText) =
            SendFile(UUID.randomUUID(), conversation, "p.png", "image/png", bytes, text)

        // A refused file takes its text with it.
        val tooLarge = ByteArray(2_000_000)
        assertEquals(ErrorCode.Oversize, alice.engine.sendFile(file(tooLarge, caption("never"))).code())
        // So does a text that cannot be queued: the file is not kept either.
        val refused = file(byteArrayOf(1), caption(""))
        assertTrue(alice.engine.sendFile(refused) is Admission.Rejected)

        alice.engine.sendFile(file(byteArrayOf(9, 8, 7), caption("look"))).ok()
        await { bob.messages().size == 2 }
        val sent = alice.messages().sortedBy { it.order }
        assertEquals(listOf("look", "p.png"), sent.map { it.text })
        assertEquals(setOf("look", "p.png"), bob.messages().map { it.text }.toSet())
    }

    @Test fun aPeerReusingOurMessageIdDoesNotShadowEitherFile() = runBlocking<Unit> {
        val (alice, bob) = connected()
        await { alice.engine.conversations.value.single().acceptsFiles }
        await { bob.engine.conversations.value.single().acceptsFiles }
        val ours = alice.engine.conversations.value.single().id
        val theirs = bob.engine.conversations.value.single().id
        val id = UUID.randomUUID()
        val mine = byteArrayOf(1, 2, 3)
        val other = byteArrayOf(4, 5)
        alice.engine.sendFile(SendFile(id, ours, "mine.bin", "a/b", mine)).ok()
        await { bob.messages().any { it.attachment != null } }
        bob.engine.sendFile(SendFile(id, theirs, "other.bin", "a/b", other)).ok()
        await { alice.messages().count { it.id.value == id } == 2 }

        assertArrayEquals(mine, alice.engine.fileBytes(ours, MessageId(id), Direction.Outgoing))
        assertArrayEquals(other, alice.engine.fileBytes(ours, MessageId(id), Direction.Incoming))
        assertArrayEquals(mine, bob.engine.fileBytes(theirs, MessageId(id), Direction.Incoming))
        assertArrayEquals(other, bob.engine.fileBytes(theirs, MessageId(id), Direction.Outgoing))
    }

    @Test fun deletingOneOfTwoMessagesWithTheSameIdLeavesTheOther() = runBlocking<Unit> {
        val (alice, bob) = connected()
        val ours = alice.engine.conversations.value.single().id
        val theirs = bob.engine.conversations.value.single().id
        for (deleted in listOf(Direction.Incoming, Direction.Outgoing)) {
            val id = UUID.randomUUID()
            bob.engine.send(SendText(id, theirs, "question $deleted", null)).ok()
            await { alice.messages().any { it.id.value == id } }
            alice.engine.send(SendText(id, ours, "answer $deleted", null)).ok()
            await { alice.messages().count { it.id.value == id } == 2 }
            val target = alice.messages().single { it.id.value == id && it.direction == deleted }
            assertEquals(
                "an ID alone deletes nothing", ErrorCode.Invalid,
                alice.engine.submit(Command.ConfirmDelete(ours, target.id)).code(),
            )
            alice.engine.submit(Command.ConfirmDelete(ours, target.id, target.order)).ok()
            val left = alice.messages().filter { it.id.value == id }
            assertEquals("after deleting the $deleted one", 1, left.size)
            assertTrue(left.single().direction != deleted)
        }
    }

    @Test fun aQuoteOfAnIdThatNamesTwoMessagesIsNotGuessed() = runBlocking<Unit> {
        val (alice, bob) = connected()
        val ours = alice.engine.conversations.value.single().id
        val theirs = bob.engine.conversations.value.single().id
        val id = UUID.randomUUID()
        bob.engine.send(SendText(id, theirs, "theirs", null)).ok()
        await { alice.messages().any { it.id.value == id } }
        alice.engine.send(SendText(id, ours, "ours", null)).ok()
        alice.send("the reply", MessageId(id))
        fun quote(messages: List<Message>) = messages.single { it.text == "the reply" }.reply!!
        assertEquals(ReplyAvailability.Missing, quote(alice.messages()).availability)
        assertNull(quote(alice.messages()).preview)
    }

    @Test fun aLinkTheServerOmitsForAWhileComesBack() = runBlocking<Unit> {
        val (alice, _) = connected()
        val listed = network.links.links.toList()
        network.links.links.clear()
        alice.checkLinks()
        assertTrue(alice.engine.conversations.value.single().route != Route.Active)
        network.links.links += listed
        alice.checkLinks()
        await { alice.engine.conversations.value.single().route == Route.Active }
    }

    @Test fun anInvitationThatNeverFinishesCostsNothingAndLeavesNothingBehind() = runBlocking<Unit> {
        val alice = device()
        val bob = device()
        alice.setUp("Alice")
        bob.setUp("Bob")
        // Bob answers, but Alice's camera never reads his response.
        val first = alice.engine.submit(Command.StartPairing(PairingMode.Combined)).ok()
        val scanned = bob.engine.importPairing(alice.engine.exportPairing(first).ok(), PairingSource.Camera).ok()
        bob.approve(scanned)
        bob.engine.submit(Command.RetryPairingRoute(scanned)).ok()
        bob.engine.setForeground(true)
        repeat(3) { bob.engine.runtime.maintain(); delay(100) }
        assertEquals("the name waits for an answer", 0, bob.packetsSent)
        assertEquals(listOf(scanned), bob.engine.pendingPairings.value)
        assertTrue(bob.pairing(scanned).awaitingPeer)

        // They try again with a new invitation, and this time it works.
        pair(alice, bob, again = true)
        alice.engine.setForeground(true)
        await { bob.engine.conversations.value.single().title == "Alice" }
        await { alice.engine.conversations.value.single().title == "Bob" }
        await { bob.engine.pendingPairings.value.isEmpty() }
        assertEquals(0, alice.engine.diagnostics.value.lostMessages)
        assertEquals(0, bob.engine.diagnostics.value.lostMessages)
    }

    @Test fun anApprovedPairingFinishesWithBothScreensOff() = runBlocking<Unit> {
        val alice = device()
        val bob = device()
        alice.setUp("Alice")
        bob.setUp("Bob")
        val first = alice.engine.submit(Command.StartPairing(PairingMode.Combined)).ok()
        assertNull("nothing approved", alice.engine.finishingPairing.value)
        val scanned = bob.engine.importPairing(alice.engine.exportPairing(first).ok(), PairingSource.Camera).ok()
        bob.approve(scanned)
        bob.engine.submit(Command.RetryPairingRoute(scanned)).ok()
        alice.engine.importPairing(bob.engine.exportPairing(scanned).ok(), PairingSource.Camera).ok()
        alice.approve(first)
        // Neither app is visible any more. What the app's service does while a pairing is being finished:
        for (device in listOf(alice, bob)) {
            await { device.engine.finishingPairing.value != null }
            device.engine.setFinishingPairing(true)
        }
        // Refused when the app has finished it by itself meanwhile.
        alice.engine.submit(Command.RetryPairingRoute(first))
        await { alice.engine.confirmedPairings.value == listOf(first) && bob.engine.confirmedPairings.value == listOf(scanned) }
        await { alice.engine.finishingPairing.value == null && bob.engine.finishingPairing.value == null }
    }

    @Test fun aTextWaitsForAnEarlierOneThatIsWaitingOutARetry() = runBlocking<Unit> {
        val (alice, bob) = connected()
        await { alice.engine.conversations.value.single().title == "Bob" }
        alice.offline = true
        alice.send("first")
        await { alice.messages().any { it.sendStatus == SendStatus.Waiting } }
        alice.offline = false
        val started = System.currentTimeMillis()
        alice.send("second")
        await { bob.messages().size == 2 }
        assertEquals(listOf("first", "second"), bob.messages().map { it.text }.reversed())
        assertTrue("without waiting for the first one's retry", System.currentTimeMillis() - started < 15_000)
    }

    @Test fun groupTextsKeepTheirOrderToo() = runBlocking<Unit> {
        val three = listOf("Alice", "Bob", "Carol").map { name ->
            Device(network, groups = true).also { devices += it; it.setUp(name) }
        }
        val (alice, bob, carol) = three
        pairAlso(alice, bob)
        pairAlso(alice, carol)
        pairAlso(bob, carol)
        three.forEach { it.engine.setForeground(true) }
        await { alice.engine.conversations.value.all { it.groupSupport == GroupSupport.Yes } }
        val members = alice.engine.conversations.value.map { it.contact }
        val conversation = alice.engine.submit(Command.CreateGroup(UUID.randomUUID(), members, "Trip")).ok()
        for (invitee in listOf(bob, carol)) {
            await { invitee.engine.groups.value.singleOrNull()?.canAccept == true }
            invitee.engine.submit(Command.AcceptGroup(invitee.engine.groups.value.single().conversation)).ok()
        }
        for (device in three) await { device.engine.groups.value.single().state == GroupState.Active }

        suspend fun Device.texts(id: ConversationId) =
            (engine.history(id, HistoryWindow(null, 50)).first { it !is Load.Loading } as Load.Data).value.messages
        alice.offline = true
        alice.engine.send(SendText(UUID.randomUUID(), conversation, "first", null)).ok()
        await { alice.texts(conversation).single().sendStatus == SendStatus.Waiting }
        alice.offline = false
        alice.engine.send(SendText(UUID.randomUUID(), conversation, "second", null)).ok()
        for (device in listOf(bob, carol)) {
            val id = device.engine.groups.value.single().conversation
            await { device.texts(id).size == 2 }
            assertEquals(listOf("first", "second"), device.texts(id).map { it.text }.reversed())
        }
    }

    @Test fun textsWrittenWhileALinkIsMissingArriveInOrderWhenItReturns() = runBlocking<Unit> {
        val (alice, bob) = connected()
        val listed = network.links.links.toList()
        // A text that failed once, and is still backing off when the link goes.
        alice.offline = true
        alice.send("zero")
        await { alice.messages().any { it.sendStatus == SendStatus.Waiting } }
        alice.offline = false
        network.links.links.clear()
        alice.checkLinks()
        await { alice.engine.conversations.value.single().route == Route.Unavailable }
        alice.send("one")
        alice.send("two")
        await { alice.messages().count { it.sendStatus == SendStatus.Waiting } == 3 }
        network.links.links += listed
        alice.checkLinks()
        await { alice.engine.conversations.value.single().route == Route.Active }
        alice.send("three")

        await { bob.engine.conversations.value.singleOrNull()?.preview == "three" }
        await { bob.messages().size == 4 }
        assertEquals(listOf("zero", "one", "two", "three"), bob.messages().map { it.text }.reversed())
    }

    @Test fun trustThatNothingShowsIsListedUntilTheUserDecides() = runBlocking<Unit> {
        val (alice, bob) = connected()
        alice.loseContactAndSessions()
        alice.restart()
        await { alice.engine.diagnostics.value.incompletePairings.isNotEmpty() }
        val incomplete = alice.engine.diagnostics.value.incompletePairings.single()
        assertTrue(!incomplete.canFinish)
        assertEquals(bob.engine.installation.value.fingerprint, incomplete.fingerprint)

        // Pairing again with the same person replaces it.
        val invitation = bob.engine.submit(Command.StartPairing(PairingMode.IdentityOnly)).ok()
        val scanned = alice.engine.importPairing(bob.engine.exportPairing(invitation).ok(), PairingSource.Camera).ok()
        val view = alice.pairing(scanned)
        assertEquals(
            ErrorCode.ReplacementRequired,
            alice.engine.submit(Command.ApprovePairing(scanned, view.review!!, null)).code(),
        )
        alice.engine.submit(Command.ApprovePairing(scanned, view.review!!, null, incomplete.id)).ok()
        await { alice.engine.conversations.value.size == 1 }
        await { alice.engine.diagnostics.value.incompletePairings.isEmpty() }
    }

    @Test fun removingIncompleteTrustNeedsTheShownFingerprint() = runBlocking<Unit> {
        val (alice, _) = connected()
        alice.loseContactAndSessions()
        alice.restart()
        await { alice.engine.diagnostics.value.incompletePairings.isNotEmpty() }
        val incomplete = alice.engine.diagnostics.value.incompletePairings.single()
        val wrong = Command.RemoveIncompleteTrust(incomplete.id, "00".repeat(32))
        assertEquals(ErrorCode.VerificationRequired, alice.engine.submit(wrong).code())
        alice.engine.submit(Command.RemoveIncompleteTrust(incomplete.id, incomplete.fingerprint)).ok()
        await { alice.engine.diagnostics.value.incompletePairings.isEmpty() }
    }

    @Test fun identityOnlyPairingPublishesAContactWithoutALink() = runBlocking<Unit> {
        val alice = device()
        val bob = device()
        alice.setUp("Alice")
        bob.setUp("Bob")
        val invitation = alice.engine.submit(Command.StartPairing(PairingMode.IdentityOnly)).ok()
        val scanned = bob.engine.importPairing(alice.engine.exportPairing(invitation).ok(), PairingSource.Camera).ok()
        bob.approve(scanned)
        alice.engine.importPairing(bob.engine.exportPairing(scanned).ok(), PairingSource.Camera).ok()
        alice.approve(invitation)
        await { alice.engine.conversations.value.size == 1 && bob.engine.conversations.value.size == 1 }
        assertEquals(Route.Missing, alice.engine.conversations.value.single().route)
        assertTrue(network.links.links.isEmpty())
    }

    @Test fun anUnfinishedPairingIsOfferedAgainAfterARestart() = runBlocking<Unit> {
        val alice = device()
        alice.setUp("Alice")
        val invitation = alice.engine.submit(Command.StartPairing(PairingMode.Combined)).ok()
        val first = alice.engine.exportPairing(invitation).ok()
        alice.restart()
        assertEquals(listOf(invitation), alice.engine.pendingPairings.value)
        assertTrue(first.copyBytes().contentEquals(alice.engine.exportPairing(invitation).ok().copyBytes()))
        alice.engine.submit(Command.CancelPairing(invitation)).ok()
        await { alice.engine.pendingPairings.value.isEmpty() }
    }

    @Test fun serverAddressesAreValidatedAndAnEnrolledServerChangesOnlyOnConfirmation() = runBlocking<Unit> {
        val alice = device()
        alice.ready()
        assertEquals(ErrorCode.Invalid, alice.engine.submit(Command.SetServer("http://x.example")).code())
        alice.engine.submit(Command.SetServer("https://first.example")).ok()
        alice.setUp("Alice")
        assertEquals("https://first.example", alice.engine.installation.value.serverOrigin)
        assertEquals(ErrorCode.WrongOrigin, alice.engine.submit(Command.SetServer("https://second.example")).code())
        alice.engine.submit(Command.ConfirmServerSwitch("https://second.example/")).ok()
        await {
            alice.engine.installation.value.let {
                it.serverOrigin == "https://second.example" && it.enrollment == EnrollmentStatus.Active
            }
        }
        assertEquals(2, alice.enrollments)
    }
}
