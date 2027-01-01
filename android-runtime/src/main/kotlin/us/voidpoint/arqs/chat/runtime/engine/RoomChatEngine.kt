package us.voidpoint.arqs.chat.runtime.engine

import kotlinx.coroutines.flow.flow
import us.voidpoint.arqs.chat.files.transfer.TransferKey
import us.voidpoint.arqs.chat.runtime.platform.RuntimeHealth
import java.io.IOException
import android.database.sqlite.SQLiteException
import kotlinx.coroutines.Job
import us.voidpoint.arqs.chat.core.limits.LimitValues
import us.voidpoint.arqs.chat.contract.IncompletePairing
import us.voidpoint.arqs.chat.contract.GroupView
import us.voidpoint.arqs.chat.contract.LimitSettings
import java.net.URI
import java.time.Instant
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.core.lifecycle.MAX_NAME_BYTES
import us.voidpoint.arqs.chat.files.FileFrame
import us.voidpoint.arqs.chat.files.FileNames
import us.voidpoint.arqs.chat.files.LimitCause
import us.voidpoint.arqs.chat.files.SingleFile
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.FileTransferEntity
import us.voidpoint.arqs.chat.runtime.pairing.LostKeyConsequence
import us.voidpoint.arqs.chat.runtime.pairing.PairingCoordinator
import us.voidpoint.arqs.chat.runtime.pairing.PairingRecovery
import us.voidpoint.arqs.chat.runtime.pairing.PairingResult
import us.voidpoint.arqs.chat.runtime.pairing.PairingSession
import us.voidpoint.arqs.chat.runtime.pairing.PairingSessionUnreadableException
import us.voidpoint.arqs.chat.runtime.pairing.PeerConfirmation
import us.voidpoint.arqs.chat.runtime.pairing.PublicationResult
import us.voidpoint.arqs.chat.runtime.pairing.UnreadableSession
import us.voidpoint.arqs.chat.runtime.platform.ChatRuntime
import us.voidpoint.arqs.chat.runtime.files.TransferActivity
import us.voidpoint.arqs.chat.runtime.files.TransferItem
import us.voidpoint.arqs.chat.core.lifecycle.effectiveLabels
import us.voidpoint.arqs.chat.core.lifecycle.NamedContact
import us.voidpoint.arqs.chat.runtime.platform.RuntimeDependencies
import us.voidpoint.arqs.chat.runtime.storage.Appearance as StoredAppearance
import us.voidpoint.arqs.chat.runtime.storage.Direction as StoredDirection
import us.voidpoint.arqs.chat.runtime.storage.EnrollmentStatus as StoredEnrollment
import us.voidpoint.arqs.chat.runtime.storage.Evidence as StoredEvidence
import us.voidpoint.arqs.chat.runtime.storage.IdentityStatus as StoredIdentity
import us.voidpoint.arqs.chat.runtime.storage.InstallationEntity
import us.voidpoint.arqs.chat.runtime.storage.ReceiptKind
import us.voidpoint.arqs.chat.runtime.storage.ServerEnrollmentMode
import us.voidpoint.arqs.chat.runtime.storage.ServerEntity
import us.voidpoint.arqs.chat.runtime.storage.ServerState
import us.voidpoint.arqs.chat.runtime.transport.ConnectionFault
import us.voidpoint.arqs.chat.runtime.transport.EnrollmentResult
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.e2ee.E2eeException
import us.voidpoint.arqs.e2ee.ErrorCategory

const val DEFAULT_SERVER_ORIGIN = "https://arqs.voidpoint.us"

/** Public enrollment of this installation at an origin. */
fun interface Enroller {
    suspend fun enroll(origin: String): EnrollmentResult
}

/** The largest file handed to the UI as one array; larger ones are streamed. */
private const val MAX_BYTES_IN_MEMORY = 48L * 1024 * 1024

private val SNAPSHOT_TABLES = arrayOf(
    "installation", "contact", "conversation", "message", "file_transfer", "chunk_transfer", "server", "route", "cleanup_task",
    "group_chat", "group_member", "group_outbound", "group_delivery",
)

/** State that is not in the database. */
private data class Local(
        val limitsChanged: Int = 0,
        val reconnecting: Boolean = false,
    val loaded: Boolean = false,
    val fingerprint: String? = null,
    /** Why a stored identity cannot be used right now. */
    val identityProblem: IdentityStatus? = null,
    val enrollmentError: ChatError? = null,
    val serverKeyLost: Boolean = false,
    val awaitingRoute: Set<String> = emptySet(),
    val recovery: PairingRecovery? = null,
    val lost: Int = 0,
    val lossMark: Long = 0,
    val waiting: Int = 0,
    val lostKeys: Set<String> = emptySet(),
    val incomplete: List<IncompletePairing> = emptyList(),
)

/**
 * The production [ChatEngine] over [ChatRuntime] and its database. Construct one per process and
 * call [start] once. Construction does no I/O. Nothing here logs.
 */
private const val SETTLE_MS = 15_000L
private const val FINISH_MS = 180_000L
private const val WIFI_CHECK_MS = 30_000L

/** How often an open chat is read again although nothing was written. */
private const val HISTORY_RECHECK_MS = 60_000L

