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

/** Setup is pending while [Invited] or [Accepted]. The last four are final. */
enum class GroupState { Invited, Accepted, Active, Declined, Cancelled, Expired, Left }

enum class GroupDecision { Accept, Decline }

/** How a member took themself out of a group. [Replaced]: this device no longer has that identity. */
enum class GroupExit { Cancel, Leave, Replaced }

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
    /** Deleted from the list by the user. The record stays, so an old invitation cannot return. */
    @ColumnInfo(defaultValue = "0") val hidden: Boolean = false,
    /** The invitation notification has been posted. */
    @ColumnInfo(defaultValue = "0") val announced: Boolean = false,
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
 * An event taken from a peer, for deduplication. [payload] is kept only while a control event
 * waits for its group's proposal, or a text ([isText]) for its group to become active.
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
    @ColumnInfo(defaultValue = "0") val isText: Boolean = false,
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

/**
 * What a group message has beyond its history row, which is keyed by this installation, the sender
 * and the ID. [payload] holds the protected bytes of an own message for as long as a recipient has
 * no outbox item yet.
 */
@Entity(tableName = "group_message", primaryKeys = ["senderIdentityId", "messageId"], indices = [Index(value = ["groupId"])])
data class GroupMessageEntity(
    val senderIdentityId: String,
    val messageId: String,
    val localIdentity: String,
    val groupId: String,
    /** Who wrote the quoted message; null without a reply. */
    val replySender: String?,
    val payload: ByteArray?,
)

/** How far an own group message has come to one intended recipient. Rows are never taken away. */
@Entity(
    tableName = "group_delivery",
    primaryKeys = ["member", "messageId"],
    indices = [Index(value = ["messageId"]), Index(value = ["groupId"])],
)
data class GroupDeliveryEntity(
    val member: String,
    val messageId: String,
    val localIdentity: String,
    val groupId: String,
    val evidence: Evidence,
    val sendStatus: SendStatus?,
    val retryable: Boolean,
    val failureReason: String?,
    /** The member left before the message was confirmed; nothing more is sent to them. */
    val gone: Boolean,
    val updatedAtMs: Long,
    /** For a file, the transfer that carries this member's copy. */
    val transferId: String? = null,
    /** A file this member has asked for: the largest frame they take. Sending starts when it is their turn. */
    val acceptedFrame: Long? = null,
    /** This user paused the file for this member. */
    @ColumnInfo(defaultValue = "0") val paused: Boolean = false,
    /** When this phone learned that the member has read it; null also for what was read before version 10. */
    val readAtMs: Long? = null,
)

@Dao
interface GroupDao {
    @Query("SELECT * FROM group_message WHERE senderIdentityId = :sender AND messageId = :messageId")
    fun message(sender: String, messageId: String): GroupMessageEntity?

    @Query("SELECT * FROM group_message WHERE localIdentity = :local AND senderIdentityId = :local AND payload IS NOT NULL")
    fun unsentMessages(local: String): List<GroupMessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun save(entity: GroupMessageEntity)

    @Query("DELETE FROM group_message WHERE senderIdentityId = :sender AND messageId = :messageId")
    fun deleteMessage(sender: String, messageId: String)

    @Query("SELECT * FROM group_delivery WHERE member = :member AND messageId = :messageId")
    fun delivery(member: String, messageId: String): GroupDeliveryEntity?

    @Query("SELECT * FROM group_delivery WHERE messageId = :messageId AND localIdentity = :local ORDER BY member")
    fun deliveries(local: String, messageId: String): List<GroupDeliveryEntity>

    @Query("SELECT * FROM group_delivery WHERE transferId = :transferId AND member = :member")
    fun deliveryByTransfer(member: String, transferId: String): GroupDeliveryEntity?

    /** Those that may still have work: not confirmed, and the member is still there. */
    @Query(
        "SELECT * FROM group_delivery WHERE localIdentity = :local AND gone = 0 " +
            "AND evidence IN ('Queued', 'ServerAccepted')",
    )
    fun openDeliveries(local: String): List<GroupDeliveryEntity>

    /** Copies of files that their members asked for and do not have yet, the longest waiting first. */
    @Query(
        "SELECT * FROM group_delivery WHERE localIdentity = :local AND gone = 0 AND acceptedFrame IS NOT NULL " +
            "AND evidence IN ('Queued', 'ServerAccepted') ORDER BY updatedAtMs, member",
    )
    fun askedFor(local: String): List<GroupDeliveryEntity>

    @Query("SELECT * FROM group_chat WHERE state = 'Invited' AND announced = 0 AND hidden = 0")
    fun invitations(): List<GroupEntity>

    @Query("SELECT * FROM group_delivery WHERE groupId = :groupId")
    fun deliveriesOfGroup(groupId: String): List<GroupDeliveryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun save(entity: GroupDeliveryEntity)

    @Query("DELETE FROM group_delivery WHERE messageId = :messageId AND localIdentity = :local")
    fun deleteDeliveries(local: String, messageId: String)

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

    @Query("SELECT * FROM group_event WHERE groupId = :groupId AND payload IS NOT NULL AND isText = 0 ORDER BY receivedAtMs, eventId")
    fun staged(groupId: String): List<GroupEventEntity>

    @Query("SELECT * FROM group_event WHERE localIdentity = :local AND payload IS NOT NULL AND isText = 0")
    fun allStaged(local: String): List<GroupEventEntity>

    @Query("SELECT * FROM group_event WHERE localIdentity = :local AND payload IS NOT NULL AND isText = 1 ORDER BY receivedAtMs, eventId")
    fun heldTexts(local: String): List<GroupEventEntity>

    @Query("SELECT COUNT(*) FROM group_event WHERE senderIdentityId = :sender AND groupId = :groupId AND isText = 0")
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
