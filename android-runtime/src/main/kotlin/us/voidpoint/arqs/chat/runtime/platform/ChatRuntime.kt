package us.voidpoint.arqs.chat.runtime.platform

import us.voidpoint.arqs.chat.core.inbound.RetainReason
import us.voidpoint.arqs.chat.core.inbound.InboundDisposition
import us.voidpoint.arqs.chat.core.limits.Limits
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ChatError
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.NextAction
import us.voidpoint.arqs.chat.runtime.storage.Trust
import us.voidpoint.arqs.chat.runtime.lifecycle.prepareSharedAvatar
import us.voidpoint.arqs.chat.runtime.lifecycle.SHARED_AVATAR_MAX_BYTES
import us.voidpoint.arqs.chat.runtime.engine.acceptsAvatar
import us.voidpoint.arqs.chat.files.FileFrame
import us.voidpoint.arqs.chat.files.AvatarFrame
import java.io.File
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import us.voidpoint.arqs.chat.runtime.files.ChunkedTransfers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.voidpoint.arqs.chat.core.inbound.InboundDispatcher
import us.voidpoint.arqs.chat.core.inbound.InboundLimits
import us.voidpoint.arqs.chat.core.ports.CHAT_FEATURES
import us.voidpoint.arqs.chat.core.ports.GROUP_FILE_FEATURE
import us.voidpoint.arqs.chat.core.ports.REACTION_FEATURE
import us.voidpoint.arqs.chat.core.ports.GROUP_FEATURE
import us.voidpoint.arqs.chat.runtime.groups.ClockAnchorStore
import us.voidpoint.arqs.chat.runtime.groups.ClockGuard
import us.voidpoint.arqs.chat.runtime.groups.GroupCoordinator
import us.voidpoint.arqs.chat.runtime.groups.MemoryClockAnchorStore
import us.voidpoint.arqs.chat.files.FileLimits
import us.voidpoint.arqs.chat.runtime.files.LocalFiles
import us.voidpoint.arqs.chat.runtime.files.StorageSpace
import us.voidpoint.arqs.chat.core.inbound.PollReport
import us.voidpoint.arqs.chat.core.lifecycle.CleanupJob
import us.voidpoint.arqs.chat.core.lifecycle.CleanupKind
import us.voidpoint.arqs.chat.core.lifecycle.LifecycleEngine
import us.voidpoint.arqs.chat.core.outbound.OutboundEngine
import us.voidpoint.arqs.chat.core.ports.TransportResult
import us.voidpoint.arqs.chat.core.wire.createChatCodec
import us.voidpoint.arqs.chat.runtime.acceptance.DeferredStatus
import us.voidpoint.arqs.chat.runtime.acceptance.InboundAcceptor
import us.voidpoint.arqs.chat.runtime.lifecycle.E2eeTrustRevoker
import us.voidpoint.arqs.chat.runtime.lifecycle.LocalPictures
import us.voidpoint.arqs.chat.runtime.reactions.Reactions
import us.voidpoint.arqs.chat.runtime.lifecycle.PairingRouteSessions
import us.voidpoint.arqs.chat.runtime.lifecycle.RoomLifecycleStore
import us.voidpoint.arqs.chat.runtime.outbound.E2eeOutboundSealer
import us.voidpoint.arqs.chat.runtime.outbound.RoomOutboundStore
import us.voidpoint.arqs.chat.runtime.pairing.PairingClock
import us.voidpoint.arqs.chat.runtime.links.LinkAccount
import us.voidpoint.arqs.chat.runtime.links.LinkFixer
import us.voidpoint.arqs.chat.runtime.pairing.CODE_SKEW_SECONDS
import us.voidpoint.arqs.chat.runtime.pairing.PairingCoordinator
import us.voidpoint.arqs.chat.runtime.pairing.PairingResult
import us.voidpoint.arqs.chat.runtime.pairing.PairingRouteCoordinator
import us.voidpoint.arqs.chat.runtime.pairing.PublicationRecovery
import us.voidpoint.arqs.chat.runtime.pairing.SystemPairingClock
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.Evidence
import us.voidpoint.arqs.chat.runtime.storage.IdentityStatus
import us.voidpoint.arqs.chat.runtime.storage.OutboxState
import us.voidpoint.arqs.chat.runtime.storage.RouteState
import us.voidpoint.arqs.chat.runtime.storage.ServerState
import us.voidpoint.arqs.e2ee.store.KeyProtector

/** Delays and bounds of the runtime. Retry timing of messages belongs to the outbound policy. */
data class RuntimeTiming(
    /** Long-poll wait while in the foreground. */
    val pollWaitSeconds: Int = 25,
    /** Least pause after a poll that acknowledged nothing. */
    val pollFloorMs: Long = 1_000,
    val pollBackoffMaxMs: Long = 60_000,
    /** How often a foreground runtime runs cleanup, route checks and publication follow-ups. */
    val maintenanceIntervalMs: Long = 60_000,
    val drainFloorMs: Long = 1_000,
    /** Least delay of a background job for due work. */
    val jobFloorMs: Long = 30_000,
    val backgroundPollRounds: Int = 16,
    /** Pauses between automatic route or pairing-cleanup attempts of one session; the last repeats. */
    val retryDelaysMs: List<Long> = listOf(30_000, 120_000, 600_000, 3_600_000, 21_600_000),
    /** How long a link must stay missing from listings before sending over its route pauses. */
    val linkConfirmMs: Long = 60_000,
    /** How many waits in a row with nothing arriving a background job sits out during a transfer. */
    val backgroundQuietRounds: Int = 120,
    /** The same while a download that waited for Wi-Fi is starting again. */
    val resumeQuietRounds: Int = 600,
)

