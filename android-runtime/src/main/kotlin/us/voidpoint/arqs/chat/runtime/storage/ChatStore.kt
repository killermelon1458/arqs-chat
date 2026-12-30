package us.voidpoint.arqs.chat.runtime.storage

import androidx.sqlite.db.SupportSQLiteDatabase
import java.util.UUID
import java.util.concurrent.Callable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import us.voidpoint.arqs.e2ee.android.TransactionRunner
import us.voidpoint.arqs.chat.files.FileLimits

object StorageLimits {
    const val MAX_QUARANTINE_ENTRIES: Int = 64
    const val MAX_QUARANTINE_BYTES: Int = 1024 * 1024

    /**
     * Rows with this ID prefix hold ciphertext from paired peers that cannot be accepted yet: the
     * contact is unpublished or unverified, or its route is not usable. They are bounded
     * apart from the other quarantine rows, per relationship and in total, and generic expiry
     * queries skip them.
     */
    const val HELD_PREFIX: String = "held:"
    const val MAX_HELD_ENTRIES: Int = 1024
    const val MAX_HELD_BYTES: Int = 32 * 1024 * 1024
    const val MAX_HELD_ENTRIES_PER_RELATIONSHIP: Int = 256
    /** At least the in-flight cap of files, at the default packet limit. */
    val MAX_HELD_BYTES_PER_RELATIONSHIP: Int =
        FileLimits().heldBytesPerRelationship(8L * 1024 * 1024).toInt()
}

class QuarantineCapacityException(message: String) : IllegalStateException(message)

data class IncomingMessage(
    val messageId: String,
    val conversationId: String,
    val senderIdentityId: String,
    val direction: Direction,
    val contentType: String,
    val content: String,
    val contentDigest: String,
    val replyToId: String?,
    val senderTimestampMs: Long,
    val evidence: Evidence,
    val sendStatus: SendStatus?,
    val retryable: Boolean,
    val failureReason: String?,
    val acceptedAtMs: Long,
    val updatedAtMs: Long,
)

sealed interface MessageInsertion {
    data class Inserted(val localOrder: Long) : MessageInsertion

    data object Duplicate : MessageInsertion

    data class Tombstoned(val tombstone: MessageTombstoneEntity) : MessageInsertion

    data class Conflict(val existing: MessageDedupEntity) : MessageInsertion

    /** A group text waiting to be shown has this ID with other content. */
    data object Reserved : MessageInsertion
}

class ChatStore(private val database: ChatDatabase) {
    private val app: AppDao get() = database.installationDao()
    private val messages: MessageDao get() = database.messageDao()
    private val outbox: OutboxDao get() = database.outboxDao()
    private val transport: TransportDao get() = database.transportDao()
    private val pairingSessions: PairingSessionDao get() = database.pairingSessionDao()

    fun <T> inTransaction(block: () -> T): T = database.runInTransaction(Callable(block))

    fun <T> inTransactionCallable(body: Callable<T>): T = database.runInTransaction(body)

    /** Emits once when collected and again after any committed write to one of [tables]. */
    fun changes(vararg tables: String): Flow<Unit> =
        database.invalidationTracker.createFlow(*tables, emitInitialState = true).map { }

    fun supportDatabase(): SupportSQLiteDatabase = database.openHelper.writableDatabase

    fun e2eeTransactionRunner(): TransactionRunner = object : TransactionRunner {
        override fun <T> runInTransaction(body: Callable<T>): T = database.runInTransaction(body)
    }

    fun installation(): InstallationEntity? = app.installation()

    fun installationDao(): AppDao = app

    fun messageDao(): MessageDao = messages

    fun outboxDao(): OutboxDao = outbox

    fun transportDao(): TransportDao = transport

    fun fileDao(): FileDao = database.fileDao()
    fun transferDao() = database.transferDao()
    fun groupDao(): GroupDao = database.groupDao()
    fun linkFixDao(): LinkFixDao = database.linkFixDao()
    fun reactionDao(): ReactionDao = database.reactionDao()

    fun pairingSessionDao(): PairingSessionDao = pairingSessions

    fun newId(): String = UUID.randomUUID().toString()

    /**
     * Inserts an accepted inbound message and its identity-scoped dedup marker atomically.
     *
     * Call this inside [inTransaction] (or inside the upstream E2EE acceptance transaction that
     * uses [e2eeTransactionRunner]); it does not open a nested transaction. A tombstone wins over
     * dedup: a deleted message is never resurrected. Same sender/recipient/ID with the same content
     * digest is a duplicate; a different digest is a conflict and never overwrites the original.
     */
    /** True when a group text waiting to be shown already has this ID, with other content. */
    fun heldForAnother(sender: String, messageId: String, digest: String): Boolean =
        database.groupDao().event(sender, messageId)?.let { it.isText && it.digest != digest } == true

