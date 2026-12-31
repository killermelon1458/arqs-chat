package us.voidpoint.arqs.chat.runtime.storage

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        InstallationEntity::class,
        ContactEntity::class,
        ConversationEntity::class,
        MessageEntity::class,
        MessageDedupEntity::class,
        MessageTombstoneEntity::class,
        OutboxItemEntity::class,
        OutboxAttemptEntity::class,
        ReceiptIntentEntity::class,
        ServerEntity::class,
        RouteEntity::class,
        QuarantineEntity::class,
        CleanupTaskEntity::class,
        PairingSessionEntity::class,
        FileTransferEntity::class,
        ChunkTransferEntity::class,
        GroupEntity::class,
        GroupMemberEntity::class,
        GroupEventEntity::class,
        GroupOutboundEntity::class, GroupMessageEntity::class,
        GroupDeliveryEntity::class,
        LinkFixEntity::class,
        ReactionEntity::class,
    ],
    version = 10,
    exportSchema = true,
)
abstract class ChatDatabase : RoomDatabase() {
    abstract fun installationDao(): AppDao

    abstract fun messageDao(): MessageDao

    abstract fun outboxDao(): OutboxDao

    abstract fun transportDao(): TransportDao

    abstract fun pairingSessionDao(): PairingSessionDao

    abstract fun fileDao(): FileDao

    abstract fun transferDao(): TransferDao

    abstract fun groupDao(): GroupDao

    abstract fun linkFixDao(): LinkFixDao

    abstract fun reactionDao(): ReactionDao

    companion object {
        const val VERSION: Int = 8
        const val DATABASE_NAME: String = "arqs-chat.db"
    }
}
/**
 * Additive: the file table and two contact columns. The bumped own revision makes this build send
 * its profile, which now advertises features, to every contact again.
 */
val MIGRATION_1_2: Migration = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `contact` ADD COLUMN `features` TEXT")
        db.execSQL("ALTER TABLE `contact` ADD COLUMN `receivedAvatarRef` TEXT")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `file_transfer` (`recipientIdentityId` TEXT NOT NULL, " +
                "`senderIdentityId` TEXT NOT NULL, `messageId` TEXT NOT NULL, `conversationId` TEXT NOT NULL, " +
                "`relationshipId` TEXT NOT NULL, `name` TEXT NOT NULL, `mediaType` TEXT NOT NULL, " +
                "`size` INTEGER NOT NULL, `sha256` TEXT NOT NULL, `localName` TEXT, `refusal` TEXT, " +
                "`createdAtMs` INTEGER NOT NULL, " +
                "PRIMARY KEY(`recipientIdentityId`, `senderIdentityId`, `messageId`))",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_file_transfer_conversationId` " +
                "ON `file_transfer` (`conversationId`)",
        )
        db.execSQL("UPDATE `installation` SET `displayNameRevision` = `displayNameRevision` + 1")
    }
}

/**
 * Additive: picture sync columns.
 */
val MIGRATION_2_3: Migration = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `installation` ADD COLUMN `avatarRevision` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `installation` ADD COLUMN `shareAvatar` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `contact` ADD COLUMN `receivedAvatarRevision` INTEGER NOT NULL DEFAULT 0")
        // Contacts learn that this build takes pictures from a new profile revision.
        db.execSQL("UPDATE `installation` SET `displayNameRevision` = `displayNameRevision` + 1")
    }
}

/** Additive: chunked transfers. The bumped own revision advertises the new feature to every contact. */
val MIGRATION_3_4: Migration = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `chunk_transfer` (`context` TEXT NOT NULL, `transferId` TEXT NOT NULL, " +
                "`sending` INTEGER NOT NULL, `state` TEXT NOT NULL, `size` INTEGER NOT NULL, `ref` TEXT, " +
                "`createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, `reason` TEXT, " +
                "`chunkCount` INTEGER NOT NULL, `validatedCount` INTEGER NOT NULL, `chunkSize` INTEGER NOT NULL, " +
                "`budget` INTEGER NOT NULL, `chunkSends` INTEGER NOT NULL, `engineFailure` TEXT, " +
                "`cleanup` INTEGER NOT NULL, PRIMARY KEY(`context`, `transferId`))",
        )
        db.execSQL("UPDATE `installation` SET `displayNameRevision` = `displayNameRevision` + 1")
    }
}