class RuntimeDependencies(
    val chat: ChatStore,
    val e2ee: ChatE2ee,
    val keyProtector: KeyProtector,
    /** Wraps pairing-session rows; production must pass the app-owned session key protector. */
    val sessionKeyProtector: KeyProtector,
    val credentials: CredentialSource,
    val notifications: NotificationSink,
    val notificationMarks: NotificationMarks,
    val retries: RetryLedger,
    val scheduler: WorkScheduler,
    /** Must be excluded from backup and device transfer; use `Context.noBackupFilesDir`. */
    val picturesDirectory: File,
    val transports: TransportFactory = TransportFactory.Arqs,
    val clock: () -> Long = System::currentTimeMillis,
    val pairingClock: PairingClock = SystemPairingClock(),
    val io: CoroutineDispatcher = Dispatchers.IO,
    val timing: RuntimeTiming = RuntimeTiming(),
    /** Excluded from backup, like [picturesDirectory]. */
    val filesDirectory: File = File(picturesDirectory, "files"),
    val storageSpace: StorageSpace = StorageSpace.Volume,
    val limitStore: LimitStore = MemoryLimitStore(),
    val downloads: DownloadStore = MemoryDownloadStore(),
    /** Whether the network in use counts as mobile data, by Android's own metered setting. */
    val metered: () -> Boolean = { false },
    val limits: Limits = Limits(user = limitStore::load),
    val fileLimits: FileLimits = FileLimits({ limits.current().packetBytes }),
    /** As [fileLimits], for what is sent: only sizes the server is known to take. */
    val sendLimits: FileLimits = FileLimits(limits::sendingBytes),
    /** What one inbox response may take. */
    val responseCapBytes: Long = FileLimits.DEFAULT_RESPONSE_CAP,
    /** What this build advertises to contacts; see [CHAT_FEATURES]. */
    val features: List<String> = CHAT_FEATURES,
    /**
     * Group chats, and the "group1" feature that goes with them. Off in ordinary builds until the
     * integrated feature has been reviewed.
     */
    val groups: Boolean = false,
    /** Reactions to messages, and the [REACTION_FEATURE] that goes with them. */
    val reactions: Boolean = false,
    /** Files in groups, and the [GROUP_FILE_FEATURE] that goes with them. Nothing without [groups]. */
    val groupFiles: Boolean = false,
    /** Time the device has been running, for [ClockGuard]. By default it follows [clock]. */
    val elapsed: () -> Long = clock,
    val bootCount: () -> Int = { 0 },
    val clockAnchor: ClockAnchorStore = MemoryClockAnchorStore(),
) {
    val advertised: List<String> = features + listOfNotNull(
        GROUP_FEATURE.takeIf { groups }, REACTION_FEATURE.takeIf { reactions },
        GROUP_FILE_FEATURE.takeIf { groups && groupFiles },
    )
}

private const val ROUTE_KEY = "route:"
private const val CLEANUP_KEY = "cleanup:"
private const val MISSING_KEY = "missing:"
private const val SERVER_HINT_KEY = "server-hint:"

/** What one maintenance pass did. It holds no identifiers or content. */
data class MaintenanceReport(
    /** False while committed disables still have pending routes to give up. */
    val routeRetriesAllowed: Boolean,
    val routesEstablished: Int,
    val linksPaused: Int,
    val deferredAccepted: Int,
    /** Approved identities that could not be published, and session rows that cannot be read. */
    val publicationProblems: Int,
    /** Steps that threw and will be repeated by a later pass. */
    val failedSteps: Int,
)

/**
 * The headless composition of the accepted engines. Construct exactly one per process and database.
 *
 * It owns the single poll consumer, the outbound drain, lifecycle recovery and cleanup, deferred
 * reprocessing and notifications. Foreground use is [start]/[stop]; background use is [sync]. All
 * state that must survive process death is in the database, so a new instance resumes from it
 * without resetting retry budgets. Call [onLocalChange] after a user action and [onPublished] after
 * publishing a contact or route. Nothing here logs.
 */
class ChatRuntime(private val deps: RuntimeDependencies) {
    private companion object {
        const val TRANSFER_RETRY_MS = 5_000L
    }

    private val chat = deps.chat
    private val timing = deps.timing
    private val transports = TransportCache(deps.credentials, deps.transports)
    @Volatile private var cachedIdentity: String? = null
    private val lifecycleStore = RoomLifecycleStore(chat)
    private var cached: Binding? = null

    private val polling = Mutex()
    private val maintaining = Mutex()
    private val controlling = Mutex()
    private var foreground: Job? = null
    private val workWake = Channel<Unit>(Channel.CONFLATED)
    private val fixWake = Channel<Unit>(Channel.CONFLATED)
    private val pollWake = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var maintenanceRequested = true

    /** The latest recovery of approved identities, with the reason of each failure, for the UI. */
    @Volatile var publication: PublicationRecovery? = null
        private set

    val files = LocalFiles(chat, deps.filesDirectory)

    val health = RuntimeHealth(deps.retries, deps.clock)

    private val engine = OutboundEngine(
        RoomOutboundStore(chat, ::localIdentity, files) { deps.groups },
        ActiveTransport(::binding, health),
        E2eeOutboundSealer(deps.e2ee),
        createChatCodec(),
        deps.clock,
        features = deps.advertised,
        serverLimits = deps.limits::current,
        filesInFlight = FileLimits.IN_FLIGHT_PER_CONTACT,
    )

