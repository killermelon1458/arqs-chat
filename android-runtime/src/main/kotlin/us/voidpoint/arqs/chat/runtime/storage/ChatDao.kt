package us.voidpoint.arqs.chat.runtime.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

data class MessageKeyRow(
    val recipientIdentityId: String,
    val senderIdentityId: String,
    val messageId: String,
    val direction: Direction,
    val localOrder: Long,
    val acceptedAtMs: Long,
)

data class UnreadRow(
    val localOrder: Long,
    val messageId: String,
    val senderIdentityId: String,
    val updatedAtMs: Long,
    val failureReason: String?,
)

data class OutboxKey(val conversationId: String?, val dedupeKey: String)

data class QueuedText(val id: String, val key: String)

@Dao
interface AppDao {
    @Query("SELECT * FROM installation WHERE id = 1")
    fun installation(): InstallationEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertInstallation(entity: InstallationEntity)

    @Update
    fun updateInstallation(entity: InstallationEntity): Int

    @Query("SELECT * FROM contact WHERE id = :id")
    fun contact(id: String): ContactEntity?

    @Query("SELECT * FROM contact WHERE activeIdentityId = :identityId LIMIT 1")
    fun contactByActiveIdentity(identityId: String): ContactEntity?

    @Query("SELECT * FROM contact WHERE relationshipId = :relationshipId LIMIT 1")
    fun contactByRelationship(relationshipId: String): ContactEntity?

    @Query("SELECT * FROM contact WHERE blocked = 1 OR retiredAtMs IS NOT NULL ORDER BY updatedAtMs DESC, id ASC")
    fun blockedOrRemoved(): List<ContactEntity>

    @Query("SELECT * FROM contact WHERE retiredAtMs IS NULL ORDER BY updatedAtMs DESC, id ASC")
    fun activeContacts(): List<ContactEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertContact(entity: ContactEntity)

    @Update
    fun updateContact(entity: ContactEntity): Int

    @Query(
        "UPDATE contact SET activeIdentityId = NULL, retiredAtMs = :retiredAtMs, updatedAtMs = :updatedAtMs, " +
            "receivedAvatarRef = NULL, receivedAvatarRevision = 0 " +
            "WHERE id = :id AND activeIdentityId IS NOT NULL",
    )
    fun retireContact(id: String, retiredAtMs: Long, updatedAtMs: Long): Int

    @Query("SELECT * FROM conversation WHERE id = :id")
    fun conversation(id: String): ConversationEntity?

    @Query("SELECT * FROM conversation WHERE contactId = :contactId LIMIT 1")
    fun conversationByContact(contactId: String): ConversationEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertConversation(entity: ConversationEntity)

    @Update
    fun updateConversation(entity: ConversationEntity): Int

    @Query(
        "UPDATE conversation SET draft = :draft, draftReplyToId = :draftReplyToId, updatedAtMs = :updatedAtMs " +
            "WHERE id = :id",
    )
    fun saveDraft(
        id: String,
        draft: String?,
        draftReplyToId: String?,
        updatedAtMs: Long,
    ): Int

    @Query("UPDATE conversation SET unreadCount = :unreadCount, updatedAtMs = :updatedAtMs WHERE id = :id")
    fun setUnread(id: String, unreadCount: Int, updatedAtMs: Long): Int

    @Query("UPDATE conversation SET muted = :muted, updatedAtMs = :updatedAtMs WHERE id = :id")
    fun setMuted(id: String, muted: Boolean, updatedAtMs: Long): Int

    @Query("DELETE FROM conversation WHERE id = :id")
    fun deleteConversation(id: String): Int
}

@Dao
interface MessageDao {
    @Insert
    fun insertMessage(entity: MessageEntity): Long

    @Update
    fun updateMessage(entity: MessageEntity): Int

    @Query("SELECT * FROM message WHERE recipientIdentityId = :recipientIdentityId AND senderIdentityId = :senderIdentityId AND id = :messageId LIMIT 1")
    fun message(recipientIdentityId: String, senderIdentityId: String, messageId: String): MessageEntity?

    @Query("SELECT * FROM message WHERE localOrder = :localOrder")
    fun messageByOrder(localOrder: Long): MessageEntity?

