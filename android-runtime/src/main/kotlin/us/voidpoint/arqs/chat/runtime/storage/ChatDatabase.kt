package us.voidpoint.arqs.chat.runtime.storage

import androidx.room.Database
import androidx.room.RoomDatabase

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
    ],
    version = 1,
    exportSchema = true,
)
abstract class ChatDatabase : RoomDatabase() {
    abstract fun installationDao(): AppDao

    abstract fun messageDao(): MessageDao

    abstract fun outboxDao(): OutboxDao

    abstract fun transportDao(): TransportDao

    abstract fun pairingSessionDao(): PairingSessionDao

    companion object {
        const val VERSION: Int = 1
        const val DATABASE_NAME: String = "arqs-chat.db"
    }
}