    /** Files that travel in several packets. */
    val transfers = ChunkedTransfers(
        chat, files, engine, E2eeOutboundSealer(deps.e2ee), ActiveTransport(::binding, health), deps.fileLimits,
        deps.sendLimits, deps.storageSpace, deps.clock, ::localIdentity, deps.limits, deps.downloads, deps.metered,
    )
    /** Group membership; inert while groups are off. */
    private val clockGuard = ClockGuard(deps.clock, deps.elapsed, deps.bootCount, deps.clockAnchor)
    val groupChats = GroupCoordinator(chat, engine, deps.clock, deps.groups, steadyClock = clockGuard::steady, reactions = deps.reactions,
        files = transfers.takeIf { deps.groups && deps.groupFiles })
        .also { if (deps.groups && deps.groupFiles) transfers.groups = it.messages }
    val reactions = Reactions(chat, engine, groupChats.messages, deps.clock, deps.reactions, deps.groups)

    /** The local identity for a user action on a group, or null while it is not usable. */
    fun groupIdentity(): String? = if (ready()) localIdentity() else null

    /** Fix link; see [LinkFixer]. */
    val fixes = LinkFixer(
        chat, E2eeOutboundSealer(deps.e2ee), ::linkAccount, deps.clock,
        wake = {
            fixWake.trySend(Unit)
            if (foreground?.isActive != true) deps.scheduler.scheduleIn(0)
        },
        onActive = { contactId ->
            binding().coordinator.giveUpRoutes(contactId)
            engine.retryNow()
            // Removes the replaced link and takes in what waited for the new one.
            onLocalChange()
        },
    )

    /** Not the observed client: a refused code here says nothing about a pairing's. */
    private fun linkAccount(): LinkAccount? {
        if (!ready()) return null
        val current = binding()
        return LinkAccount(
            current.serverId ?: return null, current.origin, current.endpoint ?: return null, current.transport ?: return null,
            current.coordinator::mayOwn,
        )
    }

    private val transferWake = Channel<Unit>(Channel.CONFLATED)
    private val maintenanceWake = Channel<Unit>(Channel.CONFLATED)

    /**
     * Chats whose inviter has not answered yet. The own name and picture wait: sent now they would be
     * lost with an invitation that never finishes, and the other side warned about it.
     */
    @Volatile private var unanswered: Set<String> = emptySet()

    private fun notYet() = Admission.Rejected(ChatError(ErrorCode.RouteUnavailable, true, NextAction.None))

    private val lifecycleEngine = LifecycleEngine(
        lifecycleStore,
        E2eeTrustRevoker(deps.e2ee),
        PairingRouteSessions(::coordinatorFor),
        { serverId -> chat.transportDao().server(serverId)?.let(transports::transport) },
        engine::abandon,
        { conversation, revision, name ->
            if (conversation.toString() in unanswered) notYet() else engine.queueProfile(conversation, revision, name)
        },
        deps.clock,
    )

    /** The one outbound engine of this database. */
    val outbound: OutboundEngine
        get() = engine.also { ready() }

    val lifecycle: LifecycleEngine
        get() = lifecycleEngine.also { ready() }

    val pictures = LocalPictures(chat, deps.picturesDirectory)

    val notifications by lazy { MessageNotifications(chat, deps.notifications, deps.notificationMarks, groupChats.notices) }

    /** The one pairing coordinator of the current enrollment; do not keep it across enrollment. */
    fun pairing(): PairingCoordinator = binding().coordinator

    /** The user has checked the clock; invitations work again, and ones still pending are retired. */
    fun confirmClock() = deps.e2ee.acknowledgeClockCorrection()

    /** Deferred custody held and losses the user has not acknowledged, or null without enrollment. */
    fun deferredStatus(): DeferredStatus? = binding().acceptor?.deferredStatus()

    fun identityLost(): Boolean = chat.installation()?.identityStatus == IdentityStatus.Lost

    /** A null result of [binding] parts means that enrollment or its credential is unavailable. */
    @Synchronized
    private fun binding(): Binding {
        val server = chat.transportDao().activeServer()
        val origin = server?.origin.orEmpty()
        val usable = server?.takeIf { it.enrollmentState == ServerState.Active }
        val transport = usable?.let(transports::transport)
        if (usable != null && transport == null) {
            health.failed(
                RuntimeHealth.Area.Setup,
                "no server connection could be made: " + (transports.lastFailure ?: "no credential or endpoint"),
            )
        }
        val endpoint = transport?.let { uuid(usable.defaultEndpoint) }
        cached?.let {
            if (it.serverId == server?.id && it.origin == origin && it.endpoint == endpoint &&
                it.transport === transport
            ) return it
        }
        val observed = transport?.let(::ObservedTransport)
        val routes = if (observed != null && endpoint != null) {
            PairingRouteCoordinator(observed, endpoint, origin)
        } else {
            null
        }
        val coordinator = PairingCoordinator(
            chat, deps.e2ee, deps.sessionKeyProtector, deps.pairingClock, origin, routes,
        )
        val acceptor = endpoint?.let {
            InboundAcceptor(
                chat, deps.e2ee, it, nowMs = deps.clock, onPeerTraffic = {
                    // The own name and picture waited for this.
                    if (coordinator.confirmPeer(it)) {
                        maintenanceRequested = true
                        maintenanceWake.trySend(Unit)
                        if (foreground?.isActive != true) deps.scheduler.scheduleIn(0)
                    }
                },
                files = files, storageSpace = deps.storageSpace, limits = deps.fileLimits,
                onFileRefused = { peer, id, reason -> engine.refuseFile(peer, id, reason) },
                pictures = pictures,
                transfers = transfers,
                reactions = reactions,
                groups = groupChats,
                fixes = fixes,
            )
        }
        // A receive side that cannot be built must not stop sending, and must not go unsaid.
        val dispatcher = if (acceptor != null) {
            try {
                InboundDispatcher(
                    transport, PeerEvents(acceptor, deps.e2ee, engine),
                    InboundLimits(
                        maxEnvelopeBytes = deps.fileLimits.maxInboundEnvelopeBytes(),
                        maxBatch = inboxBatch(),
                    ),
                    maxBatch = ::inboxBatch,
                ).also { health.worked(RuntimeHealth.Area.Setup) }
            } catch (e: Exception) {
                health.failed(RuntimeHealth.Area.Setup, e)
                null
            }
        } else {
            null
        }
        return Binding(server?.id, origin, endpoint, transport, acceptor, dispatcher, coordinator, observed)
            .also { cached = it }
    }

