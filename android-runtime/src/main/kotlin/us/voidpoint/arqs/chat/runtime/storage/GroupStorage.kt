package us.voidpoint.arqs.chat.runtime.storage

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update

/** Setup is pending while [Invited] or [Accepted]. The last three are final. */
enum class GroupState { Invited, Accepted, Active, Declined, Cancelled, Expired }

enum class GroupDecision { Accept, Decline }

/** How a member took themself out of a group. */
enum class GroupExit { Cancel, Leave }

enum class GroupOutboundKind { Invite, Accept, Decline, End, Ack }

/** [Done]: acknowledged, or for an acknowledgement, handed to the outbox. */
enum class GroupOutboundState { Pending, Done, Dropped }

/**
 * One group this installation knows of. The row is never removed: a final state stops the same
 * group ID from being offered again. [conversationId] is local and is never sent.
 */
@Entity(
    tableName = "group_chat",
    indices = [Index(value = ["conversationId"], unique = true), Index(value = ["createRequestId"], unique = true)],
)
data class GroupEntity(
    @PrimaryKey val groupId: String,
    val conversationId: String,
    /** The local identity that is a member; a replaced identity takes no part in its old groups. */
    val localIdentity: String,
    val creator: String,
    val nonce: String,
    /** The member fingerprints in canonical order, separated by commas. */
    val members: String,
    val suggestedName: String?,
    val localName: String?,
    val state: GroupState,
    /** Set by this installation's own creation, so that repeating it makes no second group. */
    val createRequestId: String?,
    val muted: Boolean,
    val unreadCount: Int,
    val draft: String?,
    val draftReplyTo: String?,
    val lastMessageAtMs: Long?,
    val createdAtMs: Long,
    /** When a setup that is still pending expires. */
    val deadlineMs: Long,
    val updatedAtMs: Long,
)

/** What this installation knows first hand about one member. */
@Entity(tableName = "group_member", primaryKeys = ["groupId", "fingerprint"])
data class GroupMemberEntity(
    val groupId: String,
    val fingerprint: String,
    /** The name the creator sent for this member. Unconfirmed, and never a contact label. */
    val invitedName: String?,
    val decision: GroupDecision?,
    val exit: GroupExit?,
    val updatedAtMs: Long,
)

/**
 * A control event taken from a peer, for deduplication. [payload] is kept only while the event
 * waits for its group's proposal.
 */
@Entity(
    tableName = "group_event",
    primaryKeys = ["senderIdentityId", "eventId"],
    indices = [Index(value = ["groupId"])],
)
data class GroupEventEntity(
    val senderIdentityId: String,
    val eventId: String,
    val localIdentity: String,
    val groupId: String,
    val digest: String,
    val payload: ByteArray?,
    val receivedAtMs: Long,
    val expiresAtMs: Long,
)

/**
 * A control event this installation owes one member. It exists whether or not there is a route:
 * the outbox takes it once there is one.
 */
@Entity(
    tableName = "group_outbound",
    primaryKeys = ["recipientIdentityId", "eventId"],
    indices = [Index(value = ["state"]), Index(value = ["groupId"])],
)
data class GroupOutboundEntity(
    val recipientIdentityId: String,
    val eventId: String,
    val localIdentity: String,
    val groupId: String,
    val kind: GroupOutboundKind,
    /** For an acknowledgement, the event it acknowledges. */
    val forEventId: String?,
    val payload: ByteArray,
    val state: GroupOutboundState,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

@Dao
interface GroupDao {
    @Query("SELECT * FROM group_chat WHERE groupId = :groupId")
    fun group(groupId: String): GroupEntity?

    @Query("SELECT * FROM group_chat WHERE conversationId = :conversationId")
    fun byConversation(conversationId: String): GroupEntity?

    @Query("SELECT * FROM group_chat WHERE createRequestId = :requestId")
    fun byRequest(requestId: String): GroupEntity?

    @Query("SELECT * FROM group_chat WHERE localIdentity = :local ORDER BY createdAtMs DESC, groupId")
    fun groups(local: String): List<GroupEntity>

    @Query("SELECT * FROM group_chat WHERE localIdentity = :local AND state IN ('Invited', 'Accepted')")
    fun pending(local: String): List<GroupEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insert(entity: GroupEntity)

    @Update
    fun update(entity: GroupEntity): Int

    @Query("SELECT * FROM group_member WHERE groupId = :groupId ORDER BY fingerprint")
    fun members(groupId: String): List<GroupMemberEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun save(entity: GroupMemberEntity)

    @Query("SELECT * FROM group_event WHERE senderIdentityId = :sender AND eventId = :eventId")
    fun event(sender: String, eventId: String): GroupEventEntity?

    @Query("SELECT * FROM group_event WHERE groupId = :groupId AND payload IS NOT NULL ORDER BY receivedAtMs, eventId")
    fun staged(groupId: String): List<GroupEventEntity>

    @Query("SELECT * FROM group_event WHERE localIdentity = :local AND payload IS NOT NULL")
    fun allStaged(local: String): List<GroupEventEntity>

    @Query("SELECT COUNT(*) FROM group_event WHERE senderIdentityId = :sender AND groupId = :groupId")
    fun eventsFrom(sender: String, groupId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun save(entity: GroupEventEntity)

    @Query("SELECT * FROM group_outbound WHERE localIdentity = :local AND state = 'Pending' ORDER BY createdAtMs, eventId")
    fun pendingOutbound(local: String): List<GroupOutboundEntity>

    @Query("SELECT * FROM group_outbound WHERE groupId = :groupId ORDER BY createdAtMs, eventId")
    fun outbound(groupId: String): List<GroupOutboundEntity>

    @Query("SELECT * FROM group_outbound WHERE recipientIdentityId = :recipient AND eventId = :eventId")
    fun outboundEvent(recipient: String, eventId: String): GroupOutboundEntity?

    @Query("SELECT * FROM group_outbound WHERE recipientIdentityId = :recipient AND forEventId = :forEventId")
    fun ackFor(recipient: String, forEventId: String): GroupOutboundEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insert(entity: GroupOutboundEntity)

    @Update
    fun update(entity: GroupOutboundEntity): Int
}
