package us.voidpoint.arqs.chat.runtime.files

import us.voidpoint.arqs.chat.runtime.platform.MemoryDownloadStore
import us.voidpoint.arqs.chat.runtime.platform.DownloadStore
import us.voidpoint.arqs.chat.contract.DownloadLimits
import us.voidpoint.arqs.chat.core.limits.UploadPace
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import us.voidpoint.arqs.chat.core.limits.Limits
import us.voidpoint.arqs.chat.core.limits.Meter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import tacr.v1.Capacity
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ChatError
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.MessageId
import us.voidpoint.arqs.chat.contract.NextAction
import us.voidpoint.arqs.chat.core.outbound.Dispatch
import us.voidpoint.arqs.chat.runtime.groups.GroupMessaging
import us.voidpoint.arqs.chat.runtime.groups.groupDispatch
import us.voidpoint.arqs.chat.runtime.groups.saveDelivery
import us.voidpoint.arqs.chat.runtime.storage.GROUP_COPIES
import us.voidpoint.arqs.chat.runtime.storage.GroupDeliveryEntity
import us.voidpoint.arqs.chat.core.outbound.OutboundEngine
import us.voidpoint.arqs.chat.core.outbound.OutboundPath
import us.voidpoint.arqs.chat.core.outbound.OutboundSealer
import us.voidpoint.arqs.chat.core.outbound.SealResult
import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import us.voidpoint.arqs.chat.core.ports.ChatContent
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import us.voidpoint.arqs.chat.files.ChunkPlan
import us.voidpoint.arqs.chat.files.FileFrame
import us.voidpoint.arqs.chat.files.FileLimits
import us.voidpoint.arqs.chat.files.chunkPlan
import us.voidpoint.arqs.chat.files.chunkWindow
import us.voidpoint.arqs.chat.files.frameBudget
import us.voidpoint.arqs.chat.files.storageNeeded
import us.voidpoint.arqs.chat.files.transfer.FrameKind
import us.voidpoint.arqs.chat.files.transfer.FlowState
import us.voidpoint.arqs.chat.files.transfer.TransferControls
import us.voidpoint.arqs.chat.files.transfer.TransferCoordinator
import us.voidpoint.arqs.chat.files.transfer.TransferFiles
import us.voidpoint.arqs.chat.files.transfer.TransferKey
import us.voidpoint.arqs.chat.files.transfer.TransferReason
import us.voidpoint.arqs.chat.files.transfer.TransferRecord
import us.voidpoint.arqs.chat.files.transfer.TransferState
import us.voidpoint.arqs.chat.files.transfer.TransferStore
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.ChunkTransferEntity
import us.voidpoint.arqs.chat.runtime.storage.Evidence
import us.voidpoint.arqs.chat.runtime.storage.SendStatus
import us.voidpoint.arqs.chat.runtime.storage.FileTransferEntity

/**
 * Transfers that need the app to stay running. [moved] changes whenever one of them advances.
 * [held] counts those that one of the two devices has stopped by itself, which wait without it.
 */
data class TransferActivity(
    val sending: Int = 0,
    val receiving: Int = 0,
    /** Just offered; the other side may accept at any moment. */
    val offered: Int = 0,
    val moved: Long = 0,
    val held: Int = 0,
    /** How sending has gone since the app started, for Diagnostics. */
    val uploads: String = "",
    /** Those this user paused. */
    val paused: Int = 0,
) {
    val running: Boolean get() = sending + receiving + offered > 0
}

/** One transfer for a notification. [name] and [contact] are null when previews are off. */
data class TransferItem(
    val conversationId: String,
    val messageId: UUID,
    val contact: String?,
    val name: String?,
    val sending: Boolean,
    val fraction: Float,
    val state: TransferState,
    /** Running now, so that it can be paused. */
    val moving: Boolean,
    val cancelledByPeer: Boolean,
    /** When the transfer last moved or ended. */
    val changedAtMs: Long = 0,
)

/** How long an unanswered offer keeps the sender running. */
internal const val OFFER_HOLD_MS = 10L * 60 * 1000

/** A transfer that has not advanced for this long no longer keeps the app running. */
internal const val QUIET_LIMIT_MS = 30L * 60 * 1000

/**
 * Files that travel as TACR frames, one per envelope. The [TransferCoordinator] decides what
 * happens; this class gives it storage, control messages and a sender, and keeps history in step.
 * A transfer's context is the relationship it belongs to.
 */