    @Query(
        "SELECT * FROM message WHERE conversationId = :conversationId AND localOrder < :beforeOrder " +
            "ORDER BY localOrder DESC LIMIT :limit",
    )
    fun pageBefore(conversationId: String, beforeOrder: Long, limit: Int): List<MessageEntity>

    @Query("SELECT * FROM message WHERE conversationId = :conversationId ORDER BY localOrder ASC")
    fun history(conversationId: String): List<MessageEntity>

    /** Which messages a conversation holds, without their texts. */
    @Query(
        "SELECT recipientIdentityId, senderIdentityId, id AS messageId, direction, localOrder, acceptedAtMs " +
            "FROM message WHERE conversationId = :conversationId ORDER BY localOrder ASC",
    )
    fun historyKeys(conversationId: String): List<MessageKeyRow>

    @Query(
        "SELECT localOrder, id AS messageId, senderIdentityId, updatedAtMs, failureReason FROM message " +
            "WHERE conversationId = :conversationId AND direction = 'Incoming' AND evidence != 'Read'",
    )
    fun unreadIncoming(conversationId: String): List<UnreadRow>

    @Query(
        "SELECT * FROM message WHERE conversationId = :conversationId AND direction = 'Outgoing' " +
            "AND evidence NOT IN ('PeerAccepted', 'Read')",
    )
    fun unconfirmedOutgoing(conversationId: String): List<MessageEntity>

    @Query(
        "SELECT * FROM message WHERE conversationId = :conversationId AND localOrder > :afterOrder " +
            "ORDER BY localOrder ASC LIMIT :limit",
    )
    fun pageAfter(conversationId: String, afterOrder: Long, limit: Int): List<MessageEntity>

    @Query("SELECT * FROM message_tombstone WHERE recipientIdentityId = :recipientIdentityId AND senderIdentityId = :senderIdentityId AND messageId = :messageId LIMIT 1")
    fun tombstone(recipientIdentityId: String, senderIdentityId: String, messageId: String): MessageTombstoneEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertTombstone(entity: MessageTombstoneEntity)

    @Query("DELETE FROM message WHERE recipientIdentityId = :recipientIdentityId AND senderIdentityId = :senderIdentityId AND id = :messageId")
    fun deleteMessage(recipientIdentityId: String, senderIdentityId: String, messageId: String): Int

    @Query("SELECT * FROM message_dedup WHERE recipientIdentityId = :recipientIdentityId AND senderIdentityId = :senderIdentityId AND messageId = :messageId LIMIT 1")
    fun dedup(
        recipientIdentityId: String,
        senderIdentityId: String,
        messageId: String,
    ): MessageDedupEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertDedup(entity: MessageDedupEntity)

    @Query("SELECT * FROM message_dedup WHERE recipientIdentityId = :recipientIdentityId AND senderIdentityId = :senderIdentityId ORDER BY createdAtMs ASC")
    fun dedupForSender(recipientIdentityId: String, senderIdentityId: String): List<MessageDedupEntity>
}

@Dao
interface FileDao {
    @Query("SELECT * FROM file_transfer WHERE recipientIdentityId = :recipient AND senderIdentityId = :sender AND messageId = :messageId")
    fun file(recipient: String, sender: String, messageId: String): FileTransferEntity?

    @Query(
        "SELECT f.* FROM file_transfer f JOIN message m ON m.recipientIdentityId = f.recipientIdentityId " +
            "AND m.senderIdentityId = f.senderIdentityId AND m.id = f.messageId " +
            "WHERE f.conversationId = :conversationId AND f.messageId = :messageId AND m.direction = :direction",
    )
    fun inConversation(conversationId: String, messageId: String, direction: Direction): FileTransferEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun save(entity: FileTransferEntity)

    @Query("DELETE FROM file_transfer WHERE recipientIdentityId = :recipient AND senderIdentityId = :sender AND messageId = :messageId")
    fun delete(recipient: String, sender: String, messageId: String): Int