class RoomChatEngine(
    private val deps: RuntimeDependencies,
    val runtime: ChatRuntime,
    private val credentials: CredentialVault,
    private val enroller: Enroller,
    private val scope: CoroutineScope,
    /** The latest outcome of reaching the server, reported by the transport. */
    private val connection: MutableStateFlow<ConnectionFault?> = MutableStateFlow(null),
) : ChatEngine {
    private val chat = deps.chat
    private val io = deps.io
    private val clock = deps.clock
    private val views = EngineViews(
        chat, { conversation, message -> runtime.outbound.unconfirmed(conversation, message) },
        { relationship, message, size ->
            runtime.transfers.waitsForWifi(TransferKey(relationship, UUID.fromString(message)), size)
        },
        groupIdentity = { if (runtime.groupChats.enabled) runtime.groupIdentity() else null },
        groupUnconfirmed = { local, message -> runtime.groupChats.messages.unconfirmed(local, message) },
        reactions = { if (runtime.reactions.enabled) runtime.groupIdentity() else null },
    )
    private val local = MutableStateFlow(Local())

    private val identityLock = Mutex()
    private val enrolling = Mutex()
    private val foregroundLock = Mutex()
    private val visibleWanted = MutableStateFlow(false)
    private val instantWanted = MutableStateFlow(false)
    private val transferWanted = MutableStateFlow(false)
    private val pairingWanted = MutableStateFlow(false)
    private val finishingState = MutableStateFlow<Long?>(null)

    /**
     * Until when an approved pairing still waits for its last step here, or null without one. Both sides
     * need to be running for it; see [setFinishingPairing].
     */
    val finishingPairing: StateFlow<Long?> = finishingState.asStateFlow()
    private val fixingState = MutableStateFlow<Long?>(null)

    /** The same for a link that is being fixed: while a code is open here or a check is running. */
    val fixingLink: StateFlow<Long?> = fixingState.asStateFlow()

    /** The later of the two. */
    val unfinished: StateFlow<Long?> = combine(finishingState, fixingState) { pairing, link ->
        listOfNotNull(pairing, link).maxOrNull()
    }.stateIn(scope, SharingStarted.Eagerly, null)
    /** Files being copied into app storage before they can be offered. */
    private val preparing = MutableStateFlow(0)
    private val activityState = MutableStateFlow(TransferActivity())

    /** Transfers that need the app to stay running; see [setBackgroundTransfer]. */
    val transferActivity: StateFlow<TransferActivity> = activityState.asStateFlow()

    /** True while one of the app's screens is showing. */
    val onScreen: Boolean get() = visibleWanted.value
    private val snapshotLock = Any()

    private val installationState = MutableStateFlow(
        Installation(IdentityStatus.Uninitialized, EnrollmentStatus.Unconfigured, null, null, null, null),
    )
    private val preferencesState = MutableStateFlow(defaultPreferences())
    private val conversationState = MutableStateFlow<List<ConversationSummary>>(emptyList())
    private val diagnosticsState = MutableStateFlow(Diagnostics(EnrollmentStatus.Unconfigured, null, null))
    private val pendingState = MutableStateFlow<List<SessionId>>(emptyList())
    private val loadedState = MutableStateFlow(false)
    private val confirmedState = MutableStateFlow<List<SessionId>>(emptyList())

    override val installation: StateFlow<Installation> = installationState.asStateFlow()
    override val preferences: StateFlow<Preferences> = preferencesState.asStateFlow()
    override val conversations: StateFlow<List<ConversationSummary>> = conversationState.asStateFlow()
    override val diagnostics: StateFlow<Diagnostics> = diagnosticsState.asStateFlow()
    override val pendingPairings: StateFlow<List<SessionId>> = pendingState.asStateFlow()
    override val confirmedPairings: StateFlow<List<SessionId>> = confirmedState.asStateFlow()
    private val fixState = MutableStateFlow<List<LinkFix>>(emptyList())
    override val linkFixes: StateFlow<List<LinkFix>> = fixState.asStateFlow()
    private val groupState = MutableStateFlow<List<GroupView>>(emptyList())
    override val groups: StateFlow<List<GroupView>> = groupState.asStateFlow()
    override val groupsAvailable: Boolean get() = deps.groups

    /** False until the stored state has been read; [installation] means nothing before that. */
    val loaded: StateFlow<Boolean> = loadedState.asStateFlow()

    fun start() {
        scope.launch {
            isolated { loadIdentity() }
            isolated { refreshPairings() }
            local.update { it.copy(loaded = true) }
            isolated { refresh() }
            isolated { refreshDisclosures() }
            loadedState.value = true
            launch {
                foregroundWanted.collect { wanted -> isolated { applyForeground(wanted) } }
            }
            launch {
                combine(chat.changes("chunk_transfer"), preparing) { _, _ -> }.conflate()
                    .collect { isolated { refreshTransferActivity() } }
            }
            launch {
                combine(chat.changes(*SNAPSHOT_TABLES), local) { _, _ -> }.conflate().collect { isolated { refresh() } }
            }
            launch { connection.collect { isolated { refresh() } } }
            val health = MutableStateFlow(0L)
            runtime.health.onChange = { health.update { it + 1 } }
            launch { health.collect { isolated { refresh() } } }
            launch { chat.changes("pairing_session").conflate().collect { isolated { refreshPairings() } } }
            launch { chat.changes("link_fix").conflate().collect { isolated { refreshFixes() } } }
            launch { chat.changes("quarantine").conflate().collect { isolated { refreshLosses() } } }
            launch { retryEnrollmentWhileUnconnected() }
            launch { lookForMissedWifi() }
            isolated { enrollIfNeeded(explicit = false) }
        }
    }

    private var settling: Job? = null

    /** Bumped when what a transfer waits for changes without anything in the database changing. */
    private val waits = MutableStateFlow(0L)
    private fun waitsChanged() = waits.update { it + 1 }

    /**
     * The default network changed, a VPN included. Errors are not shown while the app reconnects;
     * one that persists appears when [SETTLE_MS] has passed.
     */
    @Synchronized
    fun networkChanged() {
        settling?.cancel()
        local.update { it.copy(reconnecting = true) }
        connection.value = null
        waitsChanged()
        settling = scope.launch {
            isolated { runtime.networkChanged() }
            isolated { enrollIfNeeded(explicit = false) }
            delay(SETTLE_MS)
            local.update { it.copy(reconnecting = false) }
        }
    }

    private suspend fun lookForMissedWifi() {
        while (true) {
            delay(WIFI_CHECK_MS)
            isolated { if (runtime.missedWifi()) networkChanged() }
        }
    }

    /** True while a failure is still expected from the change of network. */
    fun settlingAfterNetworkChange(): Boolean = local.value.reconnecting

    /** A request finished, so the new network works. */
    fun reached() {
        if (local.value.reconnecting) local.update { it.copy(reconnecting = false) }
    }

    /** Setup has no poll loop, so it is repeated here until the server can be talked to. */
    private suspend fun retryEnrollmentWhileUnconnected() {
        combine(foregroundWanted, connection) { wanted, fault -> wanted && fault != null }.distinctUntilChanged().collectLatest { broken ->
            var wait = 5_000L
            while (broken) {
                delay(wait)
                isolated { enrollIfNeeded(explicit = false) }
                wait = (wait * 2).coerceAtMost(60_000L)
            }
        }
    }

    /** Stops observation and the runtime. The database stays open. */
    suspend fun close() {
        scope.coroutineContext.job.cancel()
        scope.coroutineContext.job.join()
        runtime.shutdown()
    }

    /**
     * Foreground polling and draining while the app is visible; scheduled jobs otherwise. May be
     * called from the main thread; a stop directly followed by a start may be coalesced.
     */
    fun setForeground(active: Boolean) {
        visibleWanted.value = active
    }

    /**
     * Keeps polling while the app is not visible. The caller must hold a foreground service for as
     * long as this is on. May be called from the main thread.
     */
    fun setInstantDelivery(active: Boolean) {
        instantWanted.value = active
    }

    /**
     * Keeps polling and sending while a transfer runs, whatever the delivery setting. The caller
     * must hold a foreground service for as long as this is on.
     */
    fun setBackgroundTransfer(active: Boolean) {
        transferWanted.value = active
    }

    /** Also drops, on the next call, what has been quiet or unanswered too long. */
    /** Where the steps of transfers are written, for Diagnostics. */
    fun noteTransfers(note: (String) -> Unit) {
        runtime.transfers.note = note
    }

    suspend fun refreshTransferActivity(): TransferActivity = withContext(io) {
        val stored = runtime.transfers.activity()
        stored.copy(sending = stored.sending + preparing.value).also { activityState.value = it }
    }

    /** Accepted transfers for notifications, with names only while previews are on. */
    suspend fun transferItems(): List<TransferItem> = withContext(io) {
        val dao = chat.installationDao()
        val labels by lazy {
            effectiveLabels(dao.activeContacts().map { NamedContact(it.id, it.identityId, it.peerName, it.nickname) })
        }
        runtime.transfers.items(chat.installation()?.notificationPreviews == true) { conversation ->
            dao.conversation(conversation)?.let { labels[it.contactId] }
                ?: groupLocal(UUID.fromString(conversation))?.let { local ->
                    runtime.groupChats.views(local).firstOrNull { it.conversation.value.toString() == conversation }?.title
                }
        }
    }

    /**
     * Keeps polling and sending while an approved pairing or a fixed link is being finished, whatever the delivery
     * setting. The caller must hold a foreground service for as long as this is on.
     */
    fun setFinishingPairing(active: Boolean) {
        pairingWanted.value = active
    }

    private val wants = listOf(visibleWanted, instantWanted, transferWanted, pairingWanted)
    private val foregroundWanted = combine(wants) { it.any { on -> on } }

    private fun wantsForeground() = wants.any { it.value }

    private suspend fun applyForeground(active: Boolean) {
        foregroundLock.withLock {
            if (active) runtime.start() else runtime.stop()
        }
        // Not awaited: a slow enrollment must not delay a later stop.
        if (active) scope.launch {
            isolated { loadIdentity() }
            isolated { enrollIfNeeded(explicit = false) }
            isolated { refreshDisclosures() }
        }
    }

    /**
     * The conversation on screen, which is not announced by a notification. Set at once, so that
     * a later call cannot be overtaken by an earlier one.
     */
    fun setVisibleConversation(id: ConversationId?) {
        try {
            runtime.notifications.visibleConversationId = id?.value?.toString()
        } catch (_: Exception) {
            // Only the cancellation of a shown notification can fail here.
        }
    }

    override suspend fun avatar(ref: AvatarRef): ByteArray? = withContext(io) {
        try {
            runtime.pictures.file(ref.value)?.readBytes()
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun avatarSource(ref: AvatarRef): AvatarSource? = withContext(io) {
        try {
            runtime.pictures.source(ref.value)
        } catch (_: Exception) {
            null
        }
    }

    // Observation

    override fun contact(id: ContactId): Flow<Load<ContactView>> = observe(
        combine(chat.changes("contact", "route", "server", "cleanup_task"), awaitingRoute()) { _, peers -> peers },
    ) { views.contact(id, it) }

    override fun history(id: ConversationId, window: HistoryWindow): Flow<Load<MessagePage>> =
        observe(
            combine(
                chat.changes(
                    "message", "message_tombstone", "file_transfer", "chunk_transfer", "group_delivery", "group_member",
                    "route", "reaction",
                ),
                waits,
                // What can be sent again also changes by time alone, when a packet expires at the server.
                flow { while (true) { emit(Unit); delay(HISTORY_RECHECK_MS) } },
            ) { _, _, _ -> },
        ) { Load.Data(views.history(id, window)) }

    override fun search(query: SearchQuery): Flow<Load<SearchPage>> =
        observe(chat.changes("message", "contact")) { Load.Data(views.search(query)) }

    override fun pairing(id: SessionId): Flow<Load<PairingView>> = observe(chat.changes("pairing_session")) {
        val view = try {
            runtime.pairing().view(id)
        } catch (_: PairingSessionUnreadableException) {
            return@observe Load.Failed(ChatError(ErrorCode.StorageUnavailable, true, NextAction.Retry))
        }
        view?.let { Load.Data(it) } ?: Load.Failed(ChatError(ErrorCode.Invalid, false, NextAction.None))
    }

    private fun awaitingRoute() = local.map { it.awaitingRoute }.distinctUntilChanged()

    private fun <S, T> observe(source: Flow<S>, read: (S) -> Load<T>): Flow<Load<T>> =
        source.map(read).distinctUntilChanged()
            .catch { emit(Load.Failed(failure(it))) }
            .flowOn(io)

    // Actions

    override suspend fun send(action: SendText): Admission<MessageId> = guarded {
        identityError()?.let { return@guarded it }
        val group = groupLocal(action.conversation.value)
        val sent = if (group != null) runtime.groupChats.messages.send(group, action) else runtime.outbound.send(action)
        sent.also {
            if (it is Admission.Accepted) runtime.onLocalChange()
        }
    }

    override suspend fun fileAllowance(
        conversation: ConversationId,
        name: String,
        mediaType: String,
    ): Admission<FileAllowance> = guarded {
        identityError()?.let { return@guarded it }
        if (groupLocal(conversation.value) != null) {
            // Whatever its size, a file goes to a group in pieces.
            groupFileRecipient(conversation) ?: return@guarded rejected(ErrorCode.Unsupported)
            val limit = runtime.transfers.plan(wanted = true)?.limit ?: return@guarded rejected(ErrorCode.StorageUnavailable)
            return@guarded Admission.Accepted(FileAllowance(limit.bytes, FileLimitCause.valueOf(limit.cause.name)))
        }
        fileRecipient(conversation) ?: return@guarded rejected(ErrorCode.Unsupported)
        val single = fileLimit(FileNames.sanitize(name), FileNames.mediaType(mediaType))
        // The size the server is hoped to allow; [offerFile] checks it.
        val contact = fileRecipient(conversation)
        val chunked = if (contact?.acceptsTransfers() == true) runtime.transfers.plan(wanted = true)?.limit else null
        val limit = if (chunked != null && chunked.bytes > single.bytes) chunked else single
        Admission.Accepted(FileAllowance(limit.bytes, FileLimitCause.valueOf(limit.cause.name)))
    }

    override suspend fun sendFile(action: SendFile): Admission<MessageId> = guarded {
        preparing.update { it + 1 }
        try {
            offerFile(action)
        } finally {
            // Counted as an offer before it stops being counted as preparing.
            runCatching { activityState.value = runtime.transfers.activity() }
            preparing.update { it - 1 }
        }
    }

    private suspend fun offerFile(action: SendFile): Admission<MessageId> {
        identityError()?.let { return it }
        groupLocal(action.conversation.value)?.let { return offerToGroup(it, action) }
        val contact = fileRecipient(action.conversation) ?: return rejected(ErrorCode.Unsupported)
        val name = FileNames.sanitize(action.name)
        val type = FileNames.mediaType(action.mediaType)
        val length = action.source?.length() ?: action.bytes.size.toLong()
        if (length > fileLimit(name, type).bytes && contact.acceptsTransfers()) {
            runtime.transfers.checkPacketSize(action.conversation.value, length)
        }
        val limit = fileLimit(name, type)
        if (action.source != null && length > limit.bytes && contact.acceptsTransfers()) {
            return sendChunked(action, name, type)
        }
        // A file given by its source that fits one packet goes the ordinary way.
        val bytes = action.source?.takeIf { length <= limit.bytes }?.readBytes() ?: action.bytes
        if (length > limit.bytes) {
            return rejected(
                if (limit.cause == LimitCause.Storage) ErrorCode.StorageUnavailable else ErrorCode.Oversize,
            )
        }
        val outbound = runtime.outbound
        val file = SingleFile(action.requestId, name, type, Instant.ofEpochMilli(clock()), bytes)
        require(action.caption == null || action.caption?.conversation == action.conversation)
        val admitted: Admission<MessageId> = try { chat.inTransaction {
            val peer = contact.activeIdentityId ?: return@inTransaction rejected(ErrorCode.RouteUnavailable)
            val local = deps.e2ee.fingerprintHex()
            val id = action.requestId.toString()
            val existing = chat.fileDao().file(peer, local, id)
            if (existing != null) {
                // A repeated request; the frame first admitted stays the one sent.
                return@inTransaction if (existing.sha256 == file.sha256 && existing.name == name) {
                    Admission.Accepted(MessageId(action.requestId))
                } else {
                    rejected(ErrorCode.Invalid)
                }
            }
            // Admitted first so that it sorts first. A refusal of either rolls both back.
            action.caption?.let {
                val caption = outbound.send(it)
                if (caption is Admission.Rejected) throw Refused(caption)
            }
            val result = outbound.sendFile(action.conversation.value, action.requestId, name, FileFrame.encode(file))
            if (result is Admission.Accepted) {
                // Our own copy, for display and saving; a failure here admits nothing.
                chat.fileDao().save(
                    FileTransferEntity(
                        peer, local, id, contact.conversationId, checkNotNull(contact.relationshipId), name, type,
                        bytes.size.toLong(), file.sha256, runtime.files.write(bytes), null, clock(),
                    ),
                )
            }
            if (result is Admission.Rejected) throw Refused(result)
            result
        } } catch (refused: Refused) {
            refused.result
        }
        if (admitted is Admission.Accepted) runtime.onLocalChange()
        return admitted
    }

    /** A file for a group never takes the way of a direct one, not even a small one. */
    private suspend fun offerToGroup(local: String, action: SendFile): Admission<MessageId> {
        val someone = groupFileRecipient(action.conversation) ?: return rejected(ErrorCode.Unsupported)
        require(action.caption == null || action.caption?.conversation == action.conversation)
        val given = action.source
        val source = given ?: java.io.File.createTempFile("group", null, deps.filesDirectory.apply { mkdirs() })
            .also { it.writeBytes(action.bytes) }
        try {
            runtime.transfers.checkPacketSize(UUID.fromString(someone.conversationId), source.length())
            val result = runtime.transfers.sendToGroup(
                action.conversation.value, action.requestId, FileNames.sanitize(action.name),
                FileNames.mediaType(action.mediaType), source, action.mobileData,
            ) { action.caption?.let { runtime.groupChats.messages.send(local, it) } }
            if (result is Admission.Accepted) runtime.onLocalChange()
            return result
        } finally {
            if (given == null) source.delete()
        }
    }

    /** A member of this group whose app takes files in groups, when one can be sent. */
    private fun groupFileRecipient(conversation: ConversationId): ContactEntity? {
        val group = chat.groupDao().byConversation(conversation.value.toString()) ?: return null
        val messages = runtime.groupChats.messages
        if (!messages.canSendFiles(group)) return null
        return messages.recipients(group).firstNotNullOfOrNull { member ->
            chat.installationDao().contactByActiveIdentity(member)?.takeIf { it.acceptsGroupFiles() }
        }
    }

    private fun sendChunked(action: SendFile, name: String, type: String): Admission<MessageId> {
        val source = action.source ?: return rejected(ErrorCode.Invalid)
        require(action.caption == null || action.caption?.conversation == action.conversation)
        val outbound = runtime.outbound
        val result = runtime.transfers.send(
            action.conversation.value, action.requestId, name, type, source, action.mobileData,
        ) {
            action.caption?.let { outbound.send(it) }
        }
        if (result is Admission.Accepted) runtime.onLocalChange()
        return result
    }

    override suspend fun file(conversation: ConversationId, message: MessageId, direction: Direction): java.io.File? =
        stored(conversation, message, direction) { runtime.files.file(it) }

    /** Where all that the app made of files is kept, each in the folder that [kept] gives. */
    val keptFiles: java.io.File get() = runtime.files.keptRoot

    override suspend fun kept(conversation: ConversationId, message: MessageId, direction: Direction): java.io.File? =
        stored(conversation, message, direction) { name -> runtime.files.kept(name).takeIf { runtime.files.file(name) != null } }

    private suspend fun <T> stored(
        conversation: ConversationId, message: MessageId, direction: Direction, use: (String) -> T?,
    ): T? = withContext(io) {
        try {
            chat.fileDao().inConversation(
                conversation.value.toString(), message.value.toString(), StoredDirection.valueOf(direction.name),
            )?.localName?.let(use)
        } catch (_: Exception) {
            null
        }
    }

    private class Refused(val result: Admission<MessageId>) : RuntimeException()

    override suspend fun fileBytes(
        conversation: ConversationId,
        message: MessageId,
        direction: Direction,
    ): ByteArray? = withContext(io) {
        try {
            chat.fileDao().inConversation(
                conversation.value.toString(), message.value.toString(), StoredDirection.valueOf(direction.name),
            )
                ?.takeIf { it.size <= MAX_BYTES_IN_MEMORY }?.localName?.let { runtime.files.file(it)?.readBytes() }
        } catch (_: Exception) {
            null
        }
    }

    /** The contact of a conversation that can receive files. */
    private fun fileRecipient(conversation: ConversationId): ContactEntity? {
        val dao = chat.installationDao()
        val row = dao.conversation(conversation.value.toString()) ?: return null
        return dao.contact(row.contactId)?.takeIf { it.acceptsFiles() }
    }

    private fun fileLimit(name: String, mediaType: String) = deps.sendLimits.singlePacket(
        FileFrame.maxMetadataBytes(name, mediaType),
        deps.storageSpace.availableForFiles(deps.filesDirectory),
    )

    private fun pauseFile(conversation: UUID, message: UUID, pause: Boolean, member: String?): Admission<Unit> {
        if (!runtime.transfers.pause(conversation, message, pause, member)) return rejected(ErrorCode.Invalid)
        runtime.onLocalChange()
        return Admission.Accepted(Unit)
    }

    /** The local identity when [conversation] is a group of it, otherwise null. */
    private fun groupLocal(conversation: UUID): String? {
        if (!runtime.groupChats.enabled) return null
        val group = chat.groupDao().byConversation(conversation.toString()) ?: return null
        return group.localIdentity.takeIf { it == runtime.groupIdentity() }
    }

    private suspend fun retryMessage(command: Command.RetryMessage): Admission<OperationId> {
        groupLocal(command.conversation.value)?.let { local ->
            val again = if (runtime.groupChats.messages.sendsFiles) {
                runtime.transfers.sendAgain(command.conversation.value, command.message.value)
            } else null
            if (again != null) {
                runtime.onLocalChange()
                return if (again is Admission.Rejected) again else operation()
            }
            val result = runtime.groupChats.messages
                .retry(local, command.conversation.value.toString(), command.message.value)
            runtime.onLocalChange()
            return result
        }
        val again = runtime.transfers.sendAgain(command.conversation.value, command.message.value)
        val result = when (again) {
            null -> runtime.outbound.retry(command.conversation.value, command.message.value)
            is Admission.Accepted -> operation()
            is Admission.Rejected -> again
        }
        runtime.onLocalChange()
        return result
    }

    /**
     * Blocking or removing also leaves the groups with that person. The change is committed first,
     * outside any outer transaction, since it takes the pairing lock; if the process dies in
     * between, the next maintenance pass leaves the groups.
     */
    private fun <T> endingContact(contactId: String, ends: Boolean, change: () -> Admission<T>): Admission<T> {
        val identity = chat.installationDao().contact(contactId)?.identityId
        val result = change()
        val local = if (ends && runtime.groupChats.enabled) runtime.groupIdentity() else null
        if (result is Admission.Accepted && local != null && identity != null) {
            runtime.groupChats.contactEnded(local, identity)
        }
        return result
    }

    private fun cancelFile(command: Command.CancelFile): Admission<Unit> {
        if (runtime.transfers.cancel(command.conversation.value, command.message.value, command.member)) {
            runtime.onLocalChange()
            return Admission.Accepted(Unit)
        }
        val dao = chat.installationDao()
        val contact = dao.conversation(command.conversation.value.toString())?.let { dao.contact(it.contactId) }
        val peer = contact?.activeIdentityId ?: return rejected(ErrorCode.Invalid)
        return if (runtime.outbound.abandon(peer, command.message.value)) {
            runtime.onLocalChange()
            Admission.Accepted(Unit)
        } else {
            rejected(ErrorCode.Invalid)
        }
    }

    override suspend fun importPairing(input: PairingBytes, source: PairingSource): Admission<SessionId> = guarded {
        identityError()?.let { return@guarded it }
        when (val result = runtime.pairing().importPairing(input, source)) {
            is PairingResult.Ok -> Admission.Accepted(result.session.id)
            is PairingResult.Rejected -> Admission.Rejected(result.error)
        }.also { refreshPairings() }
    }

    override suspend fun exportPairing(id: SessionId): Admission<PairingBytes> = guarded {
        identityError()?.let { return@guarded it }
        val session = runtime.pairing().session(id) ?: return@guarded rejected(ErrorCode.Invalid)
        if (session.mode == PairingMode.Combined && session.role == PairingRole.Initiator &&
            session.stage == PairingStage.Invitation
        ) {
            // A combined invitation without its link offer is never exported.
            if (!enrolled()) return@guarded noLink()
            if (session.linkOfferCode == null) {
                val offer = runtime.pairing().prepareRouteOffer(id)
                if (offer is PairingResult.Rejected) return@guarded Admission.Rejected(offer.error)
            }
        }
        runtime.pairing().exportPairing(id)
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T> submit(command: Command<T>): Admission<T> = guarded { execute(command) } as Admission<T>

    private suspend fun execute(command: Command<*>): Admission<Any> {
        when (command) {
            is Command.Initialize -> return initialize(command.displayName)
            is Command.SetServer -> return setServer(command.httpsOrigin, switch = false)
            is Command.ConfirmServerSwitch -> return setServer(command.httpsOrigin, switch = true)
            Command.ConnectAgain -> return connectAgain()
            Command.ConfirmReset -> return reset()
            else -> Unit
        }
        identityError()?.let { return it }
        return when (command) {
            is Command.Initialize, is Command.SetServer, is Command.ConfirmServerSwitch, Command.ConfirmReset,
            Command.ConnectAgain ->
                error("handled above")
            Command.RetryEnrollment -> {
                scope.launch { isolated { enrollIfNeeded(explicit = true) } }
                operation()
            }
            is Command.CreateGroup -> group { local ->
                runtime.groupChats.create(local, command.requestId, command.members.map { it.value.toString() }, command.name)
            }
            is Command.AcceptGroup -> group { runtime.groupChats.accept(it, command.conversation.value.toString()) }
            is Command.DeclineGroup -> group { runtime.groupChats.decline(it, command.conversation.value.toString()) }
            is Command.CancelGroup -> group { runtime.groupChats.cancel(it, command.conversation.value.toString()) }
            is Command.RenameGroup ->
                group { runtime.groupChats.rename(it, command.conversation.value.toString(), command.name) }
            is Command.RetryGroup -> group { runtime.groupChats.retry(it, command.conversation.value.toString()) }
            is Command.LeaveGroup -> group { runtime.groupChats.leave(it, command.conversation.value.toString()) }
            is Command.DeleteGroup -> group {
                runtime.groupChats.messages.deleteGroup(it, command.conversation.value.toString())
                    .also { runtime.notifications.cancel(command.conversation.value.toString()) }
            }
            is Command.SetGroupMute ->
                group { runtime.groupChats.messages.setMuted(it, command.conversation.value.toString(), command.muted) }
            is Command.SetOwnName -> runtime.lifecycle.setOwnName(command.name).also { if (it is Admission.Accepted) kick() }
            is Command.SetOwnAvatar ->
                runtime.pictures.setOwn(command.avatar, command.adjusted).also { if (it is Admission.Accepted) kick() }
            Command.ShareAvatar -> runtime.pictures.shareOwn().also { if (it is Admission.Accepted) kick() }
            is Command.SetContactAvatar ->
                runtime.pictures.setContact(command.contact.value.toString(), command.avatar)
            is Command.UpdatePreferences -> updatePreferences(command.preferences)
            is Command.SetLimits -> {
                val packet = command.packetKib
                val sends = command.sendsPerMinute
                if (packet != null && packet !in 16..16_384 || sends != null && sends !in 10..100_000) {
                    return rejected(ErrorCode.Invalid)
                }
                deps.limitStore.save(LimitValues(packet?.times(1024L), sends))
                deps.limits.settingsChanged()
                local.update { it.copy(limitsChanged = it.limitsChanged + 1) }
                runtime.onLocalChange()
                done()
            }
            is Command.SaveDraft -> saveDraft(command)
            is Command.MarkShown -> markShown(command)
            is Command.RetryMessage -> retryMessage(command)
            is Command.CancelFile -> cancelFile(command)
            is Command.PauseFile -> pauseFile(command.conversation.value, command.message.value, true, command.member)
            is Command.ResumeFile -> pauseFile(command.conversation.value, command.message.value, false, command.member)
            is Command.DownloadFile -> runtime.transfers.download(command.conversation.value, command.message.value)
                .also { runtime.onLocalChange() }
            is Command.SetDownloadLimits -> {
                val limits = command.limits
                if (command.groups && command.conversation == null) {
                    deps.downloads.groups = limits ?: return rejected(ErrorCode.Invalid)
                } else {
                    deps.downloads.save(command.conversation?.value?.toString(), limits)
                }
                waitsChanged()
                refresh()
                runtime.onLocalChange()
                Admission.Accepted(Unit)
            }
            is Command.UseMobileData -> {
                runtime.transfers.useMobileData(command.conversation.value, command.message.value)
                waitsChanged()
                refresh()
                runtime.onLocalChange()
                Admission.Accepted(Unit)
            }
            is Command.WaitForWifi -> {
                val result = runtime.transfers.waitForWifi(command.conversation.value, command.message.value)
                waitsChanged()
                refresh()
                runtime.onLocalChange()
                result
            }
            is Command.React -> runtime.groupIdentity()?.let {
                runtime.reactions.react(
                    it, command.conversation.value.toString(), command.message.value, command.order, command.emoji,
                ).also { result -> if (result is Admission.Accepted) runtime.onLocalChange() }
            } ?: rejected(ErrorCode.KeyUnavailable)
            is Command.ConfirmDelete -> (
                groupLocal(command.conversation.value)?.let {
                    runtime.groupChats.messages.delete(
                        it, command.conversation.value.toString(), command.message?.value, command.order,
                    )
                } ?: runtime.lifecycle.deleteHistory(
                    command.conversation.value.toString(), command.message?.value?.toString(), command.order,
                )
                ).also {
                    runtime.notifications.cancel(command.conversation.value.toString())
                    runtime.onLocalChange()
                }
            is Command.StartPairing -> startPairing(command)
            Command.ConfirmClock -> {
                runtime.confirmClock()
                refreshPairings()
                Admission.Accepted(Unit)
            }
            is Command.ResumePairing ->
                if (runtime.pairing().session(command.session) == null) rejected(ErrorCode.Invalid) else done()
            is Command.ClosePairing -> done()
            is Command.CancelPairing -> withdraw(command.session) { cancelPairing(it) }
            is Command.DeclinePairing -> withdraw(command.session) { declinePairing(it) }
            is Command.DiscardPending -> withdraw(command.session) { discardPending(it) }
            is Command.KeepIdentityOnly -> withdraw(command.session) { keepIdentityOnly(it) }
            is Command.ApprovePairing -> approve(command)
            is Command.AcknowledgePairing -> withdraw(command.session) { markAnnounced(it) }
            is Command.RetryPairingRoute -> retryRoute(command.session)
            is Command.SetNickname ->
                runtime.lifecycle.setNickname(command.contact.value.toString(), command.name)
            is Command.SetMute -> runtime.lifecycle.setMuted(command.contact.value.toString(), command.muted)
                .also { runtime.notifications.publish() }
            is Command.Disconnect -> {
                val contact = command.contact.value.toString()
                // First, so that nothing links the contact again, also if the app ends before the rest.
                runtime.fixes.stop(contact)
                runtime.lifecycle.disconnect(contact).also {
                    runtime.fixes.cancel(contact)
                    kick()
                }
            }
            is Command.GetLinkCode -> runtime.fixes.getCode(command.contact.value.toString())
            is Command.EnterLinkCode -> runtime.fixes.enterCode(command.contact.value.toString(), command.code)
            is Command.CancelLinkFix -> runtime.fixes.cancel(command.contact.value.toString())
            is Command.AcknowledgeLinkFix -> runtime.fixes.acknowledge(command.contact.value.toString())
            is Command.SetBlocked ->
                endingContact(command.contact.value.toString(), command.blocked) {
                    runtime.lifecycle.setBlocked(command.contact.value.toString(), command.blocked)
                }.also { kick() }
            is Command.ConfirmRemove -> endingContact(command.contact.value.toString(), ends = true) {
                runtime.lifecycle.remove(command.contact.value.toString(), command.deleteHistory)
            }.also { kick() }
            is Command.RetryCleanup -> runtime.lifecycle.retryCleanup(command.contact.value.toString())
            is Command.FinishIncompletePairing -> finishIncomplete(command.id)
            is Command.RemoveIncompleteTrust -> {
                val result = runtime.pairing().revokeUnpublishedTrust(command.id, command.fingerprint)
                refreshPairings()
                refreshDisclosures()
                kick()
                result
            }
            is Command.AcknowledgeLostMessages -> {
                runtime.acknowledgeDeferredLosses(command.mark)
                refreshLosses()
                done()
            }
            is Command.SetAsidePairing -> setAside(command)
            is Command.SetAsideLostKeyPairings -> setAsideLostKeys(command)
        }
    }

    private suspend fun <T : Any> group(block: suspend (local: String) -> Admission<T>): Admission<T> {
        val local = runtime.groupIdentity() ?: return rejected(ErrorCode.KeyUnavailable)
        return block(local).also { if (it is Admission.Accepted) runtime.onLocalChange() }
    }

    // Setup

    private suspend fun initialize(displayName: String): Admission<Any> {
        val name = displayName.trim()
        if (name.isEmpty()) return rejected(ErrorCode.Invalid)
        if (name.toByteArray().size > MAX_NAME_BYTES) return rejected(ErrorCode.Oversize)
        identityLock.withLock {
            val row = installationRow()
            when (row.identityStatus) {
                StoredIdentity.Lost -> return rejected(ErrorCode.IdentityLost, NextAction.ConfirmReset)
                StoredIdentity.Uninitialized -> {
                    // An interrupted setup may have left the identity already stored.
                    val fingerprint = try {
                        deps.e2ee.fingerprintHex()
                    } catch (e: E2eeException) {
                        if (e.category != ErrorCategory.IDENTITY_NOT_INITIALIZED) throw e
                        deps.e2ee.initializeIdentity()
                    }
                    updateInstallation {
                        it.copy(identityStatus = StoredIdentity.Available, displayName = name)
                    }
                    local.update { it.copy(fingerprint = fingerprint, identityProblem = null) }
                }
                else -> {
                    loadIdentity()
                    identityError()?.let { return it }
                    runtime.lifecycle.setOwnName(name)
                }
            }
            ensureServer(us.voidpoint.arqs.chat.core.limits.Meter.origin ?: DEFAULT_SERVER_ORIGIN)
        }
        refresh()
        runtime.onLocalChange()
        scope.launch { isolated { enrollIfNeeded(explicit = true) } }
        return operation()
    }

    private suspend fun setServer(value: String, switch: Boolean): Admission<Any> {
        val origin = canonicalOrigin(value) ?: return rejected(ErrorCode.Invalid)
        val transport = chat.transportDao()
        val server = transport.activeServer()
        when {
            server == null -> ensureServer(origin)
            server.origin == origin -> Unit
            // Nothing exists at a server that was never enrolled with.
            server.defaultEndpoint == null -> transport.updateServer(
                server.copy(
                    origin = origin, enrollmentState = ServerState.Unconfigured,
                    credentialRef = newCredentialRef(), updatedAtMs = clock(),
                ),
            )
            !switch -> return rejected(ErrorCode.WrongOrigin, NextAction.ConfirmReset)
            else -> {
                identityError()?.let { return it }
                val retired = runtime.lifecycle.switchServer(origin)
                if (retired is Admission.Rejected) return retired
                ensureServer(origin)
                kick()
            }
        }
        connection.value = null
        local.update { it.copy(enrollmentError = null) }
        refresh()
        scope.launch { isolated { enrollIfNeeded(explicit = true) } }
        return operation()
    }

    /** After the server credential was lost: a new enrollment at the same server. */
    private fun connectAgain(): Admission<Any> {
        val server = chat.transportDao().activeServer() ?: return rejected(ErrorCode.Invalid)
        if (!credentials.lost(server.credentialRef)) return rejected(ErrorCode.Invalid)
        identityError()?.let { return it }
        val retired = runtime.lifecycle.switchServer(server.origin, credentialLost = true)
        if (retired is Admission.Rejected) return retired
        ensureServer(server.origin)
        connection.value = null
        local.update { it.copy(enrollmentError = null, serverKeyLost = false) }
        kick()
        refresh()
        scope.launch { isolated { enrollIfNeeded(explicit = true) } }
        return operation()
    }

    /** After identity loss only: a new identity, with every old contact removed and history kept. */
    private suspend fun reset(): Admission<Any> {
        identityLock.withLock {
            val row = chat.installation()
            if (row?.identityStatus != StoredIdentity.Lost) return rejected(ErrorCode.Invalid)
            val fingerprint = deps.e2ee.resetIdentity()
            runtime.identityChanged()
            // Removal abandons queued messages inside a transaction, which needs the new ID loaded.
            runtime.loadLocalIdentity()
            // Old contacts go first: until then the identity stays recorded as lost, so a crash in
            // between cannot show them as verified under the new identity.
            for (contact in chat.installationDao().activeContacts()) {
                val removed = runtime.lifecycle.remove(contact.id, deleteHistory = false)
                if (removed is Admission.Rejected) return removed
            }
            updateInstallation { it.copy(identityStatus = StoredIdentity.Available) }
            local.update { it.copy(fingerprint = fingerprint, identityProblem = null) }
        }
        // Polling stopped when the loss was found.
        foregroundLock.withLock {
            if (wantsForeground()) {
                runtime.stop()
                runtime.start()
            }
        }
        refresh()
        kick()
        return operation()
    }

    /** Loads the stored identity and records permanent loss. Never creates or replaces one. */
    private fun loadIdentity() {
        val row = chat.installation() ?: return
        if (row.identityStatus == StoredIdentity.Uninitialized || row.identityStatus == StoredIdentity.Lost) return
        try {
            val fingerprint = deps.e2ee.fingerprintHex()
            if (row.identityStatus != StoredIdentity.Available) {
                updateInstallation { it.copy(identityStatus = StoredIdentity.Available) }
            }
            local.update { it.copy(fingerprint = fingerprint, identityProblem = null) }
        } catch (e: E2eeException) {
            if (e.category == ErrorCategory.IDENTITY_UNAVAILABLE) {
                updateInstallation { it.copy(identityStatus = StoredIdentity.Lost) }
                local.update { it.copy(identityProblem = IdentityStatus.Lost) }
            } else {
                local.update { it.copy(identityProblem = IdentityStatus.TemporarilyUnavailable) }
            }
        } catch (_: Exception) {
            local.update { it.copy(identityProblem = IdentityStatus.TemporarilyUnavailable) }
        }
    }

    private fun identityError(): Admission.Rejected? = when {
        chat.installation()?.identityStatus == StoredIdentity.Lost ->
            rejected(ErrorCode.IdentityLost, NextAction.ConfirmReset)
        chat.installation().let { it == null || it.identityStatus == StoredIdentity.Uninitialized } ->
            rejected(ErrorCode.SetupRequired)
        local.value.identityProblem != null -> {
            loadIdentity()
            if (local.value.identityProblem == null) null else rejected(ErrorCode.KeyUnavailable, NextAction.Retry)
        }
        else -> null
    }

    private fun installationRow(): InstallationEntity = chat.inTransaction {
        chat.installation() ?: InstallationEntity(
            id = 1, identityStatus = StoredIdentity.Uninitialized, enrollmentStatus = StoredEnrollment.Unconfigured,
            displayName = null, avatarRef = null, displayNameRevision = 1, appearance = StoredAppearance.System,
            accent = DEFAULT_THEME, sendReadReceipts = true, notificationPreviews = true,
            activeServerId = chat.transportDao().activeServer()?.id, updatedAtMs = clock(),
        ).also { chat.installationDao().insertInstallation(it) }
    }

    private fun updateInstallation(change: (InstallationEntity) -> InstallationEntity) {
        chat.inTransaction {
            chat.installation()?.let {
                chat.installationDao().updateInstallation(change(it).copy(updatedAtMs = clock()))
            }
        }
    }

    // Enrollment

    private fun ensureServer(origin: String) {
        chat.inTransaction {
            val transport = chat.transportDao()
            if (transport.activeServer() == null) {
                val now = clock()
                transport.insertServer(
                    ServerEntity(
                        origin = origin, enrollmentMode = ServerEnrollmentMode.Public,
                        enrollmentState = ServerState.Unconfigured, credentialRef = newCredentialRef(),
                        nodeEndpoint = null, defaultEndpoint = null, activeKey = "active", createdAtMs = now,
                        updatedAtMs = now, retiredAtMs = null,
                    ),
                )
            }
            val id = transport.activeServer()?.id
            updateInstallation { it.copy(activeServerId = id) }
        }
    }

    private fun newCredentialRef() = "server-" + UUID.randomUUID()

    /** True while this installation has a usable client at its server. */
    private fun enrolled(): Boolean {
        val server = chat.transportDao().activeServer() ?: return false
        return server.enrollmentState == ServerState.Active && credentials.apiKey(server.credentialRef) != null
    }

    /** An attempt whose outcome is unknown is only repeated on request: it may have registered. */
    private suspend fun enrollIfNeeded(explicit: Boolean) = enrolling.withLock {
        if (chat.installation()?.identityStatus != StoredIdentity.Available) return@withLock
        val server = chat.transportDao().activeServer() ?: return@withLock
        if (server.enrollmentState == ServerState.Active) {
            val readable = credentials.apiKey(server.credentialRef) != null
            val lost = !readable && credentials.lost(server.credentialRef)
            local.update {
                it.copy(
                    enrollmentError =
                        if (readable) null else ChatError(ErrorCode.KeyUnavailable, !lost, NextAction.Retry),
                    serverKeyLost = lost,
                )
            }
            refresh()
            return@withLock
        }
        if (!explicit && server.enrollmentState == ServerState.Pending) {
            // Left by a process that died during its attempt, which may have registered.
            recordEnrollment(server, ServerState.Uncertain, StoredEnrollment.Uncertain, null)
            local.update { it.copy(enrollmentError = ChatError(ErrorCode.Uncertain, true, NextAction.Retry)) }
            refresh()
            return@withLock
        }
        if (server.enrollmentState == ServerState.Uncertain && !explicit) return@withLock
        recordEnrollment(server, ServerState.Pending, StoredEnrollment.Pending, null)
        local.update { it.copy(enrollmentError = null) }
        val result = try {
            enroller.enroll(server.origin)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            EnrollmentResult.Failed(TransportFailure.Uncertain, null)
        }
        // The server may have been changed while the request was in flight.
        val current = chat.transportDao().activeServer()
        // Away and back again keeps the row and address but not the account this answer belongs to.
        if (current?.id != server.id || current.origin != server.origin ||
            current.credentialRef != server.credentialRef
        ) {
            return@withLock
        }
        connection.value = (result as? EnrollmentResult.Failed)?.let { failed ->
            val name = failed.detail?.substringBefore('\n')
            ConnectionProblem.entries.firstOrNull { it.name == name }?.let {
                ConnectionFault(it, failed.detail.orEmpty().substringAfter('\n', "").ifEmpty { null })
            }
        }
        when (result) {
            is EnrollmentResult.Success -> {
                val stored = try {
                    credentials.put(server.credentialRef, result.outcome.config.apiKey)
                    true
                } catch (_: Exception) {
                    false
                }
                if (stored) {
                    deps.limits.serverChanged()
                    recordEnrollment(
                        server, ServerState.Active, StoredEnrollment.Active,
                        result.outcome.identity.defaultEndpointId.toString(),
                    )
                    runtime.onLocalChange()
                } else {
                    recordEnrollment(server, ServerState.Unreachable, StoredEnrollment.Unreachable, null)
                    local.update {
                        it.copy(enrollmentError = ChatError(ErrorCode.StorageUnavailable, true, NextAction.Retry))
                    }
                }
            }
            is EnrollmentResult.Failed -> {
                val uncertain = result.failure == TransportFailure.Uncertain
                recordEnrollment(
                    server,
                    if (uncertain) ServerState.Uncertain else ServerState.Unreachable,
                    if (uncertain) StoredEnrollment.Uncertain else StoredEnrollment.Unreachable,
                    null,
                )
                val code = when (result.failure) {
                    TransportFailure.RateLimited -> ErrorCode.RateLimited
                    TransportFailure.Uncertain -> ErrorCode.Uncertain
                    else -> ErrorCode.Temporary
                }
                local.update { it.copy(enrollmentError = ChatError(code, true, NextAction.Retry)) }
            }
        }
        refresh()
    }

    /** [attempted] is the record as the enrollment began; a changed one is left alone. */
    private fun recordEnrollment(attempted: ServerEntity, state: ServerState, status: StoredEnrollment, endpoint: String?) {
        chat.inTransaction {
            val transport = chat.transportDao()
            val serverId = attempted.id
            val server = transport.server(serverId) ?: return@inTransaction
            // Checked with the write: the server may have been changed at any earlier moment.
            if (server.origin != attempted.origin || server.credentialRef != attempted.credentialRef) {
                return@inTransaction
            }
            transport.updateServer(
                server.copy(
                    enrollmentState = state, nodeEndpoint = endpoint ?: server.nodeEndpoint,
                    defaultEndpoint = endpoint ?: server.defaultEndpoint, updatedAtMs = clock(),
                ),
            )
            updateInstallation { it.copy(enrollmentStatus = status, activeServerId = serverId) }
        }
    }

    // Conversations and preferences

    private fun updatePreferences(preferences: Preferences): Admission<Unit> {
        chat.inTransaction {
            updateInstallation {
                it.copy(
                    appearance = StoredAppearance.valueOf(preferences.appearance.name), accent = preferences.accent,
                    sendReadReceipts = preferences.sendReadReceipts,
                    notificationPreviews = preferences.notificationPreviews,
                )
            }
            // Read receipts not yet accepted by the server are dropped; delivery receipts continue.
            if (!preferences.sendReadReceipts) {
                chat.outboxDao().dropReadIntents(clock())
                chat.outboxDao().dropReadItems(clock())
            }
        }
        if (!preferences.notificationPreviews) runtime.notifications.redact()
        refresh()
        return Admission.Accepted(Unit)
    }

    private fun saveDraft(command: Command.SaveDraft): Admission<Unit> {
        val draft = command.draft
        groupLocal(command.conversation.value)?.let { local ->
            val reply = draft?.replyTo?.let { target -> draft.replySender?.let { it to target.value } }
            val result = runtime.groupChats.messages
                .saveDraft(local, command.conversation.value.toString(), draft?.text, reply)
            refresh()
            return result
        }
        val saved = chat.installationDao().saveDraft(
            command.conversation.value.toString(), draft?.text, draft?.replyTo?.value?.toString(), clock(),
        )
        if (saved == 0) return rejected(ErrorCode.Invalid)
        refresh()
        return Admission.Accepted(Unit)
    }

    /**
     * Marks exactly the received messages that were shown. Read evidence of an incoming row is
     * local: it keeps the unread count and arms a read receipt once.
     */
    private fun markShown(command: Command.MarkShown): Admission<Unit> {
        val conversationId = command.conversation.value.toString()
        groupLocal(command.conversation.value)?.let { local ->
            val shown = command.messages.mapTo(HashSet()) { it.value }
            val armed = runtime.groupChats.messages.markShown(local, conversationId, shown, command.orders)
            refresh()
            if (armed) runtime.onLocalChange()
            return Admission.Accepted(Unit)
        }
        var armed = false
        chat.inTransaction {
            val send = chat.installation()?.sendReadReceipts == true
            val dao = chat.installationDao()
            val conversation = dao.conversation(conversationId) ?: return@inTransaction
            val shown = command.messages.mapTo(HashSet()) { it.value.toString() }
            val unread = chat.messageDao().unreadIncoming(conversationId)
            var read = 0
            for (row in unread) {
                if (row.messageId !in shown) continue
                val now = maxOf(clock(), row.updatedAtMs)
                chat.recordEvidence(row.localOrder, StoredEvidence.Read, now)
                read++
                val file = chat.fileDao().inConversation(conversationId, row.messageId, StoredDirection.Incoming)
                // A file still arriving was not read yet, and one that was not kept never is.
                if (file != null && file.sha256.isEmpty() && file.localName == null) {
                    if (send) runtime.transfers.shownEarly(file.relationshipId, UUID.fromString(row.messageId))
                } else if (send && row.failureReason == null) {
                    chat.recordReceiptIntentIfAbsent(
                        chat.newId(), row.senderIdentityId, ReceiptKind.Read, row.messageId, conversationId, now,
                    )
                    armed = true
                }
            }
            if (read > 0) dao.setUnread(conversation.id, unread.size - read, clock())
            // A file seen while it was arriving is receipted when it is seen complete.
            if (send) for (id in shown) {
                val file = chat.fileDao().inConversation(conversationId, id, StoredDirection.Incoming) ?: continue
                if (file.sha256.isNotEmpty() || file.localName == null) continue
                if (!runtime.transfers.takeShownEarly(file.relationshipId, UUID.fromString(id))) continue
                chat.recordReceiptIntentIfAbsent(
                    chat.newId(), file.senderIdentityId, ReceiptKind.Read, id, conversationId, clock(),
                )
                armed = true
            }
        }
        refresh()
        runtime.notifications.publish()
        if (armed) runtime.onLocalChange()
        return Admission.Accepted(Unit)
    }

    // Pairing

    private suspend fun startPairing(command: Command.StartPairing): Admission<SessionId> {
        val session = when (val result = runtime.pairing().startPairing(command.mode)) {
            is PairingResult.Ok -> result.session
            is PairingResult.Rejected -> return Admission.Rejected(result.error)
        }
        // A failure here is reported by the export, which also retries it.
        if (session.mode == PairingMode.Combined && enrolled()) runtime.pairing().prepareRouteOffer(session.id)
        refreshPairings()
        return Admission.Accepted(session.id)
    }

    private fun approve(command: Command.ApprovePairing): Admission<OperationId> {
        val coordinator = runtime.pairing()
        val before = coordinator.session(command.session) ?: return rejected(ErrorCode.Invalid)
        // Without an own endpoint a combined pairing could never be linked.
        if (before.mode == PairingMode.Combined && !enrolled()) return noLink()
        // Only the same fingerprint's contact may be replaced, as the screens offer it.
        val replaced = command.replace?.let { chat.installationDao().contact(it.value.toString()) }
        if (command.replace != null && replaced?.identityId != before.expectedPeerIdentityId) {
            return rejected(ErrorCode.Invalid)
        }
        val result = command.replaceIncomplete
            ?.let { coordinator.approveReplacingUnpublished(command.session, command.review, it) }
            ?: coordinator.approvePairing(command.session, command.review, command.replace)
        if (result is PairingResult.Rejected) return Admission.Rejected(result.error)
        // The contact and conversation exist before any route work.
        val publication = coordinator.publishContact(command.session)
        refreshPairings()
        refreshDisclosures()
        // For a combined pairing the route attempt that follows releases held input and announces.
        if (before.mode == PairingMode.IdentityOnly) kick()
        return if (publication is PublicationResult.Rejected) Admission.Rejected(publication.error) else operation()
    }

    private fun finishIncomplete(id: String): Admission<Unit> {
        runtime.pairing().publishRecovered()
        refreshPairings()
        refreshDisclosures()
        kick()
        // Without the list it is not known that anything was finished.
        val left = (runtime.pairing().unpublishedTrust() as? Admission.Accepted)?.value
            ?: return rejected(ErrorCode.Temporary)
        return if (left.any { it.relationshipId == id }) rejected(ErrorCode.Temporary) else done()
    }

    private suspend fun retryRoute(id: SessionId): Admission<OperationId> {
        val result = runtime.exclusively {
            // No route is retried before committed disables have been carried out.
            runtime.lifecycle.recover()
            runtime.lifecycle.runCleanup()
            val coordinator = runtime.pairing()
            coordinator.publishContact(id)
            coordinator.retryPairingRoute(id)
        }
        refreshPairings()
        refresh()
        kick()
        return when (result) {
            is PairingResult.Ok -> operation()
            is PairingResult.Rejected -> Admission.Rejected(result.error)
        }
    }

    private fun withdraw(
        id: SessionId,
        action: PairingCoordinator.(SessionId) -> PairingResult,
    ): Admission<Unit> {
        val result = runtime.pairing().action(id)
        refreshPairings()
        kick()
        return when (result) {
            is PairingResult.Ok -> Admission.Accepted(Unit)
            is PairingResult.Rejected -> Admission.Rejected(result.error)
        }
    }

    private fun setAside(command: Command.SetAsidePairing): Admission<Unit> {
        val coordinator = runtime.pairing()
        val result = if (command.acceptKeyLoss) {
            coordinator.quarantineLostKeySession(
                command.rowId, LostKeyConsequence.PairingUnrecoverableAndRelayLinkMayRemain,
            )
        } else {
            coordinator.quarantineSession(command.rowId)
        }
        refreshDisclosures()
        return when (result) {
            is Admission.Accepted -> Admission.Accepted(Unit)
            is Admission.Rejected -> result
        }
    }

    private fun setAsideLostKeys(command: Command.SetAsideLostKeyPairings): Admission<Unit> {
        val result = runtime.pairing().quarantineLostSessionKey(
            command.rowIds, LostKeyConsequence.PairingUnrecoverableAndRelayLinkMayRemain,
        )
        refreshPairings()
        refreshDisclosures()
        return when (result) {
            is Admission.Accepted -> Admission.Accepted(Unit)
            is Admission.Rejected -> result
        }
    }

    /** Publication, cleanup and held input, without making the user's action wait for them. */
    private fun kick() {
        scope.launch {
            isolated { runtime.onPublished() }
            isolated { refreshPairings() }
            isolated { refreshDisclosures() }
        }
    }

    /** All readable sessions. Changes nothing. */
    private fun sessions(): List<PairingSession> {
        if (chat.installation()?.identityStatus != StoredIdentity.Available) return emptyList()
        val coordinator = runtime.pairing()
        return chat.pairingSessionDao().sessions().mapNotNull { row ->
            val id = uuidOrNull(row.id) ?: return@mapNotNull null
            try {
                coordinator.session(SessionId(id))
            } catch (_: PairingSessionUnreadableException) {
                null // disclosed by [refreshDisclosures]
            }
        }
    }

    private fun problem(fault: RuntimeHealth.Fault) =
        DeliveryProblem(fault.area.what, fault.reason, Instant.ofEpochMilli(fault.atMs))

    override suspend fun checkOwnConnection(): OwnConnection =
        runtime.checkConnection().let { (passed, note) -> OwnConnection(passed, note) }

    private fun refreshFixes() {
        val rows = chat.linkFixDao().all()
        fixingState.value = rows.mapNotNull(runtime.fixes::openUntil).maxOrNull()
        fixState.value = rows.mapNotNull { row ->
            val open = row.code != null && !row.codeClosed && row.strangerLinkId == null
            val checking = row.entered != null || row.peerLinkId != null && !row.answered
            val result = row.result?.let { name -> LinkFixResult.entries.find { it.name == name } }
            if (!open && !checking && result == null) return@mapNotNull null
            LinkFix(
                ContactId(UUID.fromString(row.contactId)), row.code.takeIf { open },
                Instant.ofEpochMilli(row.codeExpiresAtMs).takeIf { open }, checking, result,
            )
        }
    }

    private fun refreshPairings() {
        val all = sessions()
        val now = deps.pairingClock.nowMillis()
        confirmedState.value = all.filter { it.peerConfirmation == PeerConfirmation.Confirmed }.map { it.id }
        // Either side waits for the other's first message. A responder can show its response again while
        // the inviter could still answer it, unless both have paired in another attempt since.
        val paired = chat.installationDao().activeContacts().associate { it.activeIdentityId to it.relationshipId }
        val sessions = all.filter {
            it.needsRoute() || it.isPending() && !it.isExpired(now) ||
                it.peerConfirmation == PeerConfirmation.Awaited &&
                !it.routeAbandoned && !it.isExpired(now) &&
                paired[it.expectedPeerIdentityId].let { now -> now == null || now == it.relationshipId?.toHex() }
        }
        pendingState.value = sessions.sortedBy { it.startedAtMs }.map { it.id }
        // An approval given in the last moment still gets some time.
        finishingState.value = all.filter {
            it.stage == PairingStage.Paired && it.peerConfirmation == PeerConfirmation.Awaited && !it.routeAbandoned
        }.mapNotNull { session ->
            session.expiresAt?.let { it.toEpochMilli() + if (session.role == PairingRole.Initiator) FINISH_MS else 0 }
        }.filter { it > now }.maxOrNull()
        val awaiting = sessions.filter { it.needsRoute() }.mapNotNullTo(HashSet()) { it.expectedPeerIdentityId }
        local.update { it.copy(awaitingRoute = awaiting) }
    }

    private fun refreshDisclosures() {
        if (chat.installation()?.identityStatus != StoredIdentity.Available) return
        val recovery = runtime.pairing().recoverPending()
        // After recovery, whose reads record the observations that confirm a key as lost.
        val lostKeys = (runtime.pairing().lostSessionKeyPairings() as? Admission.Accepted)?.value.orEmpty()
        // A failed listing says nothing: what was shown stays.
        val incomplete = (runtime.pairing().unpublishedTrust() as? Admission.Accepted)?.value
            ?.map { IncompletePairing(it.relationshipId, it.peerFingerprint, it.resumable.isNotEmpty()) }
            ?: local.value.incomplete
        local.update { it.copy(recovery = recovery, lostKeys = lostKeys, incomplete = incomplete) }
        refreshLosses()
        refresh()
    }

    private fun refreshLosses() {
        if (chat.installation()?.identityStatus != StoredIdentity.Available) return
        val status = runtime.deferredStatus() ?: return
        local.update { it.copy(lost = status.expired + status.refused, lossMark = status.mark, waiting = status.pending) }
    }

    // Snapshots

    private fun refresh() = synchronized(snapshotLock) {
        val row = chat.installation()
        val server = chat.transportDao().activeServer()
        val state = local.value
        val identity = state.identityProblem
            ?: row?.let { IdentityStatus.valueOf(it.identityStatus.name) } ?: IdentityStatus.Uninitialized
        val enrollment = row?.let { EnrollmentStatus.valueOf(it.enrollmentStatus.name) }
            ?: EnrollmentStatus.Unconfigured
        val summaries = views.conversations(state.awaitingRoute)
        installationState.value = Installation(
            identity = identity,
            enrollment = enrollment,
            displayName = row?.displayName,
            fingerprint = state.fingerprint.takeIf { identity == IdentityStatus.Available },
            avatar = row?.avatarRef?.let(::AvatarRef),
            avatarAwaitingConsent = row?.avatarRef != null && !row.shareAvatar,
            serverOrigin = server?.origin,
            error = state.enrollmentError,
            serverKeyLost = state.serverKeyLost,
        )
        preferencesState.value = row?.let {
            Preferences(
                Appearance.valueOf(it.appearance.name), it.accent, it.sendReadReceipts, it.notificationPreviews,
            )
        } ?: defaultPreferences()
        conversationState.value = summaries
        groupState.value = state.fingerprint?.takeIf { identity == IdentityStatus.Available }
            ?.let(runtime.groupChats::views).orEmpty()
        diagnosticsState.value = Diagnostics(
            held = views.held(),
            refusedGroupEvents = row?.groupRefusals ?: 0,
            enrollment = enrollment,
            lastActivity = summaries.mapNotNull { it.updatedAt }.maxOrNull(),
            error = state.enrollmentError,
            lostMessages = state.lost, lossMark = state.lossMark,
            waitingMessages = state.waiting,
            unreadablePairings = state.recovery?.unreadable.orEmpty().map {
                UnreadablePairing(
                    rowId = it.rowId,
                    keyLost = it.keyMissingConfirmed,
                    canSetAside = it.reason != UnreadableSession.Unavailable || it.keyMissingConfirmed,
                )
            },
            linksLeftBehind = state.recovery?.let { it.retainedLinkIds.size + it.linkMayRemain.size } ?: 0,
            setAsidePairings = state.recovery?.quarantined?.size ?: 0,
            connection = connection.value?.problem,
            connectionDetails = connection.value?.details,
            reconnecting = state.reconnecting,
            unreached = runtime.health.unreached,
            uploadsFailing = runtime.health.uploadsFailing &&
                (runtime.somethingWaits() || activityState.value.running),
            uploadsStuck = runtime.health.uploadsStuck,
            busy = activityState.value.running || runtime.somethingWaits(),
            downloads = deps.downloads.global(),
            groupDownloads = deps.downloads.groups,
            chatDownloads = deps.downloads.chats().mapKeys { ConversationId(UUID.fromString(it.key)) },
            limits = deps.limitStore.load().let { set ->
                LimitSettings(
                    set.packetBytes?.div(1024)?.toInt(), set.sendsPerWindow,
                    deps.limits.refusedPacketBytes?.let { ((it + 512) / 1024).toInt() },
                )
            },
            lostKeyPairings = state.lostKeys,
            incompletePairings = state.incomplete,
            problem = runtime.health.current()?.let(::problem),
            lastProblem = runtime.health.lastFault?.let(::problem),
            lastSentAt = runtime.health.lastSentAtMs?.let(Instant::ofEpochMilli),
            lastReceivedAt = runtime.health.lastReceivedAtMs?.let(Instant::ofEpochMilli),
        )
    }

    private fun defaultPreferences() = Preferences(Appearance.System, DEFAULT_THEME, true, true)

    // Results

    private suspend fun <T> guarded(block: suspend () -> Admission<T>): Admission<T> = withContext(io) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Admission.Rejected(failure(e))
        }
    }

    private suspend fun isolated(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Durable state is unchanged or partly advanced; the next change or start repeats this.
        }
    }

    private fun rejected(code: ErrorCode, next: NextAction = NextAction.None) =
        Admission.Rejected(ChatError(code, next == NextAction.Retry, next))

    private fun noLink() = rejected(ErrorCode.RouteUnavailable, NextAction.Retry)

    private fun operation(): Admission<OperationId> = Admission.Accepted(OperationId(UUID.randomUUID()))

    private fun done(): Admission<Unit> = Admission.Accepted(Unit)
}

