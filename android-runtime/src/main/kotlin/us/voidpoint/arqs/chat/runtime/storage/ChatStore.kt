package us.voidpoint.arqs.chat.runtime.storage

import android.database.sqlite.SQLiteConstraintException
import androidx.sqlite.db.SupportSQLiteDatabase
import java.util.UUID
import java.util.concurrent.Callable
import us.voidpoint.arqs.e2ee.android.TransactionRunner

object StorageLimits {
    const val MAX_QUARANTINE_ENTRIES: Int = 64
    const val MAX_QUARANTINE_BYTES: Int = 1024 * 1024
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
}

class ChatStore(private val database: ChatDatabase) {
    private val app: AppDao get() = database.installationDao()
    private val messages: MessageDao get() = database.messageDao()
    private val outbox: OutboxDao get() = database.outboxDao()
    private val transport: TransportDao get() = database.transportDao()

    fun <T> inTransaction(block: () -> T): T = database.runInTransaction(Callable(block))

    fun <T> inTransactionCallable(body: Callable<T>): T = database.runInTransaction(body)

    fun supportDatabase(): SupportSQLiteDatabase = database.openHelper.writableDatabase

    fun e2eeTransactionRunner(): TransactionRunner = object : TransactionRunner {
        override fun <T> runInTransaction(body: Callable<T>): T = database.runInTransaction(body)
    }

    fun installation(): InstallationEntity? = app.installation()

    fun installationDao(): AppDao = app

    fun messageDao(): MessageDao = messages

    fun outboxDao(): OutboxDao = outbox

    fun transportDao(): TransportDao = transport

    fun newId(): String = UUID.randomUUID().toString()

    /**
     * Inserts an accepted inbound message and its identity-scoped dedup marker atomically.
     *
     * Call this inside [inTransaction] (or inside the upstream E2EE acceptance transaction that
     * uses [e2eeTransactionRunner]); it does not open a nested transaction. A tombstone wins over
     * dedup: a deleted message is never resurrected. Same sender/recipient/ID with the same content
     * digest is a duplicate; a different digest is a conflict and never overwrites the original.
     */
    fun insertMessageIfAbsent(
        recipientIdentityId: String,
        message: IncomingMessage,
    ): MessageInsertion {
        val tombstone = messages.tombstone(message.senderIdentityId, message.messageId)
        if (tombstone != null) return MessageInsertion.Tombstoned(tombstone)

        val existing = messages.dedup(recipientIdentityId, message.senderIdentityId, message.messageId)
        if (existing != null) {
            return if (existing.contentDigest == message.contentDigest) {
                MessageInsertion.Duplicate
            } else {
                MessageInsertion.Conflict(existing)
            }
        }

        val dedup = MessageDedupEntity(
            recipientIdentityId = recipientIdentityId,
            senderIdentityId = message.senderIdentityId,
            messageId = message.messageId,
            contentDigest = message.contentDigest,
            localOrder = 0L,
            createdAtMs = message.acceptedAtMs,
        )
        try {
            messages.insertDedup(dedup)
        } catch (e: SQLiteConstraintException) {
            val raced = messages.dedup(recipientIdentityId, message.senderIdentityId, message.messageId)
            return when {
                raced == null -> throw e
                raced.contentDigest == message.contentDigest -> MessageInsertion.Duplicate
                else -> MessageInsertion.Conflict(raced)
            }
        }

        messages.insertMessage(
            MessageEntity(
                localOrder = 0L,
                messageId = message.messageId,
                conversationId = message.conversationId,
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
        val stored = messages.message(message.senderIdentityId, message.messageId)
            ?: error("inserted message is not readable")
        return MessageInsertion.Inserted(stored.localOrder)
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
        val current = messages.messageByOrder(localOrder) ?: return null
        val advanced = evidence.evidenceRank() > current.evidence.evidenceRank()
        val merged = current.copy(
            evidence = if (advanced) evidence else current.evidence,
            sendStatus = sendStatus ?: current.sendStatus,
            retryable = retryable ?: current.retryable,
            failureReason = failureReason ?: current.failureReason,
            updatedAtMs = if (advanced) updatedAtMs else maxOf(current.updatedAtMs, updatedAtMs),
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
        val attempt = outbox.attempts(outboxId).firstOrNull { it.attemptNumber == attemptNumber }
            ?: return null
        val accepted = evidence != null
        val mergedAttempt = attempt.copy(
            acceptanceEvidence = if (evidence != null) maxEvidence(attempt.acceptanceEvidence, evidence) else attempt.acceptanceEvidence,
            errorCode = if (accepted) null else (errorCode ?: attempt.errorCode),
            errorMessage = if (accepted) null else (errorMessage ?: attempt.errorMessage),
            terminal = terminal,
        )
        outbox.updateAttempt(mergedAttempt)

        val item = outbox.outbox(outboxId) ?: return mergedAttempt
        val state = when {
            terminal -> OutboxState.Terminal
            evidence != null -> OutboxState.Sent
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
        return try {
            outbox.insertReceiptIntent(intent)
            intent
        } catch (e: SQLiteConstraintException) {
            outbox.receiptIntentFor(recipientIdentityId, kind.name, targetMessageId)
                ?: throw e
        }
    }

    /**
     * Evicts expired or terminal quarantine rows, then enforces the bounded entry/byte budget.
     * Call inside a transaction. Capacity overflow after cleanup raises
     * [QuarantineCapacityException] and inserts nothing.
     */
    fun addQuarantine(entity: QuarantineEntity, nowMs: Long): QuarantineEntity {
        cleanupQuarantine(nowMs, StorageLimits.MAX_QUARANTINE_ENTRIES)
        val stats = transport.quarantineStats()
        if (stats.count >= StorageLimits.MAX_QUARANTINE_ENTRIES ||
            stats.bytes + entity.sizeBytes > StorageLimits.MAX_QUARANTINE_BYTES
        ) {
            throw QuarantineCapacityException(
                "quarantine budget exceeded: ${stats.count} rows/${stats.bytes} bytes",
            )
        }
        transport.insertQuarantine(entity)
        return entity
    }

    /** Deletes expired/terminal quarantine rows and returns the number removed. Call in a transaction. */
    fun cleanupQuarantine(nowMs: Long, limit: Int = StorageLimits.MAX_QUARANTINE_ENTRIES): Int {
        val expired = transport.expiredOrTerminal(nowMs, limit)
        if (expired.isEmpty()) return 0
        return transport.deleteQuarantine(expired.map { it.id })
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