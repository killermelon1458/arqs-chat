package us.voidpoint.arqs.chat.runtime.platform.harness

import us.voidpoint.arqs.chat.core.limits.Limits
import us.voidpoint.arqs.chat.files.FileLimits
import us.voidpoint.arqs.chat.runtime.platform.MemoryLimitStore
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.contract.MessageId
import us.voidpoint.arqs.chat.contract.SendText
import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import us.voidpoint.arqs.chat.files.FileFrame
import us.voidpoint.arqs.chat.files.SingleFile
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.runtime.platform.Deferral
import us.voidpoint.arqs.chat.runtime.platform.RetryLedger
import us.voidpoint.arqs.chat.core.ports.Submission
import us.voidpoint.arqs.chat.core.ports.SubmissionReceipt
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import us.voidpoint.arqs.chat.runtime.pairing.FakeRelay
import us.voidpoint.arqs.chat.runtime.pairing.TEST_ORIGIN
import us.voidpoint.arqs.chat.runtime.pairing.TestParty
import us.voidpoint.arqs.chat.runtime.platform.ChatRuntime
import us.voidpoint.arqs.chat.runtime.platform.ConversationNotice
import us.voidpoint.arqs.chat.runtime.platform.NotificationMarks
import us.voidpoint.arqs.chat.runtime.platform.NotificationSink
import us.voidpoint.arqs.chat.runtime.platform.RuntimeDependencies
import us.voidpoint.arqs.chat.runtime.platform.RuntimeTiming
import us.voidpoint.arqs.chat.runtime.platform.WorkScheduler
import us.voidpoint.arqs.chat.runtime.storage.*
import us.voidpoint.arqs.e2ee.InspectedInvitation
import us.voidpoint.arqs.e2ee.InspectedResponse
import us.voidpoint.arqs.e2ee.PairingApproval
import us.voidpoint.arqs.e2ee.RelationshipId

internal class FakeScheduler : WorkScheduler {
    var periodic = 0
    var cancels = 0
    val delays = mutableListOf<Long>()
    override fun ensurePeriodic() { periodic++ }
    override fun scheduleIn(delayMs: Long) { delays += delayMs }
    override fun cancel() { cancels++ }
    var awaitingWifi = false
    override fun awaitWifi(wanted: Boolean) { awaitingWifi = wanted }
}

internal class FakeSink : NotificationSink {
    val posted = mutableListOf<ConversationNotice>()
    private val active = mutableSetOf<String>()
    override fun post(notice: ConversationNotice) {
        posted += notice
        active += notice.conversationId
    }
    override fun cancel(conversationId: String) { active -= conversationId }
    override fun shown(): Set<String> = active.toSet()

    val reactions = mutableListOf<ConversationNotice>()
    private val activeReactions = mutableSetOf<String>()
    override fun postReaction(notice: ConversationNotice) {
        reactions += notice
        activeReactions += notice.conversationId
    }
    override fun cancelReaction(conversationId: String) { activeReactions -= conversationId }
    override fun shownReactions(): Set<String> = activeReactions.toSet()
}

/** Endpoint inboxes of a relay whose links come from [FakeRelay]. Packets wait until acknowledged. */
internal class Network {
    val links = FakeRelay()
    /** The server's packet limit; larger submissions are refused as the real server does. */
    var maxPacketBytes = Long.MAX_VALUE
    val inboxes = HashMap<UUID, MutableList<Delivery>>()
    /** Packets need a link between the two ends, as on the real server. */
    var needsLink = false
}

