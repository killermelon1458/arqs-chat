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
    ],
    version = 3,
    exportSchema = true,
)
abstract class ChatDatabase : RoomDatabase() {
    abstract fun installationDao(): AppDao

    abstract fun messageDao(): MessageDao

    abstract fun outboxDao(): OutboxDao

    abstract fun transportDao(): TransportDao

    abstract fun pairingSessionDao(): PairingSessionDao

    abstract fun fileDao(): FileDao

    companion object {
        const val VERSION: Int = 3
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