    private fun inboxBatch() =
        deps.fileLimits.maxInboxBatch(deps.responseCapBytes, deps.limits.current().inboxBatch)

    /**
     * A retired origin gets no coordinator: a second one over the same sessions would race the
     * first. The current one finishes its session cleanup once the offer's code has expired.
     */
    private fun coordinatorFor(origin: String?): PairingCoordinator? {
        val current = binding()
        return current.coordinator.takeIf { origin == null || origin == current.origin }
    }

    /**
     * True while the identity is usable. Also loads its ID here, outside any app transaction: the
     * engines ask for it inside theirs, where the E2EE engine cannot be loaded.
     */
    private fun ready(): Boolean {
        if (chat.installation()?.identityStatus != IdentityStatus.Available) return false
        try {
            localIdentity()
        } catch (e: Exception) {
            health.failed(RuntimeHealth.Area.Identity, e)
            return false // temporarily unavailable; repeated by the next pass
        }
        health.worked(RuntimeHealth.Area.Identity)
        return true
    }

    private fun localIdentity(): String =
        cachedIdentity ?: deps.e2ee.fingerprintHex().also { cachedIdentity = it }

    // Work

    /** Recovery, cleanup, publication, route checks, deferred reprocessing and notifications. */
    private fun advertiseFeatures() {
        val features = deps.advertised.joinToString(",")
        if (deps.downloads.advertised == features) return
        chat.inTransaction {
            val dao = chat.installationDao()
            dao.installation()?.let {
                dao.updateInstallation(it.copy(displayNameRevision = it.displayNameRevision + 1))
            }
        }
        deps.downloads.advertised = features
    }