    @Query("SELECT COALESCE(SUM(size), 0) FROM file_transfer WHERE recipientIdentityId = :local AND senderIdentityId = :sender AND localName IS NOT NULL")
    fun storedFrom(local: String, sender: String): Long

    @Query("SELECT COALESCE(SUM(size), 0) FROM file_transfer WHERE recipientIdentityId = :local AND localName IS NOT NULL")
    fun storedIncoming(local: String): Long

    @Query("SELECT * FROM file_transfer WHERE messageId = :messageId")
    fun byMessageId(messageId: String): List<FileTransferEntity>

    @Query("SELECT * FROM file_transfer WHERE localName LIKE 'chunked/src/%'")
    fun chunkedSends(): List<FileTransferEntity>

    /** Files offered in a group whose transfer was not recorded yet, as after a wait for the group itself. */
    @Query(
        "SELECT f.* FROM file_transfer f JOIN group_chat g ON g.conversationId = f.conversationId " +
            "WHERE f.recipientIdentityId = :local AND f.senderIdentityId != :local AND f.localName IS NULL " +
            "AND f.refusal IS NULL AND NOT EXISTS (SELECT 1 FROM chunk_transfer t " +
            "WHERE t.context = f.relationshipId AND t.transferId = f.transferId)",
    )
    fun unrecordedGroupOffers(local: String): List<FileTransferEntity>

    @Query("SELECT * FROM file_transfer WHERE transferId = :transferId")
    fun byTransferId(transferId: String): List<FileTransferEntity>

    @Query("SELECT * FROM file_transfer WHERE conversationId = :conversationId AND messageId = :messageId")
    fun inConversation(conversationId: String, messageId: String): List<FileTransferEntity>

    @Query("SELECT COUNT(*) FROM file_transfer WHERE conversationId = :conversationId AND messageId = :messageId")
    fun sharing(conversationId: String, messageId: String): Int

    @Query("SELECT localName FROM file_transfer WHERE localName IS NOT NULL")
    fun localNames(): List<String>
}

@Dao
interface TransferDao {
    @Query("SELECT * FROM chunk_transfer WHERE context = :context AND transferId = :transferId")
    fun transfer(context: String, transferId: String): ChunkTransferEntity?

    @Query("SELECT * FROM chunk_transfer")
    fun all(): List<ChunkTransferEntity>

    @Query("SELECT * FROM chunk_transfer WHERE transferId = :transferId")
    fun byId(transferId: String): List<ChunkTransferEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun save(entity: ChunkTransferEntity)

    @Query("DELETE FROM chunk_transfer WHERE context = :context AND transferId = :transferId")
    fun delete(context: String, transferId: String)
}

@Dao
interface OutboxDao {
    @Query("SELECT * FROM outbox WHERE id = :id")
    fun outbox(id: String): OutboxItemEntity?

    @Query("SELECT * FROM outbox WHERE recipientIdentityId = :recipientIdentityId AND kind = :kind AND dedupeKey = :dedupeKey LIMIT 1")
    fun outboxDedupe(
        recipientIdentityId: String?,
        kind: String,
        dedupeKey: String,
    ): OutboxItemEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertOutbox(entity: OutboxItemEntity)

    @Update
    fun updateOutbox(entity: OutboxItemEntity): Int

    @Insert
    fun insertAttempt(entity: OutboxAttemptEntity)

    @Update
    fun updateAttempt(entity: OutboxAttemptEntity): Int

    @Query("SELECT * FROM outbox_attempt WHERE outboxId = :outboxId AND attemptNumber = :attemptNumber LIMIT 1")
    fun attempt(outboxId: String, attemptNumber: Int): OutboxAttemptEntity?

    @Query("SELECT MAX(attemptNumber) FROM outbox_attempt WHERE outboxId = :outboxId")
    fun latestAttemptNumber(outboxId: String): Int?

    @Query("SELECT * FROM outbox_attempt WHERE outboxId = :outboxId ORDER BY attemptNumber ASC")
    fun attempts(outboxId: String): List<OutboxAttemptEntity>