    fun insertMessageIfAbsent(
        recipientIdentityId: String,
        message: IncomingMessage,
    ): MessageInsertion {
        check(database.inTransaction()) { "Message admission requires the caller's transaction" }
        if (message.direction == Direction.Incoming &&
            heldForAnother(message.senderIdentityId, message.messageId, message.contentDigest)
        ) return MessageInsertion.Reserved
        val tombstone = messages.tombstone(recipientIdentityId, message.senderIdentityId, message.messageId)
        if (tombstone != null) return MessageInsertion.Tombstoned(tombstone)

        val existing = messages.dedup(recipientIdentityId, message.senderIdentityId, message.messageId)
        if (existing != null) {
            return if (existing.contentDigest == message.contentDigest) {
                MessageInsertion.Duplicate
            } else {
                MessageInsertion.Conflict(existing)
            }
        }

        val localOrder = messages.insertMessage(
            MessageEntity(
                localOrder = 0L,
                messageId = message.messageId,
                conversationId = message.conversationId,
                recipientIdentityId = recipientIdentityId,
                senderIdentityId = message.senderIdentityId,
                direction = message.direction,
                contentType = message.contentType,
                content = message.content,
                contentDigest = message.contentDigest,
                replyToId = message.replyToId,
                senderTimestampMs = message.senderTimestampMs,
                evidence = message.evidence,
                sendStatus = message.sendStatus,
                retryable = message.retryable,
                failureReason = message.failureReason,
                acceptedAtMs = message.acceptedAtMs,
                updatedAtMs = message.updatedAtMs,
            ),
        )
        messages.insertDedup(MessageDedupEntity(
            recipientIdentityId = recipientIdentityId,
            senderIdentityId = message.senderIdentityId,
            messageId = message.messageId,
            contentDigest = message.contentDigest,
            localOrder = localOrder,
            createdAtMs = message.acceptedAtMs,
        ))
        return MessageInsertion.Inserted(localOrder)
    }

    /**
     * Monotonically advances message evidence and status. Call inside a transaction; the stored
     * evidence is never downgraded by a later, older observation.
     */
    fun recordEvidence(
        localOrder: Long,
        evidence: Evidence,
        updatedAtMs: Long,
        sendStatus: SendStatus? = null,
        retryable: Boolean? = null,
        failureReason: String? = null,
    ): MessageEntity? {
        check(database.inTransaction()) { "Evidence updates require the caller's transaction" }
        val current = messages.messageByOrder(localOrder) ?: return null
        val advanced = evidence.evidenceRank() > current.evidence.evidenceRank()
        val applyStatus = updatedAtMs >= current.updatedAtMs && evidence.evidenceRank() >= current.evidence.evidenceRank()
        val merged = current.copy(
            evidence = if (advanced) evidence else current.evidence,
            sendStatus = if (applyStatus) sendStatus ?: current.sendStatus else current.sendStatus,
            retryable = if (applyStatus) retryable ?: current.retryable else current.retryable,
            failureReason = if (applyStatus) failureReason ?: current.failureReason else current.failureReason,
            updatedAtMs = maxOf(current.updatedAtMs, updatedAtMs),
        )
        messages.updateMessage(merged)
        return merged
    }

    /**
     * Records transport acceptance for an existing attempt and advances the outbox item. Call
     * inside a transaction. Acceptance evidence is monotonic; a terminal outcome is retained.
     */
    fun recordOutboxAcceptance(
        outboxId: String,
        attemptNumber: Int,
        evidence: Evidence?,
        updatedAtMs: Long,
        errorCode: String? = null,
        errorMessage: String? = null,
        terminal: Boolean = false,
    ): OutboxAttemptEntity? {
        check(database.inTransaction()) { "Outbox updates require the caller's transaction" }
        val attempt = outbox.attempt(outboxId, attemptNumber)
            ?: return null
        val mergedEvidence = evidence?.let { maxEvidence(attempt.acceptanceEvidence, it) } ?: attempt.acceptanceEvidence
        val accepted = mergedEvidence != null
        val mergedAttempt = attempt.copy(
            acceptanceEvidence = mergedEvidence,
            errorCode = if (accepted) null else (errorCode ?: attempt.errorCode),
            errorMessage = if (accepted) null else (errorMessage ?: attempt.errorMessage),
            terminal = attempt.terminal || terminal,
        )
        outbox.updateAttempt(mergedAttempt)

        val item = outbox.outbox(outboxId) ?: return mergedAttempt
        if (item.state == OutboxState.Terminal || updatedAtMs < item.updatedAtMs ||
            outbox.latestAttemptNumber(outboxId) != attemptNumber
        ) return mergedAttempt

        val state = when {
            terminal -> OutboxState.Terminal
            accepted -> OutboxState.Sent
            else -> item.state
        }
        val mergedItem = item.copy(
            state = state,
            lastError = if (accepted) null else (errorCode ?: item.lastError),
            terminalReason = if (terminal) (errorCode ?: item.terminalReason) else item.terminalReason,
            updatedAtMs = updatedAtMs,
        )
        outbox.updateOutbox(mergedItem)
        return mergedAttempt
    }