    suspend fun maintain(): MaintenanceReport? = withContext(deps.io) {
        maintaining.withLock {
            maintenanceRequested = false
            if (!ready()) return@withLock null
            val current = binding()
            var failed = 0
            suspend fun <T> step(fallback: T, block: suspend () -> T): T = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed++
                health.failed(RuntimeHealth.Area.Maintenance, e)
                fallback
            }
            // Order matters: routes are given up and revoked before any route is retried.
            step(Unit) { lifecycleEngine.recover() }
            step(0) { lifecycleEngine.runCleanup() }
            val allowed = step(false) { pendingRoutesGivenUp() }
            // A new own revision makes the profile, which names the features, go to every contact again.
            step(Unit) { advertiseFeatures() }
            // Approved identities get their contact before routes or deferred input need it.
            val recovery = step(null) { current.coordinator.publishRecovered() }
            recovery?.let { publication = it }
            val problems = recovery?.let { it.failed.size + it.unreadable.size } ?: 0
            val missing = step(0) { detectMissingLinks(current) }
            step(Unit) { retryPairingCleanup(current) }
            val established = if (allowed) step(0) { retryRoutes(current) } else 0
            // A promotion schedules revocation of the link it replaced.
            if (established > 0) step(0) { lifecycleEngine.runCleanup() }
            val deferred = step(0) { current.acceptor?.reprocessDeferred()?.accepted ?: 0 }
            step(Unit) {
                val waiting = current.coordinator.unansweredResponses()
                unanswered = if (waiting.isEmpty()) emptySet() else chat.installationDao().activeContacts()
                    .filter { it.relationshipId in waiting }.mapTo(HashSet()) { it.conversationId }
            }
            step(0) { lifecycleEngine.publishOwnName() }
            step(0) { publishOwnAvatar() }
            // After publication, so a new pairing can complete a waiting group.
            step(Unit) { groupChats.advance(localIdentity()); groupChats.pump(localIdentity()) }
            step(Unit) { reactions.upkeep() }
            step(Unit) { mergeDelivered() }
            step(Unit) { failStaleFiles() }
            step(Unit) { notifications.publish() }
            step(Unit) { pictures.sweep() }
            step(Unit) { files.sweep() }
            step(Unit) { transfers.sweep() }
            step(Unit) { files.sweepKept() }
            if (failed == 0) health.worked(RuntimeHealth.Area.Maintenance)
            MaintenanceReport(allowed, established, missing, deferred, problems, failed)
        }
    }

    /** Runs [block] while no maintenance pass runs, so a user's route attempt cannot race one. */
    suspend fun <T> exclusively(block: suspend () -> T): T = maintaining.withLock { block() }

    /** Clears the user's reported losses; see [deferredStatus]. */
    fun acknowledgeDeferredLosses(through: Long) {
        binding().acceptor?.acknowledgeDeferredLosses(through)
    }

    /** Call after an identity reset: everything cached for the old identity is rebuilt. */
    fun identityChanged() {
        synchronized(this) {
            cachedIdentity = null
            cached = null
        }
    }

    /** Loads the ID of a just replaced identity, before it is recorded as available. */
    fun loadLocalIdentity() {
        localIdentity()
    }

    /**
     * Call after a pairing approval or publication: publishes what is missing, releases deferred
     * input and queues follow-ups.
     */
    suspend fun onPublished() {
        maintain()
        onLocalChange()
    }

    /**
     * Call after a send, retry, lifecycle action or setting change. Does not block on work, and
     * may be called from the main thread.
     */
    fun onLocalChange() {
        transferWake.trySend(Unit)
        // Registered here and in [start], so catch-up exists even if no pass ever finishes.
        deps.scheduler.ensurePeriodic()
        maintenanceRequested = true
        maintenanceWake.trySend(Unit)
        workWake.trySend(Unit)
        pollWake.trySend(Unit)
        if (foreground?.isActive != true) deps.scheduler.scheduleIn(0)
    }

    /**
     * The device's network changed, a VPN included. Old connections are dropped, waits caused by
     * the old network end, and transfers ask again for what they lack. Blocking.
     */
    fun networkChanged() {
        seenMetered = deps.metered()
        answerWanted = true
        transports.reconnect()
        if (ready()) {
            engine.retryNow()
            transfers.networkChanged()
        }
        onLocalChange()
    }

    @Volatile private var answerWanted = false
    @Volatile private var seenMetered = deps.metered()

    /**
     * A local check, sending nothing, for a change to Wi-Fi that Android's callbacks did not report.
     * True once, when something waits for Wi-Fi and the network has stopped being mobile data since
     * it was last looked at.
     */
    fun missedWifi(): Boolean {
        val mobile = deps.metered()
        val was = seenMetered
        seenMetered = mobile
        return was && !mobile && wantsWifi()
    }

    /** Submits what is due. Without a usable enrollment nothing is attempted or counted. */
    suspend fun drain() = withContext(deps.io) {
        if (ready() && binding().transport != null) {
            isolated(RuntimeHealth.Area.Sending) { groupChats.pump(localIdentity()) }
            engine.drain()
            while (true) transfers.packetRefused(engine.refusedForSize.poll() ?: break)
        }
    }

    /**
     * One poll by the single poll owner. Null when nothing can be polled, or when another poll is
     * already running.
     */
    suspend fun receive(waitSeconds: Int): PollReport? = withContext(deps.io) {
        if (!polling.tryLock()) return@withContext null
        val report = try {
            // After a change of network or a lost server, an answer is wanted now, not after a long wait.
            val wait = if (answerWanted || health.unreached) 0 else waitSeconds
            if (!ready()) null else binding().dispatcher?.pollOnce(wait)
        } finally {
            polling.unlock()
        }
        if (report != null && report !is PollReport.Processed) transfers.linkFailed()
        if (report is PollReport.Processed) answerWanted = false
        if (report is PollReport.Processed) {
            if (report.deliveries.isEmpty()) {
                transfers.inboxEmpty()
                fixes.inboxEmpty()
            }
            // What was not taken comes again and hides what waits behind it.
            else if (report.deliveries.none { it.disposition is InboundDisposition.Retain }) transfers.inboxRead()
        }
        when (report) {
            is PollReport.PollFailed -> if (report.failure.unanswered && !report.stuck) {
                health.checkUnanswered("the server check failed: ${report.failure.name}")
            } else health.failed(
                RuntimeHealth.Area.Receiving,
                if (report.stuck) "the inbox is stuck: the server's next packet cannot be read"
                else "the server check failed: ${report.failure.name}",
            )
            is PollReport.Processed -> {
                val kept = report.deliveries.mapNotNull { it.disposition as? InboundDisposition.Retain }
                when {
                    kept.any { it.reason == RetainReason.Transient || it.reason == RetainReason.CustodyUnavailable } ->
                        health.failed(RuntimeHealth.Area.Receiving, "a received packet could not be stored yet")
                    // Nothing moved: what waits behind these cannot be seen, so this is not a success.
                    kept.isNotEmpty() && kept.size == report.deliveries.size -> health.failed(
                        RuntimeHealth.Area.Receiving, "the inbox is stuck: ${kept.size} packets cannot be processed yet",
                    )
                    else -> health.received()
                }
            }
            else -> {}
        }
        when {
            report == PollReport.IdentityLost -> deps.scheduler.cancel()
            report is PollReport.Processed && report.deliveries.any { it.acknowledged } -> {
                mergeDelivered()
                notifications.publish()
                workWake.trySend(Unit)
                transferWake.trySend(Unit)
            }
        }
        report
    }

    /** One bounded background pass, then the next one is scheduled. */
    suspend fun sync() = withContext(deps.io) {
        // What is already queued never waits for upkeep or file work.
        isolated(RuntimeHealth.Area.Sending) { drain() }
        maintain()
        isolated { fixes.step() }
        var seen = 0
        for (round in 0 until timing.backgroundPollRounds) {
            val report = receive(0) as? PollReport.Processed ?: break
            val more = report.deliveries.any { it.acknowledged } || report.deliveries.size > seen
            seen = report.deliveries.size
            if (!more) break
        }
        isolated { fixes.step() }
        drain()
        // A running transfer goes on for as long as the system lets the job run, which it limits.
        var quiet = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val wait = pumpTransfers() ?: break
            // What a send that waited for Wi-Fi has to say leaves in this run too.
            if (transfers.resumingOnWifi()) drain()
            if (wait > 0) {
                // A download that waited for Wi-Fi looks stale until its first piece is back, and the
                // other device may take a while to be woken.
                val resuming = transfers.resumingOnWifi()
                val patience = if (resuming) timing.resumeQuietRounds else timing.backgroundQuietRounds
                if (quiet >= patience || !resuming && !transfers.activity().running) break
                delay(wait)
            }
            val report = receive(0) as? PollReport.Processed
            quiet = when {
                report?.deliveries?.any { it.acknowledged } == true -> 0
                wait > 0 -> quiet + 1
                else -> quiet
            }
        }
        schedule()
    }

    /** One transfer step; see [ChunkedTransfers.pump]. */
    suspend fun pumpTransfers(): Long? = withContext(deps.io) {
        if (!ready()) return@withContext null
        transfers.pump().also {
            val wanted = transfers.wantsWifi()
            if (wanted != wifiAsked) {
                wifiAsked = wanted
                deps.scheduler.awaitWifi(wanted)
            }
        }
    }

    @Volatile private var wifiAsked = false

    /** Whether a download is unfinished that may not go on over mobile data. */
    fun wantsWifi(): Boolean = ready() && transfers.wantsWifi()

    /** Whether such a download could be going on now. */
    fun wifiDownloadDelayed(): Boolean = ready() && transfers.resumingOnWifi()

    private suspend fun CoroutineScope.transferLoop() {
        while (isActive) {
            var wait: Long? = TRANSFER_RETRY_MS
            isolated(RuntimeHealth.Area.Files) { wait = pumpTransfers() }
            val pause = wait ?: timing.maintenanceIntervalMs
            if (pause <= 0) yield() else withTimeoutOrNull(pause) { transferWake.receive() }
        }
    }

    /** Registers the periodic job and a job for the earliest persisted deadline. */
    suspend fun schedule() = withContext(deps.io) {
        if (identityLost() || chat.transportDao().activeServer() == null &&
            lifecycleStore.transaction { lifecycleStore.jobs() }.isEmpty()
        ) {
            deps.scheduler.cancel()
            return@withContext
        }
        deps.scheduler.ensurePeriodic()
        // Nothing can run without the identity, so due work must not keep waking the process.
        if (!ready()) return@withContext
        deps.scheduler.awaitWifi(transfers.wantsWifi())
        val due = listOfNotNull(nextDueMs(), fixes.nextDueMs()).minOrNull() ?: return@withContext
        deps.scheduler.scheduleIn(maxOf(timing.jobFloorMs, due - deps.clock()))
    }

    /** Whether a message is waiting to leave this device. */
    fun somethingWaits(): Boolean = chat.outboxDao().runnable(Long.MAX_VALUE, 1).isNotEmpty()

    /** The earliest persisted deadline of outbound or cleanup work, or null. Past means now. */
    private fun nextDueMs(): Long? {
        val now = deps.clock()
        val outbox = chat.outboxDao()
        val due = mutableListOf<Long>()
        // Without a client nothing can be submitted, so it must not keep waking the process.
        if (binding().transport != null) {
            outbox.runnable(Long.MAX_VALUE, 1).firstOrNull()?.let { due += it.nextAttemptAtMs ?: now }
            outbox.pendingReceipts(Long.MAX_VALUE, 1).firstOrNull()?.let { due += it.nextAttemptAtMs ?: now }
        }
        groupChats.nextDeadlineMs(localIdentity())?.let { due += it }
        lifecycleStore.transaction { lifecycleStore.jobs() }
            .filter { it.nextAttemptAtMs != CleanupJob.PARKED }
            .forEach { due += it.nextAttemptAtMs ?: now }
        return due.minOrNull()
    }

    /** Whether this app, with its own key and setup, can use the server now. Changes nothing. */
    suspend fun checkConnection(): Pair<Boolean, String> = withContext(deps.io) {
        if (!ready()) return@withContext false to "This device's identity or enrollment is not ready."
        try {
            val current = binding()
            val transport = current.transport
                ?: return@withContext false to (health.current()?.reason ?: "The app has no server connection.")
            if (current.dispatcher == null) {
                return@withContext false to "Receiving could not be set up: " + health.current()?.reason
            }
            when (val result = transport.listLinks()) {
                is TransportResult.Ok -> true to "The server accepted this app's own key."
                is TransportResult.Failed -> false to "The server request failed: " + result.kind.name
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            health.failed(RuntimeHealth.Area.Setup, e)
            false to "Setup failed: " + health.current()?.reason
        }
    }

    // Foreground

    /** Starts foreground long polling, draining and maintenance. Repeated calls are ignored. */
    suspend fun start() = controlling.withLock {
        if (foreground?.isActive == true) return@withLock
        maintenanceRequested = true
        withContext(deps.io) { if (!identityLost()) deps.scheduler.ensurePeriodic() }
        val job = SupervisorJob()
        val scope = CoroutineScope(job + deps.io)
        scope.launch { workLoop() }
        scope.launch { maintenanceLoop() }
        scope.launch { pollLoop() }
        scope.launch { transferLoop() }
        scope.launch { fixLoop() }
        foreground = job
    }

    /** Cancels foreground work and waits for it. Persisted work is handed to the scheduler. */
    suspend fun stop() = controlling.withLock {
        val job = foreground ?: return@withLock
        job.cancelAndJoin()
        foreground = null
        isolated { schedule() }
    }

    /** [stop], then closes every relay client. The instance can still be started again. */
    suspend fun shutdown() {
        stop()
        synchronized(this) {
            cached = null
            transports.close()
        }
    }

    /** Upkeep has its own loop, so that a slow or stuck pass never holds back a message. */
    private suspend fun CoroutineScope.maintenanceLoop() {
        var maintainedAt: Long? = null
        while (isActive) {
            isolated(RuntimeHealth.Area.Maintenance) {
                val last = maintainedAt
                // A clock set backwards must not stall maintenance.
                if (maintenanceRequested || last == null ||
                    deps.clock() - last !in 0 until timing.maintenanceIntervalMs
                ) {
                    maintain()
                    maintainedAt = deps.clock()
                    // It may have queued something.
                    workWake.trySend(Unit)
                }
            }
            withTimeoutOrNull(timing.maintenanceIntervalMs) { maintenanceWake.receive() }
        }
    }

    private suspend fun CoroutineScope.fixLoop() {
        while (isActive) {
            var wait: Long? = TRANSFER_RETRY_MS
            isolated(RuntimeHealth.Area.Maintenance) { wait = fixes.step() }
            withTimeoutOrNull(wait ?: timing.maintenanceIntervalMs) { fixWake.receive() }
        }
    }

    private suspend fun CoroutineScope.workLoop() {
        while (isActive) {
            var wait = timing.maintenanceIntervalMs
            isolated(RuntimeHealth.Area.Sending) {
                drain()
                wait = workWaitMs()
            }
            withTimeoutOrNull(wait) { workWake.receive() }
        }
    }

    /** The pause before the next foreground pass: the maintenance interval unless work is due. */
    internal fun workWaitMs(): Long {
        val interval = timing.maintenanceIntervalMs
        if (!ready()) return interval
        val due = nextDueMs() ?: return interval
        return (due - deps.clock()).coerceIn(timing.drainFloorMs, interval)
    }

    private suspend fun CoroutineScope.pollLoop() {
        var backoff = 0L
        while (isActive) {
            var pause: Long
            var report: PollReport? = null
            var failed = false
            try {
                report = receive(timing.pollWaitSeconds)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                health.failed(RuntimeHealth.Area.Receiving, e)
            }
            ensureActive()
            when {
                report == PollReport.IdentityLost -> return
                report is PollReport.Processed && report.deliveries.any { it.acknowledged } -> {
                    backoff = 0
                    continue
                }
                report is PollReport.Processed && report.deliveries.isEmpty() -> {
                    backoff = 0
                    pause = timing.pollFloorMs
                }
                else -> {
                    // Retained packets come back at once, so they are polled ever more slowly.
                    backoff = (backoff * 2).coerceIn(timing.pollFloorMs, timing.pollBackoffMaxMs)
                    pause = backoff
                }
            }
            val hinted = (report as? PollReport.PollFailed)?.retryAfterSeconds?.coerceIn(0, 31_536_000)
            if (hinted != null) pause = maxOf(pause, hinted * 1_000)
            // A server's hint is not cut short by local changes.
            if (hinted != null && !failed) delay(pause)
            // A local change or a new network starts the backoff afresh.
            else if (withTimeoutOrNull(pause) { pollWake.receive() } != null) backoff = 0
        }
    }

    private suspend fun isolated(area: RuntimeHealth.Area? = null, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Durable state is unchanged or partly advanced; the next pass repeats the work.
            area?.let { health.failed(it, e) }
        }
    }

    // Wiring

    /** True once no committed disable still has pending routes to give up. */
    private fun pendingRoutesGivenUp(): Boolean = lifecycleStore.transaction { lifecycleStore.jobs() }.none {
        !it.routesGivenUp && (
            it.kind == CleanupKind.RouteSessions || it.kind == CleanupKind.PeerSessions ||
                it.kind == CleanupKind.ServerSessions
            )
    }

    /**
     * Pauses current routes of this server whose link stayed missing from two listings at least
     * [RuntimeTiming.linkConfirmMs] apart, and resumes them when the same link is listed again. A
     * failed listing says nothing either way. Returns how many routes were newly paused.
     */
    private suspend fun detectMissingLinks(current: Binding): Int {
        val transport = current.transport ?: return 0
        // Read before listing, so a route published meanwhile is not judged by an older list.
        val routes = chat.installationDao().activeContacts()
            .mapNotNull { chat.transportDao().activeRoute(it.id) }
            .filter {
                (it.status == RouteState.Active || it.status == RouteState.Unavailable) &&
                    it.serverId == current.serverId && it.localEndpoint == current.endpoint.toString()
            }
        if (routes.isEmpty()) return 0
        val listed = (transport.listLinks() as? TransportResult.Ok)?.value ?: return 0
        var paused = 0
        for (route in routes) {
            val key = MISSING_KEY + route.linkId
            val live = listed.any {
                it.id.toString() == route.linkId &&
                    setOf(it.from.toString(), it.to.toString()) == setOf(route.localEndpoint, route.remoteEndpoint)
            }
            if (live) {
                deps.retries.remove(key)
                // Earlier texts still backing off are due again too, so that all go as written.
                if (route.status == RouteState.Unavailable && lifecycleEngine.linkReturned(route.linkId)) {
                    engine.retryNow()
                }
                continue
            }
            if (route.status == RouteState.Unavailable) continue
            val first = deps.retries.get(key)
            if (first == null) {
                deps.retries.put(key, Deferral(1, deps.clock()))
            } else if (deps.clock() - first.timeMs >= timing.linkConfirmMs) {
                if (lifecycleEngine.linkMissing(route.linkId)) paused++
                deps.retries.remove(key)
            }
        }
        return paused
    }

    /** Finishes what cancelled or abandoned pairing sessions of this origin still own. */
    private suspend fun retryPairingCleanup(current: Binding) {
        val observed = current.observed
        if (observed == null) {
            // Without a client only local cleanup happens, such as for an endpoint no longer ours.
            for (session in current.coordinator.recoverPending().cleanupPending) {
                current.coordinator.retryCleanup(session.id)
            }
            return
        }
        val (pending, retired) = current.coordinator.recoverPending().cleanupPending
            .partition { it.origin == current.origin }
        forget(CLEANUP_KEY, pending.map { it.id.value.toString() })
        // Nothing of a retired origin can reach a relay; this only ends it once its code expired.
        for (session in retired) current.coordinator.retryCleanup(session.id)
        for (session in pending) {
            // An offer's cleanup cannot finish before its code expires, so no pause overshoots that.
            val finishable = session.linkOfferExpiresAt?.let { (it + CODE_SKEW_SECONDS + 1) * 1_000 }
            paced(CLEANUP_KEY + session.id.value, current.serverId, observed, finishable) {
                current.coordinator.retryCleanup(session.id) is PairingResult.Ok
            }
        }
    }

    /** Retries routes only for published, unblocked contacts, so a verified route can be recorded. */
    private suspend fun retryRoutes(current: Binding): Int {
        val observed = current.observed ?: return 0
        val coordinator = current.coordinator
        val pending = coordinator.recoverPending().routePending
            .filter { it.origin == current.origin }
        forget(ROUTE_KEY, pending.map { it.id.value.toString() })
        var established = 0
        for (session in pending) {
            val peer = session.expectedPeerIdentityId ?: continue
            val contact = chat.installationDao().contactByActiveIdentity(peer)
            if (contact == null || contact.blocked) continue
            val done = paced(ROUTE_KEY + session.id.value, current.serverId, observed) {
                val result = coordinator.retryPairingRoute(session.id)
                result is PairingResult.Ok && !result.session.needsRoute()
            }
            if (done) established++
        }
        return established
    }

    /**
     * Runs [attempt] when its persisted pause has passed. The pause is recorded before the attempt,
     * so an interrupted one still counts. A server hint pauses every paced attempt at that server, and a refused
     * link code is never redeemed again automatically. True when the attempt ran and succeeded.
     */
    private suspend fun paced(
        key: String,
        serverId: Int?,
        observed: ObservedTransport,
        notLaterThanMs: Long? = null,
        attempt: suspend () -> Boolean,
    ): Boolean {
        val now = deps.clock()
        val hintKey = SERVER_HINT_KEY + serverId
        if ((deps.retries.get(hintKey)?.timeMs ?: 0) > now) return false
        val last = deps.retries.get(key)
        if (last != null && last.timeMs > now) return false
        val attempts = (last?.attempts ?: 0) + 1
        val delays = timing.retryDelaysMs
        val paced = now + delays[minOf(attempts, delays.size) - 1]
        val next = notLaterThanMs?.takeIf { it in now + 1 until paced } ?: paced
        deps.retries.put(key, Deferral(attempts, next))
        observed.reset()
        val done = attempt()
        val hinted = observed.retryAfterSeconds?.coerceIn(0, 31_536_000)?.let { now + it * 1_000 }
        if (hinted != null) deps.retries.put(hintKey, Deferral(0, hinted))
        when {
            done -> deps.retries.remove(key)
            observed.codeRefused -> deps.retries.put(key, Deferral(attempts, Deferral.NEVER))
            hinted != null && hinted > next -> deps.retries.put(key, Deferral(attempts, hinted))
        }
        return done
    }

    /** Drops pacing of sessions that no longer have this work. */
    private fun forget(prefix: String, live: List<String>) {
        val keep = live.mapTo(HashSet()) { prefix + it }
        deps.retries.keys().filter { it.startsWith(prefix) && it !in keep }.forEach(deps.retries::remove)
    }

    /**
     * Finishes outbox items whose delivery the inbound side has recorded. Derived from stored
     * evidence, so it also covers receipts accepted from deferred custody or before a crash.
     */
    private fun mergeDelivered() {
        for (contact in chat.installationDao().activeContacts()) {
            val peer = contact.activeIdentityId ?: continue
            for (item in chat.outboxDao().outboxFor(peer, "Message")) {
                if (item.state == OutboxState.Terminal) continue
                val id = uuid(item.dedupeKey) ?: continue
                val evidence = chat.messageDao().message(peer, localIdentity(), item.dedupeKey)?.evidence ?: continue
                if (evidence == Evidence.PeerAccepted || evidence == Evidence.Read) {
                    engine.onDeliveryReceipt(peer, id, evidence == Evidence.Read)
                }
            }
        }
    }

    /** Fails files whose route or contact can no longer carry them, without waiting for a retry. */
    /** The last encoded own picture, by revision. Only the maintenance pass uses it. */
    private var avatarFrame: Pair<Long, ByteArray>? = null

    /** Queues the own picture for every verified, unblocked contact that takes pictures, once per revision. */
    private suspend fun publishOwnAvatar(): Int {
        val (own, contacts) = chat.inTransaction { chat.installation() to chat.installationDao().activeContacts() }
        if (own == null || !own.shareAvatar || own.avatarRevision == 0L) return 0
        val eligible = contacts.filter { !it.blocked && it.trust == Trust.Verified && it.acceptsAvatar() }
        if (eligible.isEmpty()) return 0
        // Encoded here, outside the send lock and any transaction, and once for each revision.
        val frame = avatarFrame?.takeIf { it.first == own.avatarRevision }?.second ?: run {
            val content = when (val ref = own.avatarRef) {
                null -> ByteArray(0) // removed: tell contacts to drop it
                else -> pictures.file(ref)?.readBytes()?.let { prepareSharedAvatar(it, SHARED_AVATAR_MAX_BYTES, square = true) }
            } ?: return 0
            FileFrame.encodeAvatar(AvatarFrame(own.avatarRevision, content))
                .also { avatarFrame = own.avatarRevision to it }
        }
        var queued = 0
        for (contact in eligible) {
            if (contact.conversationId in unanswered) continue
            val conversation = uuid(contact.conversationId) ?: continue
            if (engine.queueAvatar(conversation, own.avatarRevision) { frame } is Admission.Accepted) queued++
        }
        return queued
    }

    private fun failStaleFiles() {
        for (item in chat.outboxDao().unfinishedFiles()) {
            val peer = item.recipientIdentityId ?: continue
            val id = uuid(item.dedupeKey) ?: continue
            engine.failStaleFile(peer, id)
        }
    }

    private fun uuid(value: String?): UUID? =
        try { value?.let(UUID::fromString) } catch (_: IllegalArgumentException) { null }
}