    @Query(
        "SELECT * FROM outbox WHERE state IN ('Pending', 'Waiting') " +
            "AND (nextAttemptAtMs IS NULL OR nextAttemptAtMs <= :nowMs) " +
            "ORDER BY COALESCE(nextAttemptAtMs, createdAtMs) ASC LIMIT :limit",
    )
    fun due(nowMs: Long, limit: Int): List<OutboxItemEntity>

    /** Like [due], but includes reservations left in Sending by an interrupted submission. */
    @Query(
        "SELECT * FROM outbox WHERE state IN ('Pending', 'Waiting', 'Sending') " +
            "AND (nextAttemptAtMs IS NULL OR nextAttemptAtMs <= :nowMs) " +
            // Binary file payloads go after due text, receipts and control events.
            "ORDER BY (payload IS NOT NULL AND substr(payload, 1, 1) = X'00') ASC, " +
            "COALESCE(nextAttemptAtMs, createdAtMs) ASC LIMIT :limit",
    )
    fun runnable(nowMs: Long, limit: Int): List<OutboxItemEntity>

    /** Texts to [recipient] queued before the item [id] and not sent yet, in order. */
    @Query(
        "SELECT id, dedupeKey AS `key` FROM outbox WHERE recipientIdentityId = :recipient AND kind = 'Message' " +
            "AND state IN ('Pending', 'Waiting', 'Sending') AND (lastError IS NULL OR lastError != 'internal-error') " +
            "AND payload IS NOT NULL AND substr(payload, 1, 1) != X'00' " +
            "AND (createdAtMs < :createdAtMs OR " +
            "(createdAtMs = :createdAtMs AND rowid < (SELECT rowid FROM outbox WHERE id = :id))) " +
            "ORDER BY createdAtMs ASC, rowid ASC",
    )
    fun earlierTexts(recipient: String, id: String, createdAtMs: Long): List<QueuedText>

    /** Sent but unreceipted texts and group events that may still be repeated; no payloads are read. */
    @Query(
        "SELECT id FROM outbox WHERE recipientIdentityId = :recipient AND relationshipId = :relationshipId " +
            "AND state IN ('Sent', 'ConfirmationUnknown') " +
            "AND (kind = 'Message' OR (kind = 'Control' AND dedupeKey LIKE :eventPrefix || '%')) " +
            "AND postExpiryCount < :maxRepeats " +
            "AND (lastPostExpiryAtMs IS NULL OR lastPostExpiryAtMs <= :repeatedBefore) " +
            "ORDER BY createdAtMs ASC LIMIT :limit",
    )
    fun resendable(
        recipient: String, relationshipId: String, eventPrefix: String, maxRepeats: Int, repeatedBefore: Long,
        limit: Int,
    ): List<String>

    /** What disabling a contact stops, without the payloads: scheduled sends and unreceipted files. */
    @Query(
        "SELECT conversationId, dedupeKey FROM outbox WHERE recipientIdentityId = :recipient AND kind = 'Message' " +
            "AND (state IN ('Pending', 'Waiting', 'Sending') OR (substr(payload, 1, 1) = X'00' " +
            "AND state NOT IN ('Terminal', 'Failed')))",
    )
    fun haltable(recipient: String): List<OutboxKey>

    @Query(
        "UPDATE outbox SET state = 'Failed', nextAttemptAtMs = NULL, lastError = :reason, updatedAtMs = :nowMs " +
            "WHERE recipientIdentityId = :recipient AND kind = 'Message' " +
            "AND (state IN ('Pending', 'Waiting', 'Sending') OR (substr(payload, 1, 1) = X'00' " +
            "AND state NOT IN ('Terminal', 'Failed')))",
    )
    fun halt(recipient: String, reason: String, nowMs: Long)

    @Query("SELECT * FROM outbox WHERE recipientIdentityId = :recipientIdentityId AND kind = :kind ORDER BY createdAtMs ASC")
    fun outboxFor(recipientIdentityId: String, kind: String): List<OutboxItemEntity>

    /** Makes what waited for a missing link due at once, so that it goes in the order it was written. */
    @Query(
        "UPDATE outbox SET nextAttemptAtMs = NULL " +
            "WHERE recipientIdentityId = :recipientIdentityId AND state = 'Waiting' AND lastError = 'RouteUnavailable'",
    )
    fun releaseWaitingForLink(recipientIdentityId: String)