/**
 * Storage trouble is reported as such. Anything else is unexpected and carries what a report needs:
 * the kinds of error and where they arose, never their messages, which may quote stored content.
 */
internal fun failure(error: Throwable): ChatError {
    val chain = generateSequence(error) { it.cause }.take(4).toList()
    if (chain.any { it is SQLiteException || it is IOException }) {
        return ChatError(ErrorCode.StorageUnavailable, true, NextAction.Retry)
    }
    val details = chain.joinToString("\ncaused by ") { cause ->
        cause.javaClass.name + cause.stackTrace.take(6).joinToString("") {
            "\n  at ${it.className}.${it.methodName}:${it.lineNumber}"
        }
    }
    return ChatError(ErrorCode.Unexpected, true, NextAction.Retry, details)
}

/** A bare HTTPS origin in canonical form, or null. */
internal fun canonicalOrigin(value: String): String? {
    val uri = runCatching { URI(value.trim()) }.getOrNull() ?: return null
    val host = uri.host ?: return null
    if (uri.scheme == "http" && host.startsWith("192.168.")) return "http://$host:${uri.port}"
    if (!"https".equals(uri.scheme, ignoreCase = true) || uri.userInfo != null || uri.query != null ||
        uri.fragment != null || uri.path.orEmpty() !in setOf("", "/")
    ) return null
    return "https://" + host.lowercase() + if (uri.port == -1) "" else ":${uri.port}"
}