/** Additive: pause and resume. The bumped own revision advertises the new feature to every contact. */
val MIGRATION_4_5: Migration = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `chunk_transfer` ADD COLUMN `pausedByUser` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `chunk_transfer` ADD COLUMN `peerHold` TEXT NOT NULL DEFAULT 'Running'")
        db.execSQL("ALTER TABLE `chunk_transfer` ADD COLUMN `flowSeq` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `chunk_transfer` ADD COLUMN `peerFlowSeq` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `chunk_transfer` ADD COLUMN `stalls` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `chunk_transfer` ADD COLUMN `stalledUntil` INTEGER NOT NULL DEFAULT 0")
        // chunkSends was a count of sends and is now one past the highest index sent.
        db.execSQL("UPDATE `chunk_transfer` SET `chunkSends` = 0")
        db.execSQL("UPDATE `installation` SET `displayNameRevision` = `displayNameRevision` + 1")
    }
}

/** Additive: group chats. Nothing is advertised or changed for contacts while groups are off. */
val MIGRATION_5_6: Migration = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `installation` ADD COLUMN `groupRefusals` INTEGER NOT NULL DEFAULT 0")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `group_chat` (`groupId` TEXT NOT NULL, `conversationId` " +
                "TEXT NOT NULL, `localIdentity` TEXT NOT NULL, `creator` TEXT NOT NULL, `nonce` TEXT " +
                "NOT NULL, `members` TEXT NOT NULL, `suggestedName` TEXT, `localName` TEXT, `state` " +
                "TEXT NOT NULL, `createRequestId` TEXT, `hidden` INTEGER NOT NULL DEFAULT 0, " +
                "`announced` INTEGER NOT NULL DEFAULT 0, `muted` INTEGER NOT NULL, `unreadCount` " +
                "INTEGER NOT NULL, `draft` TEXT, `draftReplyTo` TEXT, `lastMessageAtMs` INTEGER, " +
                "`createdAtMs` INTEGER NOT NULL, `deadlineMs` INTEGER NOT NULL, `updatedAtMs` INTEGER " +
                "NOT NULL, PRIMARY KEY(`groupId`))",
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_group_chat_conversationId` ON `group_chat` " +
                "(`conversationId`)",
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_group_chat_createRequestId` ON `group_chat` " +
                "(`createRequestId`)",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `group_member` (`groupId` TEXT NOT NULL, `fingerprint` " +
                "TEXT NOT NULL, `invitedName` TEXT, `decision` TEXT, `exit` TEXT, `updatedAtMs` " +
                "INTEGER NOT NULL, PRIMARY KEY(`groupId`, `fingerprint`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `group_event` (`senderIdentityId` TEXT NOT NULL, `eventId` " +
                "TEXT NOT NULL, `localIdentity` TEXT NOT NULL, `groupId` TEXT NOT NULL, `digest` TEXT " +
                "NOT NULL, `payload` BLOB, `receivedAtMs` INTEGER NOT NULL, `expiresAtMs` INTEGER NOT " +
                "NULL, `isText` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`senderIdentityId`, " +
                "`eventId`))",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_group_event_groupId` ON `group_event` (`groupId`)",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `group_outbound` (`recipientIdentityId` TEXT NOT NULL, " +
                "`eventId` TEXT NOT NULL, `localIdentity` TEXT NOT NULL, `groupId` TEXT NOT NULL, " +
                "`kind` TEXT NOT NULL, `forEventId` TEXT, `payload` BLOB NOT NULL, `state` TEXT NOT " +
                "NULL, `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY " +
                "KEY(`recipientIdentityId`, `eventId`))",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_group_outbound_state` ON `group_outbound` (`state`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_group_outbound_groupId` ON `group_outbound` " +
                "(`groupId`)",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `group_message` (`senderIdentityId` TEXT NOT NULL, " +
                "`messageId` TEXT NOT NULL, `localIdentity` TEXT NOT NULL, `groupId` TEXT NOT NULL, " +
                "`replySender` TEXT, `payload` BLOB, PRIMARY KEY(`senderIdentityId`, `messageId`))",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_group_message_groupId` ON `group_message` " +
                "(`groupId`)",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `group_delivery` (`member` TEXT NOT NULL, `messageId` TEXT " +
                "NOT NULL, `localIdentity` TEXT NOT NULL, `groupId` TEXT NOT NULL, `evidence` TEXT NOT " +
                "NULL, `sendStatus` TEXT, `retryable` INTEGER NOT NULL, `failureReason` TEXT, `gone` " +
                "INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`member`, `messageId`))",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_group_delivery_messageId` ON `group_delivery` " +
                "(`messageId`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_group_delivery_groupId` ON `group_delivery` " +
                "(`groupId`)",
        )
    }
}