    /**
     * Creates a receipt intent at most once per recipient, receipt kind and target message. Call
     * inside a transaction so it can share the acceptance transaction.
     */
    fun recordReceiptIntentIfAbsent(
        id: String,
        recipientIdentityId: String,
        kind: ReceiptKind,
        targetMessageId: String,
        conversationId: String,
        nowMs: Long,
    ): ReceiptIntentEntity {
        check(database.inTransaction()) { "Receipt intent requires the caller's transaction" }
        val existing = outbox.receiptIntentFor(recipientIdentityId, kind.name, targetMessageId)
        if (existing != null) return existing
        val intent = ReceiptIntentEntity(
            id = id,
            recipientIdentityId = recipientIdentityId,
            kind = kind,
            targetMessageId = targetMessageId,
            conversationId = conversationId,
            state = ReceiptState.Pending,
            attemptCount = 0,
            nextAttemptAtMs = null,
            lastError = null,
            terminalReason = null,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
        )
        outbox.insertReceiptIntent(intent)
        return intent
    }

    /** Admit exact ciphertext without deleting or extending existing custody records. */
    fun addQuarantine(entity: QuarantineEntity, nowMs: Long): QuarantineEntity {
        check(database.inTransaction()) { "Quarantine admission requires the caller's transaction" }
        require(entity.envelope.isNotEmpty() && entity.sizeBytes == entity.envelope.size)
        require(!entity.id.startsWith(StorageLimits.HELD_PREFIX)) { "Held custody is admitted by addHeld" }
        transport.quarantine(entity.id)?.let { current ->
            require(current.envelope.contentEquals(entity.envelope)) { "Quarantine identity conflict" }
            return current
        }
        require(entity.receivedAtMs <= nowMs && nowMs < entity.deadlineMs)
        val stats = transport.quarantineStats()
        if (stats.count >= StorageLimits.MAX_QUARANTINE_ENTRIES ||
            entity.envelope.size > StorageLimits.MAX_QUARANTINE_BYTES - stats.bytes
        ) {
            throw QuarantineCapacityException(
                "quarantine budget exceeded: ${stats.count} rows/${stats.bytes} bytes",
            )
        }
        transport.insertQuarantine(entity)
        return entity
    }

    /**
     * Admits held ciphertext within the per-relationship and total bounds. False when it does not
     * fit; nothing is ever evicted for it. An already held ID is kept as it is.
     */
    fun addHeld(entity: QuarantineEntity): Boolean {
        check(database.inTransaction()) { "Quarantine admission requires the caller's transaction" }
        require(entity.id.startsWith(StorageLimits.HELD_PREFIX) && entity.sizeBytes == entity.envelope.size)
        val relationship = requireNotNull(entity.relationshipId)
        if (transport.quarantine(entity.id) != null) return true
        val held = transport.heldQuarantine()
        val own = held.filter { it.relationshipId == relationship }
        if (held.size >= StorageLimits.MAX_HELD_ENTRIES ||
            own.size >= StorageLimits.MAX_HELD_ENTRIES_PER_RELATIONSHIP ||
            held.sumOf { it.sizeBytes } + entity.sizeBytes > StorageLimits.MAX_HELD_BYTES ||
            own.sumOf { it.sizeBytes } + entity.sizeBytes > StorageLimits.MAX_HELD_BYTES_PER_RELATIONSHIP
        ) {
            return false
        }
        transport.insertQuarantine(entity)
        return true
    }

    /** Candidates for custody policy review. Expiry alone does not authorize deletion. */
    fun expiredQuarantine(nowMs: Long): List<QuarantineEntity> =
        transport.expiredQuarantine(nowMs, StorageLimits.MAX_QUARANTINE_ENTRIES)

    /** Call in the custody transaction after the caller establishes safe release of each ID. */
    fun removeReleasedQuarantine(ids: List<String>): Int {
        check(database.inTransaction()) { "Quarantine release requires the caller's transaction" }
        require(ids.size <= StorageLimits.MAX_QUARANTINE_ENTRIES)
        return if (ids.isEmpty()) 0 else transport.deleteQuarantine(ids)
    }
}

private fun maxEvidence(left: Evidence?, right: Evidence): Evidence =
    if (left == null) right else if (right.evidenceRank() >= left.evidenceRank()) right else left

private fun Evidence.evidenceRank(): Int = when (this) {
    Evidence.Queued -> 0
    Evidence.ServerAccepted -> 1
    Evidence.PeerAccepted -> 2
    Evidence.Read -> 3
}