    /** Unfinished file sends. */
    @Query(
        "SELECT * FROM outbox WHERE kind = 'Message' AND state NOT IN ('Terminal', 'Failed') " +
            "AND payload IS NOT NULL AND substr(payload, 1, 1) = X'00'",
    )
    fun unfinishedFiles(): List<OutboxItemEntity>

    @Query("SELECT payload FROM outbox WHERE payload IS NOT NULL AND substr(payload, 1, 1) = X'00'")
    fun binaryPayloads(): List<ByteArray>

    @Query(
        "SELECT a.envelope FROM outbox_attempt a JOIN outbox o ON a.outboxId = o.id " +
            "WHERE o.state != 'Terminal' AND substr(a.envelope, 1, 1) = X'00'",
    )
    fun binaryEnvelopes(): List<ByteArray>

    @Query("SELECT rateTimesMs FROM outbox_attempt WHERE lastSubmittedAtMs > :sinceMs AND rateTimesMs != ''")
    fun rateTimes(sinceMs: Long): List<String>

    @Query(
        "SELECT * FROM receipt_intent WHERE state = 'Pending' " +
            "AND (nextAttemptAtMs IS NULL OR nextAttemptAtMs <= :nowMs) " +
            "ORDER BY COALESCE(nextAttemptAtMs, createdAtMs) ASC LIMIT :limit",
    )
    fun pendingReceipts(nowMs: Long, limit: Int): List<ReceiptIntentEntity>

    @Query(
        "UPDATE receipt_intent SET state = 'Failed', nextAttemptAtMs = NULL, terminalReason = 'disabled', " +
            "updatedAtMs = :nowMs WHERE kind = 'Read' AND state IN ('Pending', 'Sending')",
    )
    fun dropReadIntents(nowMs: Long)

    @Query(
        "UPDATE outbox SET state = 'Terminal', nextAttemptAtMs = NULL, terminalReason = 'disabled', " +
            "updatedAtMs = :nowMs WHERE kind = 'Receipt' AND dedupeKey LIKE 'Read:%' " +
            "AND state NOT IN ('Sent', 'Terminal')",
    )
    fun dropReadItems(nowMs: Long)

    @Query("SELECT * FROM receipt_intent WHERE id = :id")
    fun receiptIntent(id: String): ReceiptIntentEntity?

    @Query("SELECT * FROM receipt_intent WHERE recipientIdentityId = :recipientIdentityId AND kind = :kind AND targetMessageId = :targetMessageId LIMIT 1")
    fun receiptIntentFor(
        recipientIdentityId: String,
        kind: String,
        targetMessageId: String,
    ): ReceiptIntentEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertReceiptIntent(entity: ReceiptIntentEntity)

    @Update
    fun updateReceiptIntent(entity: ReceiptIntentEntity): Int

    @Query(
        "SELECT * FROM receipt_intent WHERE state IN ('Pending', 'Sending') " +
            "AND (nextAttemptAtMs IS NULL OR nextAttemptAtMs <= :nowMs) " +
            "ORDER BY COALESCE(nextAttemptAtMs, createdAtMs) ASC LIMIT :limit",
    )
    fun dueReceipts(nowMs: Long, limit: Int): List<ReceiptIntentEntity>
}

@Dao
interface TransportDao {
    @Query("SELECT * FROM server WHERE id = :id")
    fun server(id: Int): ServerEntity?

    @Query("SELECT * FROM server WHERE activeKey IS NOT NULL LIMIT 1")
    fun activeServer(): ServerEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertServer(entity: ServerEntity)

    @Update
    fun updateServer(entity: ServerEntity): Int

    @Query(
        "UPDATE server SET activeKey = NULL, retiredAtMs = :retiredAtMs, updatedAtMs = :updatedAtMs " +
            "WHERE id = :id AND activeKey IS NOT NULL",
    )
    fun retireServer(id: Int, retiredAtMs: Long, updatedAtMs: Long): Int

    @Query("SELECT * FROM route WHERE id = :id")
    fun route(id: String): RouteEntity?