/** Fix link. Rows of the route repair it replaces, which was never switched on, are removed. */
val MIGRATION_6_7: Migration = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("DELETE FROM `cleanup_task` WHERE `targetKind` = 'life.RepairWindow'")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `link_fix` (`contactId` TEXT NOT NULL, `relationshipId` TEXT " +
                "NOT NULL, `serverId` INTEGER NOT NULL, `localEndpoint` TEXT NOT NULL, `code` TEXT, " +
                "`codeExpiresAtMs` INTEGER NOT NULL, `codeClosed` INTEGER NOT NULL, `codeKnown` TEXT NOT " +
                "NULL, `strangerLinkId` TEXT, `strangerSinceMs` INTEGER NOT NULL, " +
                "`peerRandom` TEXT, `peerLinkId` TEXT, `peerEndpoint` TEXT, `answered` " +
                "INTEGER NOT NULL, `entered` TEXT, `enteredKnown` TEXT, `redeemStarted` INTEGER NOT NULL," +
                " `random` TEXT, `linkId` TEXT, `linkEndpoint` TEXT, `linkOwned` INTEGER NOT NULL, " +
                "`attempts` INTEGER NOT NULL, `nextAtMs` INTEGER NOT NULL, `deadlineMs` INTEGER NOT NULL," +
                " `result` TEXT, `settled` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, PRIMARY " +
                "KEY(`contactId`))",
        )
    }
}

/** Additive: reactions to messages. */
val MIGRATION_7_8: Migration = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `reaction` (`conversationId` TEXT NOT NULL, `author` TEXT NOT NULL, " +
                "`messageId` TEXT NOT NULL, `reactor` TEXT NOT NULL, `emoji` TEXT, `seq` INTEGER NOT NULL, " +
                "`updatedAtMs` INTEGER NOT NULL, `heldUntilMs` INTEGER, `announce` INTEGER NOT NULL, " +
                "`payload` BLOB, `owed` TEXT, PRIMARY KEY(`conversationId`, `author`, `messageId`, `reactor`))",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_reaction_reactor` ON `reaction` (`reactor`)")
    }
}

/** Additive: files in groups. */
val MIGRATION_8_9: Migration = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `file_transfer` ADD COLUMN `transferId` TEXT")
        db.execSQL("ALTER TABLE `group_delivery` ADD COLUMN `transferId` TEXT")
        db.execSQL("ALTER TABLE `group_delivery` ADD COLUMN `acceptedFrame` INTEGER")
        db.execSQL("ALTER TABLE `group_delivery` ADD COLUMN `paused` INTEGER NOT NULL DEFAULT 0")
    }
}

/** Additive: when a member's read receipt arrived. 0.37.5, the first release, has version 9. */
val MIGRATION_9_10: Migration = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `group_delivery` ADD COLUMN `readAtMs` INTEGER")
    }
}