class ChunkedTransfers(
    private val chat: ChatStore,
    private val files: LocalFiles,
    private val outbound: OutboundEngine,
    private val sealer: OutboundSealer,
    private val transport: TransportPort,
    private val limits: FileLimits,
    private val sendLimits: FileLimits,
    private val space: StorageSpace,
    private val clock: () -> Long,
    private val localIdentity: () -> String,
    private val server: Limits,
    private val downloads: DownloadStore = MemoryDownloadStore(),
    private val metered: () -> Boolean = { false },
) {
    /** The groups whose files these are too; null in a build without files in groups. */
    internal var groups: GroupMessaging? = null

    /** Offers that just arrived and may download by themselves. Older ones never start this way. */
    private val fresh = LinkedHashSet<TransferKey>()

    private val root = File(files.directory, "chunked")
    private val sources = File(root, "src")
    private val objects = File(root, "obj")
    private val pumping = Mutex()
    /** A sealed packet of one frame, with what allowed it to be sent. */
    private class Outgoing(val key: TransferKey, val kind: FrameKind, val path: OutboundPath, val packet: CarrierPacket)

    /** Packets whose submission did not finish, repeated unchanged while still allowed. */
    private val unsent = ArrayDeque<Outgoing>()
    @Volatile private var pausedUntil = 0L
    @Volatile private var taken = 0L
    @Volatile private var refused = 0L
    @Volatile private var lastRefusal: String? = null
    private val pace = UploadPace()
    private var tickedAt = 0L
    /** Follows the settings; a transfer already running keeps its chunk size. */
    private val budget get() = maxOf(112L, limits.frameBudget())
    private val checking = Mutex()
    private var checkedAt = 0L
    private var created: Pair<TacrTransferEngine, TransferCoordinator>? = null

    /** True once any transfer exists; until then nothing of TACR is opened. */
    private fun used() =
        created != null || chat.transferDao().all().isNotEmpty() || chat.fileDao().chunkedSends().isNotEmpty() ||
            // The first file ever may be an offer that waited for its group.
            unshown.isNotEmpty() || groups != null && chat.fileDao().unrecordedGroupOffers(localIdentity()).isNotEmpty()

    @get:Synchronized
    private val parts: Pair<TacrTransferEngine, TransferCoordinator>
        get() = created ?: run {
            val engine = TacrTransferEngine(File(root, "state"), sources, objects, limits.memoryPayloadBytes)
            val coordinator = TransferCoordinator(
                engine, store, controls, discard, maxFrame = { budget },
                maxSendFrame = { maxOf(112L, sendLimits.frameBudget()) }, window = {
                    val now = server.current()
                    chunkWindow(now.fileSends, limits.maxInboxBatch(serverBatch = now.inboxBatch))
                },
                now = clock,
            )
            (engine to coordinator).also {
                created = it
                coordinator.start()
            }
        }

    private val coordinator get() = parts.second

    /**
     * Told each step of a transfer with no name or content, so that a slow start can be traced on
     * both devices: queued, offer gone, accepted, first piece sent or received, ended, and a wait
     * for the send limit.
     */
    @Volatile var note: (String) -> Unit = {}
    private val noted = HashMap<String, Int>()
    private var limitedNotedAt = 0L

    private fun step(record: TransferRecord, step: Int, what: String) {
        val key = "${record.key.transferId} $step"
        if (noted.put(key, step) == null) {
            note("${if (record.sending) "send" else "receive"} ${record.key.transferId.toString().take(6)}: $what")
        }
    }

    private fun trace() {
        val now = clock()
        for (record in store.all()) {
            // Only what is new: history is not traced after a restart.
            if (now - record.updatedAt >= QUIET_LIMIT_MS) continue
            step(record, 0, if (record.sending) "offer queued" else "offer received")
            if (!record.sending && record.state != TransferState.Offered) step(record, 1, "accepted")
            if (record.sending && record.chunkSends > 0) step(record, 2, "first piece sent")
            if (!record.sending && record.validatedCount > 0) step(record, 3, "first piece received")
            if (!record.state.open) step(record, 4, "ended: ${record.state.name}")
        }
    }

    /** Reads the stored records only, so it costs little and opens nothing. */
    fun activity(): TransferActivity {
        var sending = 0
        var receiving = 0
        var offered = 0
        var held = 0
        var paused = 0
        var moved = 0L
        val now = clock()
        for (record in store.all()) {
            if (!record.state.open) continue
            if (record.pausedByUser) {
                paused++
                continue
            }
            if (record.state == TransferState.Offered && waitsForWifi(record.key, record.size)) {
                held++
            } else if (record.state == TransferState.Offered) {
                // A queued download keeps the service too, so that it starts without the app open.
                if (record.sending && now - record.createdAt < OFFER_HOLD_MS || record.queued) offered++
            } else if (record.peerHold != FlowState.Running || record.stalledUntil != 0L ||
                waitsForWifi(record.key, record.size)
            ) {
                held++
            } else if (now - record.updatedAt < QUIET_LIMIT_MS) {
                if (record.sending) sending++ else receiving++
                moved += record.chunkSends + record.validatedCount
            }
        }
        val uploads = "packets sent $taken, not taken $refused" + (lastRefusal?.let { " (last $it)" } ?: "")
        return TransferActivity(sending, receiving, offered, moved, held, uploads, paused)
    }

    /** Accepted transfers, finished ones too. Who and what are told only with [named]. */
    fun items(named: Boolean, label: (String) -> String?): List<TransferItem> {
        val now = clock()
        val items = store.all().filter { it.state != TransferState.Offered }.mapNotNull { record ->
            val row = row(record.key) ?: return@mapNotNull null
            val part = if (record.sending) record.chunkSends else record.validatedCount.toLong()
            TransferItem(
                row.conversationId, UUID.fromString(row.messageId),
                if (named) label(row.conversationId) else null,
                if (named) row.name else null,
                record.sending,
                if (record.chunkCount > 0) (part.toFloat() / record.chunkCount).coerceIn(0f, 1f) else 0f,
                record.state,
                record.state.open && !record.pausedByUser && record.peerHold == FlowState.Running &&
                    record.stalledUntil == 0L && now - record.updatedAt < QUIET_LIMIT_MS &&
                    !waitsForWifi(record.key, record.size),
                record.reason == TransferReason.ByPeer,
                record.updatedAt,
            )
        }
        // The copies of one file for the members of a group are one line.
        return items.groupBy { Triple(it.conversationId, it.messageId, it.sending) }.values.map { copies ->
            val lead = copies.firstOrNull { it.moving } ?: copies.firstOrNull { it.state.open } ?: copies.maxBy { it.changedAtMs }
            if (copies.size == 1) lead else lead.copy(
                fraction = copies.map { it.fraction }.average().toFloat(), changedAtMs = copies.maxOf { it.changedAtMs },
            )
        }
    }

    fun linkFailed() {
        if (used()) synchronized(this) { coordinator.linkFailed() }
    }

    fun inboxEmpty() {
        if (used()) synchronized(this) { coordinator.inboxEmpty() }
    }

    fun inboxRead() {
        if (used()) synchronized(this) { coordinator.inboxRead() }
    }

    fun networkChanged() {
        pausedUntil = 0
        if (used()) synchronized(this) {
            coordinator.nudgeNow()
            history()
        }
    }

    /**
     * Learns whether the server takes packets of the size wanted, before a file is cut for it. The
     * packet is padding that the other side's transfer engine ignores, and it expires within a
     * minute. A connection too slow to deliver it in time keeps the smaller size. [length] is the
     * file's: one that only fits the larger size is worth the check in any case.
     */
    suspend fun checkPacketSize(conversationId: UUID, length: Long = 0) = checking.withLock {
        val size = server.unchecked() ?: return@withLock
        // Not worth a megabyte of mobile data, nor holding up one file after another.
        val optional = length <= (plan()?.limit?.bytes ?: 0)
        if (optional && (metered() || checkedAt != 0L && clock() - checkedAt in 0 until CHECK_AGAIN_MS)) return@withLock
        val path = outbound.transferPath(conversationId) ?: return@withLock
        val padding = FileFrame.encodeTransfer(ByteArray(limits.frameBudget().toInt()))
        val sealed = sealer.seal(path.relationshipId, padding) as? SealResult.Sealed ?: return@withLock
        if (!outbound.chargeFileSend()) return@withLock
        checkedAt = clock()
        val result = withTimeoutOrNull(CHECK_TIMEOUT_MS) {
            transport.submit(outbound.framePacket(path, sealed.envelope, CHECK_TTL_SECONDS))
        }
        if (result is TransportResult.Ok) server.packetTaken(size)
        else if ((result as? TransportResult.Failed)?.kind == TransportFailure.Oversize) server.packetRefused(size)
        note("packets of ${size / 1024} KiB: ${if (result is TransportResult.Ok) "taken" else (result as? TransportResult.Failed)?.kind ?: "too slow"}")
    }

    /** The largest file that may be offered now, or with [wanted] once the packet size is checked. */
    fun plan(wanted: Boolean = false): ChunkPlan? = (if (wanted) limits else sendLimits).chunkPlan(
        { b, c -> Capacity.maxObjectLength(b, c) ?: 0 },
        sourceCopyFree = space.availableForFiles(files.directory),
    )

    // User actions.

    /**
     * Copies [source] into app storage and offers it. The history entry, its file row and the caption
     * are committed together; a crash before the offer is repeated from them by [reconcile].
     */
    @Synchronized
    fun send(
        conversationId: UUID,
        id: UUID,
        name: String,
        mediaType: String,
        source: File,
        /** The user agreed to use mobile data for all of it. */
        mobileData: Boolean = false,
        caption: () -> Admission<MessageId>?,
    ): Admission<MessageId> {
        val path = outbound.transferPath(conversationId) ?: return rejected(ErrorCode.RouteUnavailable)
        val contact = chat.installationDao().contactByRelationship(path.relationshipId)
            ?: return rejected(ErrorCode.RouteUnavailable)
        chat.fileDao().byMessageId(id.toString()).firstOrNull()?.let {
            return if (it.name == name && it.relationshipId == path.relationshipId) Admission.Accepted(MessageId(id))
            else rejected(ErrorCode.Invalid)
        }
        val (ref, size) = when (val stored = store(source) { ref, size, sha256 ->
            when (val asked = caption()) {
                is Admission.Rejected -> asked
                else -> when (val opened = outbound.openTransfer(conversationId, id, name, sha256)) {
                    is Admission.Rejected -> opened
                    else -> {
                        chat.fileDao().save(
                            FileTransferEntity(
                                path.recipient, localIdentity(), id.toString(), contact.conversationId, path.relationshipId,
                                name, mediaType, size, sha256, "chunked/src/$ref", null, clock(),
                            ),
                        )
                        null
                    }
                }
            }
        }) {
            is Admission.Rejected -> return stored
            is Admission.Accepted -> stored.value
        }
        // Before the offer, so that nothing of it is ever held that was agreed to.
        if (mobileData) downloads.markConfirmed(scope(TransferKey(path.relationshipId, id), true))
        coordinator.send(path.relationshipId, id, ref, size)
        return Admission.Accepted(MessageId(id))
    }

    /**
     * As [send], to each member of a group, or to those in [only]. One stored copy serves all of
     * them, and each has a transfer of its own, so that nobody waits for somebody else.
     */
    @Synchronized
    fun sendToGroup(
        conversationId: UUID,
        id: UUID,
        name: String,
        mediaType: String,
        source: File,
        mobileData: Boolean = false,
        only: Set<String>? = null,
        caption: () -> Admission<MessageId>?,
    ): Admission<MessageId> {
        val messages = groups ?: return rejected(ErrorCode.Unsupported)
        val local = localIdentity()
        val conversation = conversationId.toString()
        chat.fileDao().file(local, local, id.toString())?.let {
            return if (it.name == name && it.conversationId == conversation) Admission.Accepted(MessageId(id))
            else rejected(ErrorCode.Invalid)
        }
        val stored = store(source) { ref, size, sha256 ->
            when (val asked = caption()) {
                is Admission.Rejected -> asked
                else -> when (val opened = messages.openFile(local, conversation, id, name, sha256, only)) {
                    is Admission.Rejected -> opened
                    else -> {
                        chat.fileDao().save(
                            FileTransferEntity(
                                local, local, id.toString(), conversation, GROUP_COPIES, name, mediaType, size, sha256,
                                "chunked/src/$ref", null, clock(),
                            ),
                        )
                        null
                    }
                }
            }
        }
        if (stored is Admission.Rejected) return stored
        val row = checkNotNull(chat.fileDao().file(local, local, id.toString()))
        if (mobileData) for ((_, key) in copies(row)) if (key != null) downloads.markConfirmed(scope(key, true))
        offerCopies(row)
        return Admission.Accepted(MessageId(id))
    }

    /** Offers a group's file to each member who still needs it and has no offer yet. */
    private fun offerCopies(row: FileTransferEntity) {
        for ((copy, key) in copies(row)) {
            if (key == null || copy.gone || copy.evidence >= Evidence.PeerAccepted || copy.sendStatus != SendStatus.Sending) continue
            if (store.get(key) != null || !mayWrite(key)) continue
            coordinator.send(key.context, key.transferId, checkNotNull(row.localName).substringAfterLast('/'), row.size)
        }
    }

    /**
     * Puts a file to send into app storage and commits what [commit] writes together with it. It
     * gives the stored name and size.
     */
    private fun store(
        source: File, commit: (ref: String, size: Long, sha256: String) -> Admission.Rejected?,
    ): Admission<Pair<String, Long>> {
        val size = source.length()
        val plan = plan() ?: return rejected(ErrorCode.Oversize)
        if (size <= 0 || size > plan.limit.bytes) {
            // It may fit once the server has said what it takes.
            val fits = size > 0 && server.unchecked() != null && size <= (plan(wanted = true)?.limit?.bytes ?: 0)
            return rejected(if (fits) ErrorCode.Temporary else ErrorCode.Oversize)
        }
        // A file sent again is already stored: the new entry shares that copy, which stays as long as
        // either entry refers to it.
        val stored = source.parentFile == sources
        val ref = if (stored) source.name else "s-" + UUID.randomUUID()
        val copy = File(sources, ref)
        fun drop() { if (!stored) copy.delete() }
        val sha256 = try {
            if (stored) digest(source) else copyDurably(source, copy)
        } catch (e: IOException) {
            drop()
            return rejected(ErrorCode.StorageUnavailable)
        }
        var refused: Admission.Rejected? = null
        try {
            chat.inTransaction { commit(ref, copy.length(), sha256)?.let { refused = it; throw Rollback() } }
        } catch (_: Rollback) {
            drop()
            return refused!!
        }
        return Admission.Accepted(ref to copy.length())
    }

    /** Asks for an offered file. */
    @Synchronized
    fun download(conversationId: UUID, id: UUID): Admission<Unit> {
        val row = incoming(conversationId, id) ?: return rejected(ErrorCode.Invalid)
        val key = key(row)
        val record = store.get(key) ?: return rejected(ErrorCode.Invalid)
        val chunk = maxOf(1, budget - TransferCoordinator.CHUNK_OVERHEAD)
        // Already asked for: a second tap changes nothing.
        if (record.state != TransferState.Offered && record.state.open || record.queued) return Admission.Accepted(Unit)
        if (record.state != TransferState.Offered) return rejected(ErrorCode.Invalid)
        // Destinations are sparse, so what other downloads still need is not yet taken from free space.
        val promised = store.all().filter { !it.sending && it.state.open && (it.state != TransferState.Offered || it.queued) }
            .fold(0L) { sum, it -> saturated(sum, storageNeeded(it.size, chunk)) }
        if (saturated(storageNeeded(record.size, chunk), promised) > space.availableForFiles(files.directory)) {
            return rejected(ErrorCode.StorageUnavailable)
        }
        if (!coordinator.accept(key, "r-" + UUID.randomUUID())) return rejected(ErrorCode.RouteUnavailable)
        return Admission.Accepted(Unit)
    }

    /** False when this message is not an unfinished chunked transfer. */
    @Synchronized
    fun cancel(conversationId: UUID, id: UUID, member: String? = null): Boolean {
        val row = chat.fileDao().byMessageId(id.toString()).firstOrNull { it.conversationId == conversationId.toString() }
            ?: return false
        if (row.relationshipId == GROUP_COPIES) return cancelCopies(row, member)
        val key = key(row)
        if (store.get(key)?.state?.open != true) return false
        coordinator.cancel(key)
        history()
        return true
    }

    private fun cancelCopies(row: FileTransferEntity, member: String?): Boolean {
        var any = false
        for ((copy, key) in copies(row, member)) {
            if (copy.gone || copy.evidence >= Evidence.PeerAccepted || copy.sendStatus != SendStatus.Sending) continue
            any = true
            // One that could not be offered yet has no transfer to end.
            if (key == null || store.get(key) == null) {
                update(copy) { it.copy(sendStatus = SendStatus.Failed, failureReason = "TRANSFER_" + TransferReason.ByUser.name) }
            } else {
                coordinator.cancel(key)
            }
        }
        history()
        return any
    }

    // Peer events. The acceptor has authenticated and admitted the sender.

    // The history entry is committed with the offer. Without one the message was deleted since, or
    // there were too many offers, and then the coordinator refuses it.
    // A group's offer that is not shown may be waiting for its group, or not concern it at all; it is
    // refused only when there is no room for it.
    fun offered(context: String, id: UUID, size: Long, group: ChatContent.GroupFile? = null) = event {
        val key = TransferKey(context, id)
        val shown = row(key) != null
        val refusable = group == null || groups != null && dispatch(group.groupId, context) == Dispatch.Send
        if (group != null && !shown && refusable && taken(group, context)) return@event coordinator.refuseOffer(context, id)
        if (shown || !roomForOffer(context) && refusable) {
            val new = store.get(key) == null
            coordinator.onOffer(context, id, size)
            if (new && shown) synchronized(this) { fresh += key }
        }
    }

    /** Whether this group already has a file of somebody else under the ID of an offer from [context]. */
    private fun taken(group: ChatContent.GroupFile, context: String): Boolean {
        val conversation = chat.groupDao().group(group.groupId)?.conversationId ?: return false
        return chat.fileDao().inConversation(conversation, group.messageId.toString()).any { it.relationshipId != context }
    }

    /** Held offers that could not be shown because their ID is taken. Lost if the app ends first. */
    private val unshown = ConcurrentLinkedQueue<Pair<String, UUID>>()

    /** Refuses such an offer at the next step. May be called inside a transaction. */
    internal fun refuseLater(context: String, id: UUID, group: ChatContent.GroupFile) {
        if (taken(group, context)) unshown += context to id
    }

    /** False when a further offer would be refused. Reads stored records only. */
    fun roomForOffer(context: String): Boolean {
        val pending = store.all().filter { !it.sending && it.state == TransferState.Offered }
        return pending.size < TransferCoordinator.MAX_OFFERS &&
            pending.count { it.key.context == context } < TransferCoordinator.MAX_OFFERS_PER_CONTACT
    }

    /** True when this offer was cancelled before it arrived, or has been dealt with already. */
    fun offerSettled(context: String, id: UUID) = store.get(TransferKey(context, id)) != null

    fun accepted(context: String, id: UUID, maxFrame: Long) = event {
        synchronized(this) {
            val key = TransferKey(context, id)
            val copy = copy(key)
            if (copy == null || store.get(key)?.state != TransferState.Offered) {
                coordinator.onAccept(context, id, maxFrame)
            } else {
                update(copy) { if (it.acceptedFrame == maxFrame) it else it.copy(acceptedFrame = maxFrame) }
                startTurns()
            }
        }
    }

    /**
     * Begins the copies that members asked for. A small file goes to everyone at once; of a large one
     * a single copy moves at a time, and one that is paused, stuck or silent does not keep the others.
     */
    @Synchronized
    private fun startTurns() {
        if (groups == null) return
        val now = clock()
        for (copies in chat.groupDao().askedFor(localIdentity()).groupBy { it.messageId }.values) {
            val records = copies.mapNotNull { copy -> key(copy)?.let(store::get)?.takeIf { it.sending }?.let { copy to it } }
            val waiting = records.filter { (copy, record) ->
                record.state == TransferState.Offered && !copy.paused && mayWrite(record.key) &&
                    // Without a link nothing could begin, and the turn would be lost to the others.
                    path(record.key.context) != null
            }
            if (waiting.isEmpty()) continue
            val size = waiting.first().second.size
            val busy = size > SMALL_FILE && records.any { (_, record) ->
                record.state == TransferState.Active && !record.held && (waitsForWifi(record.key, size) ||
                    now - record.updatedAt < TURN_QUIET_MS && (record.chunkCount == 0 || record.chunkSends < record.chunkCount))
            }
            if (busy) continue
            for ((copy, record) in if (size > SMALL_FILE) waiting.take(1) else waiting) {
                coordinator.onAccept(record.key.context, record.key.transferId, checkNotNull(copy.acceptedFrame))
            }
        }
    }

    fun cancelled(context: String, id: UUID) = event {
        // A cancel can overtake its offer, and is then remembered. One about a file of ours, such as
        // the refusal of a single-packet file, is no transfer and leaves nothing.
        val ownFile = chat.fileDao().byMessageId(id.toString())
            .any { it.relationshipId == context && it.senderIdentityId == localIdentity() } ||
            copy(TransferKey(context, id)) != null
        if (store.get(TransferKey(context, id)) != null || !ownFile) coordinator.onCancel(context, id)
    }

    fun flow(context: String, id: UUID, seq: Long, state: ChatContent.FileFlow.State) =
        event { coordinator.onFlow(context, id, seq, FlowState.valueOf(state.name)) }

    /**
     * Offers the file of a send that was cancelled or failed again, as a new transfer. Null when
     * this message is not such a send.
     */
    @Synchronized
    fun sendAgain(conversationId: UUID, id: UUID): Admission<MessageId>? {
        val row = chat.fileDao().byMessageId(id.toString()).firstOrNull {
            it.conversationId == conversationId.toString() && it.senderIdentityId == localIdentity()
        } ?: return null
        if (row.relationshipId == GROUP_COPIES) return sendCopiesAgain(row)
        if (store.get(TransferKey(row.relationshipId, id)) == null) return sendInPieces(row)
        val record = store.get(TransferKey(row.relationshipId, id))
            ?.takeIf { it.sending && !it.state.open && it.state != TransferState.Done } ?: return null
        val source = File(files.directory, row.localName ?: return rejected(ErrorCode.Invalid))
        if (!source.isFile) return rejected(ErrorCode.StorageUnavailable)
        check(record.key.transferId == id)
        return send(conversationId, UUID.randomUUID(), row.name, row.mediaType, source) { null }
    }

    /** As a new message, only to the members who did not get it. */
    private fun sendCopiesAgain(row: FileTransferEntity): Admission<MessageId>? {
        val without = copies(row).filter { (copy, _) ->
            !copy.gone && copy.evidence < Evidence.PeerAccepted && copy.sendStatus == SendStatus.Failed
        }.mapTo(HashSet()) { (copy, _) -> copy.member }
        if (without.isEmpty()) return null
        val source = File(files.directory, row.localName ?: return rejected(ErrorCode.Invalid))
        if (!source.isFile) return rejected(ErrorCode.StorageUnavailable)
        return sendToGroup(
            UUID.fromString(row.conversationId), UUID.randomUUID(), row.name, row.mediaType, source, only = without,
        ) { null }
    }

    /**
     * A file that went as one packet and was refused for its size goes again in pieces, as a new
     * message. Null when that is not what happened to it.
     */
    private fun sendInPieces(row: FileTransferEntity): Admission<MessageId>? {
        val messages = chat.messageDao()
        val message = messages.message(row.recipientIdentityId, row.senderIdentityId, row.messageId)
            ?.takeIf { it.failureReason == TransportFailure.Oversize.name } ?: return null
        val source = File(files.directory, row.localName ?: return null).takeIf { it.isFile } ?: return null
        val payload = FileLimits.FRAME_HEADER_BYTES + FileFrame.maxMetadataBytes(row.name, row.mediaType) + row.size
        if (!server.packetRefused(limits.accountedSize(limits.envelopeSize(payload)))) return null
        val sent = send(UUID.fromString(row.conversationId), UUID.randomUUID(), row.name, row.mediaType, source) { null }
        if (sent is Admission.Accepted) {
            messages.updateMessage(
                message.copy(failureReason = "TRANSFER_" + TransferReason.PacketSize.name, retryable = false, updatedAtMs = clock()),
            )
        }
        return sent
    }

    /** The server refused this file, which went as one packet, for its size. */
    @Synchronized
    fun packetRefused(messageId: UUID) {
        chat.fileDao().byMessageId(messageId.toString()).filter { it.senderIdentityId == localIdentity() }.forEach { sendInPieces(it) }
    }

    /** False when this message is not a transfer that can be paused or resumed. */
    @Synchronized
    fun pause(conversationId: UUID, id: UUID, pause: Boolean, member: String? = null): Boolean {
        val row = chat.fileDao().byMessageId(id.toString()).firstOrNull { it.conversationId == conversationId.toString() }
            ?: return false
        if (row.relationshipId == GROUP_COPIES) return pauseCopies(row, pause, member)
        val key = key(row)
        if (store.get(key) == null) return false
        return (if (pause) coordinator.pause(key) else coordinator.resume(key)).also { history() }
    }

    /** A copy that has not begun is only kept from beginning. */
    private fun pauseCopies(row: FileTransferEntity, pause: Boolean, member: String?): Boolean {
        var any = false
        for ((copy, key) in copies(row, member)) {
            if (copy.gone || copy.evidence >= Evidence.PeerAccepted || copy.sendStatus != SendStatus.Sending) continue
            val record = key?.let(store::get)
            val begun = record != null && record.state != TransferState.Offered
            if (begun) {
                if (if (pause) coordinator.pause(key!!) else coordinator.resume(key!!)) any = true
            } else if (copy.paused != pause) {
                any = true
            }
            if (copy.paused != (pause && !begun)) update(copy) { it.copy(paused = pause && !begun) }
        }
        startTurns()
        return any
    }

    @Synchronized
    fun frame(context: String, bytes: ByteArray) {
        // What was on its way when a group, or that member's part in it, ended is not taken any more.
        val key = coordinator.frameOf(bytes)?.let { TransferKey(context, it.first) }
        if (key != null && groupOf(key)?.let { dispatch(it, context) } == Dispatch.End) return reconcile()
        if (Meter.time("store", "-", bytes.size.toLong()) { coordinator.onFrame(context, bytes) }) Meter.time("history", "-") { history() }
    }

    /**
     * A new offer within this network's limit starts at once. On mobile data one within the Wi-Fi
     * limit is noted instead, and starts when the network allows.
     */
    @Synchronized
    private fun startFresh() {
        for (key in fresh.toList()) {
            fresh -= key
            val record = store.get(key)?.takeIf { !it.sending && it.state == TransferState.Offered } ?: continue
            val row = row(key) ?: continue
            val conversation = row.conversationId
            val limits = limitsOf(conversation)
            val mobile = metered()
            val now = record.size <= (if (mobile) limits.mobile else limits.wifi)
            if (!now && !(mobile && record.size <= limits.wifi)) continue
            // However high the limit, a file that would take much of what is free waits to be asked for.
            val promised = store.all().filter { !it.sending && it.state.open && (it.state != TransferState.Offered || it.queued) }
                .fold(0L) { sum, it -> saturated(sum, it.size) }
            if (record.size > (space.availableForFiles(files.directory) - promised) / 10) continue
            val id = scope(key, false)
            downloads.markAutomatic(id)
            if (now) download(UUID.fromString(conversation), UUID.fromString(row.messageId)) else downloads.setWaiting(id, true)
        }
    }

    /** Starts the downloads that were waiting for a network they may use. */
    @Synchronized
    private fun startWaiting() {
        for (record in store.all()) {
            if (record.sending || record.state != TransferState.Offered || !waiting(record)) continue
            if (waitsForWifi(record.key, record.size)) continue
            // Tried once: a refusal, such as for lack of space, leaves it to be asked for by hand.
            downloads.setWaiting(scope(record.key, false), false)
            val row = row(record.key) ?: continue
            download(UUID.fromString(row.conversationId), UUID.fromString(row.messageId))
        }
    }

    /** The user's choice to leave a download until Wi-Fi, whatever the limits say. */
    @Synchronized
    fun waitForWifi(conversationId: UUID, id: UUID): Admission<Unit> {
        val row = incoming(conversationId, id) ?: return rejected(ErrorCode.Invalid)
        val key = key(row)
        store.get(key)?.takeIf { it.state == TransferState.Offered } ?: return rejected(ErrorCode.Invalid)
        downloads.markAutomatic(scope(key, false))
        downloads.setWaiting(scope(key, false), true)
        return Admission.Accepted(Unit)
    }

    /**
     * True for a transfer over the mobile limit that may not go on over mobile data: a send not
     * confirmed for it, or a download that started by itself or was left for Wi-Fi.
     */
    fun waitsForWifi(key: TransferKey, size: Long): Boolean {
        if (!metered()) return false
        val record = store.get(key) ?: return false
        if (downloads.confirmed(scope(key, record.sending))) return false
        if (!record.sending && !automatic(record)) return false
        return size > limitsOf(row(key)?.conversationId ?: return false).mobile
    }

    /** An open transfer, not paused by this user, that is waiting or may have to. */
    private fun heldOnMobile(record: TransferRecord): Boolean {
        if (!record.state.open || record.pausedByUser) return false
        if (!record.sending && record.state == TransferState.Offered && !record.queued && !waiting(record)) return false
        if (downloads.confirmed(scope(record.key, record.sending)) || !record.sending && !automatic(record)) return false
        return record.size > limitsOf(row(record.key)?.conversationId ?: return false).mobile
    }

    /** The user's agreement to use mobile data for one file of one chat. */
    @Synchronized
    fun useMobileData(conversationId: UUID, id: UUID) {
        for (row in chat.fileDao().byMessageId(id.toString()).filter { it.conversationId == conversationId.toString() }) {
            val keys = if (row.relationshipId == GROUP_COPIES) copies(row).mapNotNull { it.second } else
                listOf(key(row))
            for (key in keys) store.get(key)?.let { downloads.markConfirmed(scope(key, it.sending)) }
        }
    }

    private fun limitsOf(conversation: String) =
        downloads.limits(conversation, chat.groupDao().byConversation(conversation) != null)

    private fun scope(key: TransferKey, sending: Boolean) =
        "${key.context}:${if (sending) "out" else "in"}:${key.transferId}"

    private fun automatic(record: TransferRecord) = downloads.automatic(scope(record.key, false))

    private fun waiting(record: TransferRecord) = downloads.waiting(scope(record.key, false))

    /**
     * True for a receipt about a file of ours that has not fully arrived: it says nothing yet. A
     * claim to have read it is remembered until it has.
     */
    fun holdReceipt(context: String, id: UUID, read: Boolean): Boolean {
        val key = TransferKey(context, id)
        val record = store.get(key) ?: return false
        if (!record.sending || record.state == TransferState.Done) return false
        if (read) downloads.setReadPending(scope(key, true), true)
        return true
    }

    /** An incoming file shown before it had arrived. */
    fun shownEarly(context: String, id: UUID) =
        downloads.setReadPending(scope(TransferKey(context, id), false), true)

    /** True once when a file shown before it had arrived is receipted. */
    fun takeShownEarly(context: String, id: UUID): Boolean {
        val name = scope(TransferKey(context, id), false)
        return downloads.readPending(name).also { if (it) downloads.setReadPending(name, false) }
    }

    @Synchronized
    fun wantsWifi(): Boolean = used() && store.all().any(::heldOnMobile)

    /** Such a download on a network it may use, with nothing from the other person holding it. */
    @Synchronized
    fun resumingOnWifi(): Boolean = used() && !metered() &&
        store.all().any { heldOnMobile(it) && it.peerHold == FlowState.Running }

    private fun event(block: () -> Unit) {
        block()
        history()
    }

    // Progress.

    /**
     * One step of local work and sending. Returns the pause before the next step, or null when no
     * transfer is open.
     */
    suspend fun pump(): Long? {
        if (!used() || !pumping.tryLock()) return null
        try {
            var more = false
            val open = synchronized(this) {
                startFresh()
                startWaiting()
                repeat(WORK_STEPS) { more = parts.first.work() }
                if (clock() - tickedAt !in 0 until TICK_MS) {
                    tickedAt = clock()
                    generateSequence(unshown::poll).forEach { (context, id) -> coordinator.refuseOffer(context, id) }
                    reconcile()
                    startTurns()
                    coordinator.tick()
                    stopWhenFull()
                    history()
                }
                // A finished receiver still owes nothing; a finished sender only answers frames.
                (store.all().filter { it.state.open } + store.all().filter { it.state == TransferState.Done })
                    .map { it.key.context }.distinct()
            }
            val sent = send(open)
            synchronized(this) { trace() }
            if (sent && clock() >= pausedUntil || more) return 0
            // A paused transfer needs no timer: resuming it, or the peer's word, wakes this up.
            return if (store.all().any { it.state.open && !it.pausedByUser && it.peerHold == FlowState.Running }) {
                IDLE_MS
            } else {
                null
            }
        } finally {
            pumping.unlock()
        }
    }

    /**
     * Space was checked when each download began; other things fill storage meanwhile. Downloads are
     * paused when none is left beyond the reserve, and the user resumes them.
     */
    private fun stopWhenFull() {
        val receiving = store.all().filter {
            !it.sending && !it.pausedByUser && (it.state == TransferState.Accepted || it.state == TransferState.Active)
        }
        if (receiving.isEmpty() || space.availableForFiles(files.directory) > 0) return
        note("receiving paused: storage is full")
        receiving.forEach { coordinator.pause(it.key) }
    }

    /**
     * Sends what is waiting for up to one tick. The next packet is prepared while earlier ones are
     * still uploading, with no more in memory than the device allows.
     */
    private suspend fun send(contexts: List<String>): Boolean = coroutineScope {
        val fixed = Meter.parallel
        val most = fixed ?: (limits.memoryPayloadBytes / server.current().packetBytes).coerceIn(1L, MAX_PARALLEL).toInt()
        val finished = Channel<Unit>(Channel.UNLIMITED)
        var uploading = 0
        val started = clock()
        var sent = false
        while (clock() >= pausedUntil && clock() - started in 0 until TICK_MS) {
            val full = Meter.now()
            val held = uploading >= (fixed ?: minOf(most, pace.parallel))
            while (uploading >= (fixed ?: minOf(most, pace.parallel))) {
                finished.receive()
                uploading--
            }
            if (held) Meter.mark("slot", uploading, full)
            val outgoing = synchronized(this@ChunkedTransfers) {
                if (clock() < pausedUntil) null else waiting() ?: next(contexts)
            }
            if (outgoing == null) {
                if (Meter.sink != null) store.all().filter { it.sending && it.state == TransferState.Active }.forEach {
                    Meter.mark("nothing", "$uploading:${it.chunkSends}/${it.chunkCount}", Meter.now())
                }
                break
            }
            sent = true
            uploading++
            launch {
                try {
                    val from = clock()
                    if (submit(outgoing)) pace.succeeded(clock() - from, most)
                } finally {
                    finished.trySend(Unit)
                }
            }
        }
        sent
    }

    private fun allowed(outgoing: Outgoing) =
        path(outgoing.key.context) == outgoing.path && coordinator.mayStillSend(outgoing.key, outgoing.kind)

    /** The oldest unsent packet that may still be sent; the others are dropped. */
    private fun waiting(): Outgoing? {
        while (true) {
            val outgoing = unsent.removeFirstOrNull() ?: return null
            if (allowed(outgoing)) return outgoing
        }
    }

    private fun next(contexts: List<String>): Outgoing? {
        for (context in contexts) {
            val path = path(context) ?: continue
            if (!outbound.chargeFileSend() && !(noPiecesToSend() && outbound.chargeFileControl())) {
                Meter.mark("limited", "-", Meter.now())
                if (clock() - limitedNotedAt >= QUIET_LIMIT_MS) {
                    limitedNotedAt = clock()
                    note("waiting for the send limit")
                }
                return null
            }
            val began = Meter.now()
            val frame = coordinator.poll(context)
            val read = Meter.now()
            val sealed = frame?.let { sealer.seal(context, FileFrame.encodeTransfer(it)) as? SealResult.Sealed }
            val closed = Meter.now()
            if (sealed == null) {
                outbound.refundFileSend()
                continue
            }
            val (id, kind) = coordinator.frameOf(frame) ?: continue
            return Outgoing(TransferKey(context, id), kind, path, outbound.framePacket(path, sealed.envelope)).also {
                Meter.mark("read", "$kind:${it.packet.id}", began, frame.size.toLong(), read)
                Meter.mark("seal", "$kind:${it.packet.id}", read, 0, closed)
                Meter.mark("pack", "$kind:${it.packet.id}", closed)
            }
        }
        return null
    }

    private fun noPiecesToSend() = store.all().none {
        it.sending && it.state == TransferState.Active && !it.pausedByUser && it.peerHold == FlowState.Running &&
            !waitsForWifi(it.key, it.size) && it.chunkSends < it.chunkCount
    }

    /** True when the server took the packet. */
    private suspend fun submit(outgoing: Outgoing): Boolean {
        // The last step before the network. A request already handed to it may finish.
        if (!synchronized(this) { allowed(outgoing) }) return false
        val result = Meter.time("submit", "${outgoing.kind}:${outgoing.packet.id}", outgoing.packet.base64Body.length.toLong()) { transport.submit(outgoing.packet) } as? TransportResult.Failed
        if (result == null) {
            taken++
            synchronized(this) {
                store.all().filter { it.sending && it.state == TransferState.Offered }
                    .forEach { step(it, 1, "offer sent") }
            }
            return true
        }
        refused++
        lastRefusal = result.kind.name
        when (result.kind) {
            TransportFailure.RateLimited, TransportFailure.Temporary, TransportFailure.Uncertain,
            TransportFailure.Unauthorized,
            -> {
                if (result.kind == TransportFailure.RateLimited) outbound.slowDown() else pace.failed()
                synchronized(this) { if (unsent.size < MAX_PARALLEL) unsent.addLast(outgoing) }
                pausedUntil = clock() + (result.retryAfterSeconds?.coerceIn(1, 3600)?.times(1000) ?: RETRY_MS)
            }
            TransportFailure.Oversize -> {
                if (server.packetRefused(outgoing.packet.base64Body.length + FileLimits.JSON_OVERHEAD)) prepareAgain()
            }
            // Dropped: the receiver asks again for what it lacks.
            else -> Unit
        }
        return false
    }

    /**
     * The server no longer takes packets of a size it took before. What was cut for that is offered
     * again as new messages at the smaller size; the other transfers go on.
     */
    @Synchronized
    private fun prepareAgain() {
        val most = sendLimits.frameBudget()
        for (record in store.all().filter { it.sending && it.state == TransferState.Active && it.budget > most }) {
            val row = row(record.key) ?: continue
            val source = File(sources, record.ref ?: continue)
            val copy = copy(record.key)
            // First the new one, so that the old one never counts as replaced when it is not.
            val again = if (copy != null) sendToGroup(
                UUID.fromString(row.conversationId), UUID.randomUUID(), row.name, row.mediaType, source, only = setOf(copy.member),
            ) { null } else send(UUID.fromString(row.conversationId), UUID.randomUUID(), row.name, row.mediaType, source) { null }
            coordinator.refuseSize(record.key, replaced = again is Admission.Accepted)
        }
        history()
    }

    private fun path(context: String): OutboundPath? {
        val contact = chat.installationDao().contactByRelationship(context) ?: return null
        if (contact.blocked || contact.retiredAtMs != null) return null
        return outbound.transferPath(UUID.fromString(contact.conversationId))?.takeIf { it.relationshipId == context }
    }

    /** Repairs what a crash or a change elsewhere left between history and transfer records. */
    private fun reconcile() {
        // A send interrupted after history was committed and before the offer was recorded.
        for (row in chat.fileDao().chunkedSends()) {
            val message = chat.messageDao().message(row.recipientIdentityId, row.senderIdentityId, row.messageId)
            if (message?.sendStatus != SendStatus.Sending) continue
            if (row.relationshipId == GROUP_COPIES) {
                if (groups != null) offerCopies(row)
                continue
            }
            val key = TransferKey(row.relationshipId, UUID.fromString(row.messageId))
            if (store.get(key) == null) {
                coordinator.send(key.context, key.transferId, checkNotNull(row.localName).substringAfterLast('/'), row.size)
            }
        }
        // One that waited for its group, or was cut off between its history entry and its record.
        if (groups != null) for (row in chat.fileDao().unrecordedGroupOffers(localIdentity())) {
            val key = key(row)
            if (!mayWrite(key) || !roomForOffer(key.context)) continue
            coordinator.onOffer(key.context, key.transferId, row.size)
            fresh += key
        }
        val dao = chat.installationDao()
        for (record in store.all().filter { it.state.open }) {
            val contact = dao.contactByRelationship(record.key.context)
            if (contact == null || contact.blocked || contact.retiredAtMs != null) {
                coordinator.dropContact(record.key.context)
            } else if (row(record.key) == null || groupOf(record.key)?.let { dispatch(it, record.key.context) } == Dispatch.End) {
                // Deleted here, or its group or that member's part in it is over.
                coordinator.cancel(record.key)
            }
        }
    }

    /** Writes the state of each transfer into its history entry. */
    private fun history() {
        for (record in store.all()) {
            val row = row(record.key) ?: continue
            if (row.relationshipId == GROUP_COPIES) {
                copyHistory(record)
                continue
            }
            val messages = chat.messageDao()
            val message = messages.message(row.recipientIdentityId, row.senderIdentityId, row.messageId) ?: continue
            if (!record.sending && record.state == TransferState.Done && row.localName == null) {
                chat.fileDao().save(row.copy(localName = "chunked/obj/${record.ref}"))
            }
            if (!record.sending) continue
            val updated = when (record.state) {
                TransferState.Done -> message.copy(
                    evidence = if (message.evidence == Evidence.Read || downloads.readPending(scope(record.key, true))) {
                        Evidence.Read
                    } else {
                        Evidence.PeerAccepted
                    },
                    sendStatus = SendStatus.Settled, failureReason = null,
                )
                TransferState.Failed, TransferState.Cancelled -> message.copy(
                    sendStatus = SendStatus.Failed, failureReason = "TRANSFER_" + record.reason?.name,
                )
                else -> continue
            }
            if (updated != message) messages.updateMessage(updated.copy(updatedAtMs = clock()))
        }
    }

    /** The state of one member's copy; the message's own state follows from all of them. */
    private fun copyHistory(record: TransferRecord) {
        val copy = copy(record.key) ?: return
        when (record.state) {
            TransferState.Done -> update(copy) {
                val read = it.evidence == Evidence.Read || downloads.readPending(scope(record.key, true))
                it.copy(
                    evidence = if (read) Evidence.Read else Evidence.PeerAccepted, sendStatus = SendStatus.Settled,
                    failureReason = null, gone = false,
                )
            }
            TransferState.Failed, TransferState.Cancelled -> update(copy) {
                if (it.gone || it.evidence >= Evidence.PeerAccepted) it else {
                    it.copy(sendStatus = SendStatus.Failed, failureReason = "TRANSFER_" + record.reason?.name)
                }
            }
            else -> Unit
        }
    }

    /** Changes one member's copy as it stands now, and with it what the message says. */
    private fun update(copy: GroupDeliveryEntity, change: (GroupDeliveryEntity) -> GroupDeliveryEntity) = chat.inTransaction {
        val current = chat.groupDao().delivery(copy.member, copy.messageId) ?: return@inTransaction
        val next = change(current)
        if (next != current) chat.saveDelivery(next.copy(updatedAtMs = clock()))
    }

    /** The file of a transfer. In a direct chat its ID is the message's, in a group one of its own. */
    private fun row(key: TransferKey): FileTransferEntity? {
        val id = key.transferId.toString()
        return chat.fileDao().byMessageId(id).firstOrNull { it.relationshipId == key.context && it.transferId == null }
            ?: chat.fileDao().byTransferId(id).firstOrNull { it.relationshipId == key.context }
            ?: copy(key)?.let { chat.fileDao().file(it.localIdentity, it.localIdentity, it.messageId) }
                ?.takeIf { it.relationshipId == GROUP_COPIES }
    }

    /** The copy of an own group file that [key] carries, if it is one. */
    private fun copy(key: TransferKey): GroupDeliveryEntity? {
        val member = chat.installationDao().contactByRelationship(key.context)?.activeIdentityId ?: return null
        return chat.groupDao().deliveryByTransfer(member, key.transferId.toString())?.takeIf { it.localIdentity == localIdentity() }
    }

    private fun key(row: FileTransferEntity) =
        TransferKey(row.relationshipId, UUID.fromString(row.transferId ?: row.messageId))

    private fun key(copy: GroupDeliveryEntity): TransferKey? {
        val relationship = chat.installationDao().contactByActiveIdentity(copy.member)?.relationshipId ?: return null
        return TransferKey(relationship, UUID.fromString(copy.transferId ?: return null))
    }

    /** Every member's copy of an own group file, or the one of [member], with its transfer's key. */
    private fun copies(row: FileTransferEntity, member: String? = null): List<Pair<GroupDeliveryEntity, TransferKey?>> =
        chat.groupDao().deliveries(localIdentity(), row.messageId)
            .filter { member == null || it.member == member }.map { it to key(it) }

    /** The group a transfer belongs to; null for one of a direct chat. */
    private fun groupOf(key: TransferKey): String? =
        row(key)?.let { chat.groupDao().byConversation(it.conversationId) }?.groupId

    private fun dispatch(groupId: String, context: String): Dispatch {
        if (groups == null) return Dispatch.Hold
        val member = chat.installationDao().contactByRelationship(context)?.activeIdentityId ?: return Dispatch.End
        return chat.groupDispatch(groupId, member)
    }

    private fun mayWrite(key: TransferKey): Boolean =
        groupOf(key)?.let { dispatch(it, key.context) == Dispatch.Send } ?: true

    private fun incoming(conversationId: UUID, id: UUID): FileTransferEntity? =
        chat.fileDao().byMessageId(id.toString())
            .firstOrNull { it.conversationId == conversationId.toString() && it.recipientIdentityId == localIdentity() }

    /** Whether a received file is complete and its history entry does not say so yet. */
    private fun unnamed(record: TransferRecord) = row(record.key)?.let { it.localName == null } == true

    /** Deletes files that no history entry and no open transfer refers to. */
    @Synchronized
    fun sweep() {
        if (!used()) return
        chat.inTransaction {
            // A file can be complete before its history entry names it.
            history()
            val kept = chat.fileDao().localNames().toHashSet()
            for (record in store.all().filter { it.ref != null && (it.state.open || it.state == TransferState.Done && !it.sending && unnamed(it)) }) {
                kept += "chunked/${if (record.sending) "src" else "obj"}/${record.ref}"
            }
            for (directory in listOf(sources, objects)) {
                directory.listFiles()?.filter { "chunked/${directory.name}/${it.name}" !in kept }?.forEach { it.delete() }
            }
        }
    }

    private val controls = object : TransferControls {
        override fun waiting(key: TransferKey): Boolean =
            store.get(key)?.let { waitsForWifi(key, it.size) } == true

        override fun mayWrite(key: TransferKey) = this@ChunkedTransfers.mayWrite(key)

        override fun announced(key: TransferKey) = downloads.announced(scope(key, true))

        override fun announce(key: TransferKey, waiting: Boolean) =
            downloads.setAnnounced(scope(key, true), waiting)

        override fun peerAllowed(context: String) = path(context) != null

        override fun shown(key: TransferKey) = row(key) != null

        override fun offer(key: TransferKey, size: Long) {
            val row = row(key) ?: return
            // The offer says which chat the file belongs to; without its group it is not made at all.
            val group = if (row.relationshipId != GROUP_COPIES) null else copy(key)?.let {
                ChatContent.GroupFile(it.groupId, UUID.fromString(it.messageId))
            } ?: return
            control(key, "offer", ChatContent.FileOffer(key.transferId, row.name, row.mediaType, size, group))
        }

        override fun accept(key: TransferKey, maxFrame: Long) =
            control(key, "accept", ChatContent.FileAccept(key.transferId, maxFrame))

        override fun cancel(key: TransferKey) =
            control(key, "cancel", ChatContent.FileCancel(key.transferId, ChatContent.FileCancel.Reason.Cancelled))

        override fun flow(key: TransferKey, state: FlowState, seq: Long) {
            val contact = chat.installationDao().contactByRelationship(key.context) ?: return
            // Its own subject per change: a newer one must not be swallowed by an unsent older one.
            val content = ChatContent.FileFlow(key.transferId, seq, ChatContent.FileFlow.State.valueOf(state.name))
            outbound.control(UUID.fromString(contact.conversationId), "flow$seq:${key.transferId}", content)
        }

        private fun control(key: TransferKey, type: String, content: ChatContent) {
            val contact = chat.installationDao().contactByRelationship(key.context) ?: return
            outbound.control(UUID.fromString(contact.conversationId), "$type:${key.transferId}", content)
        }
    }

    /** A sender's copy stays with its history entry; only a partial download is removed. */
    private val discard = TransferFiles { ref, sending -> if (!sending) File(objects, ref).delete() }

    private val store = object : TransferStore {
        override fun get(key: TransferKey) =
            chat.transferDao().transfer(key.context, key.transferId.toString())?.let(::record)

        override fun all() = chat.transferDao().all().map(::record)

        override fun put(record: TransferRecord) = with(record) {
            chat.transferDao().save(
                ChunkTransferEntity(
                    key.context, key.transferId.toString(), sending, state.name, size, ref, createdAt, updatedAt,
                    reason?.name, chunkCount, validatedCount, chunkSize, budget, chunkSends, engineFailure?.name, cleanup,
                    pausedByUser, peerHold.name, flowSeq, peerFlowSeq, stalls, stalledUntil,
                ),
            )
        }

        override fun delete(key: TransferKey) = chat.transferDao().delete(key.context, key.transferId.toString())
    }

    private fun record(row: ChunkTransferEntity) = TransferRecord(
        TransferKey(row.context, UUID.fromString(row.transferId)), row.sending, TransferState.valueOf(row.state),
        row.size, row.ref, row.createdAtMs, row.updatedAtMs, row.reason?.let(TransferReason::valueOf),
        row.chunkCount, row.validatedCount, row.chunkSize, row.budget, row.chunkSends,
        row.engineFailure?.let(us.voidpoint.arqs.chat.files.transfer.EngineFailure::valueOf), row.cleanup,
        row.pausedByUser, FlowState.valueOf(row.peerHold), row.flowSeq, row.peerFlowSeq, row.stalls, row.stalledUntil,
    )

    private fun digest(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return hex(digest)
    }

    private fun hex(digest: MessageDigest) = digest.digest().joinToString("") { "%02x".format(it) }

    private fun copyDurably(from: File, to: File): String {
        sources.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256")
        from.inputStream().use { input ->
            FileOutputStream(to).use { out ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                    out.write(buffer, 0, n)
                }
                out.fd.sync()
            }
        }
        return hex(digest)
    }

    private fun saturated(a: Long, b: Long) = if (b > Long.MAX_VALUE - a) Long.MAX_VALUE else a + b

    private fun rejected(code: ErrorCode) = Admission.Rejected(ChatError(code, false, NextAction.None))

    private class Rollback : RuntimeException()

    private companion object {
        const val MAX_PARALLEL = 8L
        /** A group file up to this size goes to every member at once. */
        const val SMALL_FILE = 5L shl 20
        /** A copy that has not moved for this long gives up its turn. */
        const val TURN_QUIET_MS = 60_000L
        const val WORK_STEPS = 64
        const val TICK_MS = 1_000L
        const val IDLE_MS = 500L
        const val RETRY_MS = 15_000L
        const val CHECK_TIMEOUT_MS = 10_000L
        const val CHECK_TTL_SECONDS = 60
        const val CHECK_AGAIN_MS = 10L * 60 * 1000
    }
}