    @Query("SELECT * FROM route WHERE contactId = :contactId AND activeKey IS NOT NULL LIMIT 1")
    fun activeRoute(contactId: String): RouteEntity?

    @Query("SELECT MAX(generation) FROM route WHERE contactId = :contactId")
    fun latestRouteGeneration(contactId: String): Long?

    @Query("SELECT linkId FROM route WHERE activeKey IS NULL")
    fun retiredRouteLinkIds(): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM route WHERE linkId = :linkId)")
    fun hasRouteRow(linkId: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM route WHERE linkId = :linkId AND activeKey IS NOT NULL)")
    fun hasActiveRouteRow(linkId: String): Boolean

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertRoute(entity: RouteEntity)

    @Update
    fun updateRoute(entity: RouteEntity): Int

    @Query(
        "UPDATE route SET activeKey = NULL, retiredAtMs = :retiredAtMs, updatedAtMs = :updatedAtMs " +
            "WHERE id = :id AND activeKey IS NOT NULL",
    )
    fun retireRoute(id: String, retiredAtMs: Long, updatedAtMs: Long): Int

    @Query("SELECT * FROM quarantine WHERE id = :id")
    fun quarantine(id: String): QuarantineEntity?

    @Query("SELECT COUNT(*) AS count, COALESCE(SUM(sizeBytes), 0) AS bytes FROM quarantine WHERE id NOT LIKE 'held:%'")
    fun quarantineStats(): QuarantineStatsEntity

    @Query(
        "SELECT * FROM quarantine WHERE deadlineMs <= :nowMs AND id NOT LIKE 'held:%' " +
            "ORDER BY deadlineMs ASC LIMIT :limit",
    )
    fun expiredQuarantine(nowMs: Long, limit: Int): List<QuarantineEntity>

    /** Loss metadata of the engine's deferred custody. */
    @Query("SELECT * FROM quarantine WHERE id LIKE 'deferred:%' ORDER BY deadlineMs, id")
    fun deferredQuarantine(): List<QuarantineEntity>

    /** Held custody without its ciphertext, oldest first. */
    @Query(
        "SELECT id, relationshipId, sizeBytes, deadlineMs FROM quarantine WHERE id LIKE 'held:%' " +
            "ORDER BY receivedAtMs, id",
    )
    fun heldQuarantine(): List<HeldQuarantineEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertQuarantine(entity: QuarantineEntity)

    @Update
    fun updateQuarantine(entity: QuarantineEntity): Int

    @Query("DELETE FROM quarantine WHERE id IN (:ids)")
    fun deleteQuarantine(ids: List<String>): Int

    @Query("SELECT * FROM cleanup_task WHERE id = :id")
    fun cleanupTask(id: String): CleanupTaskEntity?

    @Query(
        "SELECT * FROM cleanup_task WHERE state IN ('Pending', 'Failed') " +
            "AND (nextAttemptAtMs IS NULL OR nextAttemptAtMs <= :nowMs) " +
            "ORDER BY COALESCE(nextAttemptAtMs, createdAtMs) ASC LIMIT :limit",
    )
    fun dueCleanup(nowMs: Long, limit: Int): List<CleanupTaskEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertCleanupTask(entity: CleanupTaskEntity)

    @Update
    fun updateCleanupTask(entity: CleanupTaskEntity): Int
}

@Dao
interface PairingSessionDao {
    @Query("SELECT * FROM pairing_session WHERE id = :id")
    fun session(id: String): PairingSessionEntity?

    @Query("SELECT * FROM pairing_session ORDER BY id ASC")
    fun sessions(): List<PairingSessionEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveSession(entity: PairingSessionEntity)

    @Query("DELETE FROM pairing_session WHERE id = :id")
    fun deleteSession(id: String): Int
}
@Dao
interface LinkFixDao {
    @Query("SELECT * FROM link_fix ORDER BY contactId")
    fun all(): List<LinkFixEntity>

    @Query("SELECT * FROM link_fix WHERE contactId = :contactId")
    fun fix(contactId: String): LinkFixEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun save(fix: LinkFixEntity)

    @Query("DELETE FROM link_fix WHERE contactId = :contactId")
    fun delete(contactId: String)
}
