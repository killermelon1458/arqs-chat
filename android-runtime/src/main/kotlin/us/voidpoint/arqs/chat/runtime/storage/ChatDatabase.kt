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
    ],
    version = 5,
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

    companion object {
        const val VERSION: Int = 4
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
