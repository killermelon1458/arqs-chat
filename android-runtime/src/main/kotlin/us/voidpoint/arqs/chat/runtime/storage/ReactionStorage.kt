package us.voidpoint.arqs.chat.runtime.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * What one person last said about one message, named by its chat, its author and its ID. A removal
 * keeps the row with no [emoji], because its [seq] refuses changes that arrive late.
 */
@Entity(
    tableName = "reaction",
    primaryKeys = ["conversationId", "author", "messageId", "reactor"],
    indices = [Index(value = ["reactor"])],
)
data class ReactionEntity(
    val conversationId: String,
    val author: String,
    val messageId: String,
    /** Full fingerprint of who reacted. */
    val reactor: String,
    val emoji: String?,
    val seq: Long,
    val updatedAtMs: Long,
    /** Its message had not arrived yet; without it by then, the row is removed. */
    val heldUntilMs: Long?,
    /** A change to an own message that no notification has told yet. */
    val announce: Boolean,
    /** For an own reaction in a group, the protected bytes and the members the outbox has not taken it for. */
    val payload: ByteArray?,
    val owed: String?,
)

private const val WITHOUT_MESSAGE = "NOT EXISTS (SELECT 1 FROM message WHERE message.conversationId = reaction.conversationId " +
    "AND message.senderIdentityId = reaction.author AND message.id = reaction.messageId)"

@Dao
interface ReactionDao {
    @Query(
        "SELECT * FROM reaction WHERE conversationId = :conversationId AND author = :author AND messageId = :messageId " +
            "AND reactor = :reactor",
    )
    fun reaction(conversationId: String, author: String, messageId: String, reactor: String): ReactionEntity?

    @Query(
        "SELECT * FROM reaction WHERE conversationId = :conversationId AND messageId IN (:messageIds) " +
            "AND emoji IS NOT NULL ORDER BY updatedAtMs, reactor",
    )
    fun shown(conversationId: String, messageIds: List<String>): List<ReactionEntity>

    @Query("SELECT * FROM reaction WHERE announce = 1 ORDER BY updatedAtMs, messageId")
    fun unannounced(): List<ReactionEntity>

    @Query("SELECT * FROM reaction WHERE owed IS NOT NULL")
    fun owed(): List<ReactionEntity>

    @Query("SELECT COUNT(*) FROM reaction WHERE reactor = :reactor AND heldUntilMs IS NOT NULL AND $WITHOUT_MESSAGE")
    fun heldFrom(reactor: String): Int

    @Query("SELECT COUNT(*) FROM reaction WHERE heldUntilMs IS NOT NULL AND $WITHOUT_MESSAGE")
    fun held(): Int

    @Query("DELETE FROM reaction WHERE heldUntilMs <= :nowMs AND $WITHOUT_MESSAGE")
    fun expire(nowMs: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun save(entity: ReactionEntity)

    @Query("DELETE FROM reaction WHERE conversationId = :conversationId AND author = :author AND messageId = :messageId")
    fun delete(conversationId: String, author: String, messageId: String): Int
}