/** One installation with a real database and E2EE engine, running the composed runtime. */
internal class Node(
    private val network: Network,
    /** None by default, so that tests of other behavior count only the traffic they cause. */
    private val features: List<String> = emptyList(),
    /** The app heap the runtime sizes itself for, as on a device; null for the defaults. */
    private val heap: Long? = null,
    /** Zero, so that a background pass ends as soon as a transfer has to wait. */
    private val quietRounds: Int = 0,
    private val resumeRounds: Int = quietRounds,
    /** A build with group chats on. Applies to runtimes created after it is set. */
    var groups: Boolean = false,
    private val reactions: Boolean = false,
    private val groupFiles: Boolean = false,
) : AutoCloseable {
    val party = TestParty()
    val identity get() = party.identity
    val chat: ChatStore get() = party.chatStore
    private val client = network.links.Client()
    val endpoint = client.endpoint
    var now = System.currentTimeMillis()
    private val clockAnchor = us.voidpoint.arqs.chat.runtime.groups.MemoryClockAnchorStore()
    /** How far the wall clock was moved without any time passing. */
    var wallJump = 0L
    val scheduler = FakeScheduler()
    val sink = FakeSink()
    private val marks = object : NotificationMarks { override var lastOrder = 0L }
    private val retries = object : RetryLedger {
        val entries = HashMap<String, Deferral>()
        override fun get(key: String) = entries[key]
        override fun put(key: String, value: Deferral) { entries[key] = value }
        override fun remove(key: String) { entries -= key }
        override fun keys() = entries.keys.toSet()
    }
    private val pictures: File = Files.createTempDirectory("rt-pictures").toFile()

    val submitted = mutableListOf<CarrierPacket>()
    var submitFailure: TransportFailure? = null
    /** Acknowledgements are lost, as when the process dies between storing and acknowledging. */
    var loseAcks = false
    /** Runs while a submission is in flight, after the relay took the packet. */
    var whileSubmitting: (() -> Unit)? = null
    /** Bytes this installation still has for files. */
    var space = Long.MAX_VALUE
    /** Small packets, so that small test files need several. */
    val limitStore = MemoryLimitStore().apply { save(us.voidpoint.arqs.chat.core.limits.LimitValues(262_144, 600)) }
    /** Large packets are taken as known to be accepted, unless a test says otherwise. */
    val packetChecks = us.voidpoint.arqs.chat.core.limits.MemoryPacketCheckStore()
        .apply { check = us.voidpoint.arqs.chat.core.limits.PacketCheck(takenBytes = Long.MAX_VALUE) }
    val downloads = us.voidpoint.arqs.chat.runtime.platform.MemoryDownloadStore()
    var metered = false
    var listFailure: TransportFailure? = null
    var redeemFailure: TransportFailure? = null
    var redeemRetryAfter: Long? = null
    /** The next failure hides a redemption that worked. */
    var redeemCommits = false
    var redeems = 0
    var polls = 0
    var concurrentPolls = 0
    var maxConcurrentPolls = 0
    var pollGate: CompletableDeferred<Unit>? = null
    /** Holds link listings, which only upkeep asks for. */
    var listGate: CompletableDeferred<Unit>? = null

    val transport: TransportPort = object : TransportPort by client {
        override suspend fun submit(packet: CarrierPacket): TransportResult<SubmissionReceipt> {
            submitted += packet
            submitFailure?.let { return TransportResult.Failed(it) }
            if (packet.base64Body.length > network.maxPacketBytes) return TransportResult.Failed(TransportFailure.Oversize)
            if (network.needsLink && network.links.links.none { setOf(it.from, it.to) == setOf(packet.from, packet.to) }) {
                return TransportResult.Failed(TransportFailure.Unauthorized)
            }
            val inbox = synchronized(network) { network.inboxes.getOrPut(packet.to) { mutableListOf() } }
            synchronized(network) { inbox += Delivery(UUID.randomUUID(), packet) }
            whileSubmitting?.invoke()
            return TransportResult.Ok(
                SubmissionReceipt(Submission.Accepted, Instant.ofEpochMilli(now + packet.ttlSeconds!! * 1000L)),
            )
        }

        override suspend fun listLinks(): TransportResult<List<RouteLink>> {
            listGate?.await()
            return listFailure?.let { TransportResult.Failed(it) } ?: client.listLinks()
        }

        override suspend fun redeemLink(code: String, endpoint: UUID): TransportResult<RouteLink> {
            redeems++
            redeemFailure?.let {
                if (redeemCommits) client.redeemLink(code, endpoint)
                redeemFailure = it.takeUnless { redeemCommits }
                return TransportResult.Failed(it, redeemRetryAfter)
            }
            return client.redeemLink(code, endpoint)
        }

        override suspend fun poll(waitSeconds: Int, limit: Int): TransportResult<List<Delivery>> {
            polls++
            maxConcurrentPolls = maxOf(maxConcurrentPolls, ++concurrentPolls)
            try {
                pollGate?.await()
                return TransportResult.Ok(synchronized(network) { network.inboxes[endpoint]?.take(limit).orEmpty() })
            } finally {
                concurrentPolls--
            }
        }

        override suspend fun ackReceived(deliveryId: UUID): TransportResult<Unit> {
            if (loseAcks) return TransportResult.Failed(TransportFailure.Temporary)
            synchronized(network) { network.inboxes[endpoint]?.removeAll { it.id == deliveryId } }
            return TransportResult.Ok(Unit)
        }
    }

    var runtime: ChatRuntime

    init {
        chat.inTransaction {
            chat.installationDao().insertInstallation(
                InstallationEntity(
                    1, IdentityStatus.Available, EnrollmentStatus.Active, null, null, 1, Appearance.System, null,
                    true, true, 1, 1,
                ),
            )
            chat.transportDao().insertServer(
                ServerEntity(
                    1, TEST_ORIGIN, ServerEnrollmentMode.Public, ServerState.Active, "cred", endpoint.toString(),
                    endpoint.toString(), "active", 1, 1, null,
                ),
            )
        }
        runtime = newRuntime()
    }

    fun newRuntimeWithoutCredential() = newRuntime { null }

    private fun newRuntime(credentials: (String) -> String? = { "key" }) = ChatRuntime(
        RuntimeDependencies(
            chat = chat, e2ee = party.e2ee, keyProtector = party.protector, sessionKeyProtector = party.protector, credentials = credentials,
            notifications = sink, notificationMarks = marks, retries = retries, scheduler = scheduler, picturesDirectory = pictures, storageSpace = { space }, features = features, groups = groups, reactions = reactions, groupFiles = groupFiles, limitStore = limitStore, downloads = downloads, metered = { metered },
            limits = Limits(user = limitStore::load, checks = packetChecks, clock = { now }).also { limits = it },
            transports = { transport }, clock = { now + wallJump }, elapsed = { now }, clockAnchor = clockAnchor, pairingClock = party.clock, io = Dispatchers.Default,
            timing = RuntimeTiming(pollFloorMs = 10, pollBackoffMaxMs = 50, drainFloorMs = 10, backgroundQuietRounds = quietRounds, resumeQuietRounds = resumeRounds),
            fileLimits = FileLimits(
                { limits.current().packetBytes },
                heap?.let(FileLimits::memoryPayload) ?: FileLimits.DEFAULT_MEMORY_PAYLOAD,
            ),
            sendLimits = FileLimits(
                { limits.sendingBytes() },
                heap?.let(FileLimits::memoryPayload) ?: FileLimits.DEFAULT_MEMORY_PAYLOAD,
            ),
            responseCapBytes = heap?.let(FileLimits::responseCap) ?: FileLimits.DEFAULT_RESPONSE_CAP,
        ),
    )

    lateinit var limits: Limits

    /** Process death: reopened database, new engine and runtime over the same durable state. */
    fun restart() {
        party.restart()
        runtime = newRuntime()
    }

    fun contactId(peer: Node) = UUID.nameUUIDFromBytes("contact-${peer.identity}".toByteArray()).toString()
    fun conversationId(peer: Node): UUID = UUID.nameUUIDFromBytes((identity + peer.identity).toByteArray())
    fun history(peer: Node) = chat.messageDao().history(conversationId(peer).toString())
    fun outbox(peer: Node) = chat.outboxDao().outboxFor(peer.identity, "Message")
    fun attempts(peer: Node) = outbox(peer).flatMap { chat.outboxDao().attempts(it.id) }

    /** What contact publication (PAIR-R3 / WIREUP) will write. */
    fun publish(peer: Node, relationship: RelationshipId) {
        val conversation = conversationId(peer).toString()
        chat.inTransaction {
            chat.installationDao().insertContact(
                ContactEntity(
                    id = contactId(peer), identityId = peer.identity, activeIdentityId = peer.identity,
                    relationshipId = relationship.toHex(), conversationId = conversation, peerName = "Peer name",
                    sharedNameRevision = 0, nickname = null, avatarRef = null, trust = Trust.Verified,
                    blocked = false, muted = false, pairingState = PairingState.Paired, createdAtMs = 1,
                    updatedAtMs = 1, retiredAtMs = null,
                ),
            )
            chat.installationDao().insertConversation(
                ConversationEntity(conversation, contactId(peer), null, null, 0, false, null, 1),
            )
        }
    }

    fun route(peer: Node, linkId: UUID = UUID.randomUUID(), contact: String = contactId(peer)) {
        network.links.links += RouteLink(linkId, endpoint, peer.endpoint, true)
        chat.transportDao().insertRoute(
            RouteEntity(
                id = "route-${peer.identity}", linkId = linkId.toString(), contactId = contact, serverId = 1,
                localEndpoint = endpoint.toString(), remoteEndpoint = peer.endpoint.toString(),
                status = RouteState.Active, generation = 0, activeKey = contact, createdAtMs = 1,
                updatedAtMs = 1, retiredAtMs = null,
            ),
        )
    }

    fun send(peer: Node, text: String): UUID {
        val id = UUID.randomUUID()
        val admitted = runtime.outbound.send(SendText(requestId = id, conversation = ConversationId(conversationId(peer)), text = text, replyTo = null))
        check(admitted is Admission.Accepted<MessageId>) { "not admitted: $admitted" }
        return id
    }

    val filesDirectory get() = File(pictures, "files")
    fun storedFiles() = filesDirectory.listFiles()?.toList().orEmpty()

    /** Queues a file as the engine does, without its local record. */
    fun sendFile(peer: Node, content: ByteArray, name: String = "data.bin", id: UUID = UUID.randomUUID()): UUID {
        val frame = FileFrame.encode(
            SingleFile(id, name, "application/octet-stream", Instant.ofEpochMilli(now), content),
        )
        val admitted = runtime.outbound.sendFile(conversationId(peer), id, name, frame)
        check(admitted is Admission.Accepted<MessageId>) { "not admitted: $admitted" }
        return id
    }

    override fun close() {
        party.close()
        pictures.deleteRecursively()
    }
}

/** E2EE pairing through the engines; returns the relationship ID both sides share. */
internal fun respond(initiator: Node, responder: Node): Pair<RelationshipId, String> {
    val created = initiator.party.e2ee.createInvitation()
    val invitation = responder.party.e2ee.inspectArtifact(created.text()) as InspectedInvitation
    val accepted = responder.party.e2ee.acceptInvitation(invitation, PairingApproval.of(invitation.peerIdentityId))
    return accepted.relationshipId to accepted.responseText()
}

internal fun complete(initiator: Node, response: String) {
    val inspected = initiator.party.e2ee.inspectArtifact(response) as InspectedResponse
    initiator.party.e2ee.completePairing(inspected, PairingApproval.of(inspected.peerIdentityId))
}

/** Two paired, published and routed nodes. */
internal fun connect(first: Node, second: Node) {
    val (relationship, response) = respond(first, second)
    complete(first, response)
    first.publish(second, relationship)
    second.publish(first, relationship)
    val link = UUID.randomUUID()
    first.route(second, link)
    // One relay link, one route row on each side.
    second.route(first, link)
}
