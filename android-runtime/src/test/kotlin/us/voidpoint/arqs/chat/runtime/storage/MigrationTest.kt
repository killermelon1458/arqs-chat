package us.voidpoint.arqs.chat.runtime.storage

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.UUID
import androidx.room.Room
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.APPLICATION_CONTEXT
import us.voidpoint.arqs.chat.runtime.pairing.GcmTestProtector
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.chat.runtime.security.ChatE2eeSecurityStore
import us.voidpoint.arqs.e2ee.ApplicationContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class MigrationTest {
    private val context = RuntimeEnvironment.getApplication()
    private val protector = GcmTestProtector()

    private fun e2ee(chat: ChatStore) =
        ChatE2ee(ChatE2eeSecurityStore(chat), protector, ApplicationContext.of(APPLICATION_CONTEXT))

    /** Creates the tables of [version] from the exported schema of that build. */
    private fun createVersion(db: SQLiteDatabase, version: Int) {
        val path = "us.voidpoint.arqs.chat.runtime.storage.ChatDatabase/$version.json"
        val schema = JSONObject(File("schemas/$path").readText()).getJSONObject("database")
        val entities = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val entity = entities.getJSONObject(i)
            val name = entity.getString("tableName")
            db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", name))
            val indices = entity.optJSONArray("indices") ?: continue
            for (j in 0 until indices.length()) {
                db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", name))
            }
        }
        val setup = schema.getJSONArray("setupQueries")
        for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
        db.version = version
    }

    @Test
    fun versionOneDataAndTheIdentitySurvive() {
        // A real identity in a scratch database, whose library tables are then carried over.
        val scratch = StorageTestFixture()
        val fingerprint = e2ee(scratch.open()).initializeIdentity()
        scratch.closeDatabase()

        val name = "migration-${UUID.randomUUID()}"
        val file = context.getDatabasePath(name)
        file.parentFile!!.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            createVersion(db, 1)
            db.execSQL("ATTACH DATABASE '${scratch.file.absolutePath}' AS scratch")
            val extra = db.rawQuery(
                "SELECT name, sql FROM scratch.sqlite_master WHERE type = 'table' AND name NOT IN " +
                    "(SELECT name FROM main.sqlite_master) AND name NOT LIKE 'sqlite_%' " +
                    "AND name NOT IN ('file_transfer', 'chunk_transfer', 'room_table_modification_log', " +
                    "'group_chat', 'group_member', 'group_event', 'group_outbound', " +
                    "'group_message', 'group_delivery', 'link_fix')",
                null,
            ).use { c -> generateSequence { if (c.moveToNext()) c.getString(0) to c.getString(1) else null }.toList() }
            for ((table, sql) in extra) {
                db.execSQL(sql)
                db.execSQL("INSERT INTO main.`$table` SELECT * FROM scratch.`$table`")
            }
            db.execSQL(
                "INSERT INTO installation VALUES (1,'Available','Active','Me',NULL,4,'System',NULL,1,1,NULL,9)",
            )
            db.execSQL(
                "INSERT INTO contact (id,identityId,activeIdentityId,relationshipId,conversationId,peerName," +
                    "sharedNameRevision,nickname,avatarRef,trust,blocked,muted,pairingState,createdAtMs," +
                    "updatedAtMs,retiredAtMs) VALUES ('c','p','p','r','v','Peer',2,'Nick',NULL,'Verified',0,0," +
                    "'Paired',1,1,NULL)",
            )
            db.execSQL(
                "INSERT INTO message (id,conversationId,recipientIdentityId,senderIdentityId,direction," +
                    "contentType,content,contentDigest,replyToId,senderTimestampMs,evidence,sendStatus," +
                    "retryable,failureReason,acceptedAtMs,updatedAtMs) VALUES ('m','v','p','me','Outgoing'," +
                    "'text.v1','kept','d',NULL,1,'Read','Settled',0,NULL,1,1)",
            )
        }

        val database = Room.databaseBuilder(context, ChatDatabase::class.java, name)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)
            .allowMainThreadQueries().build()
        try {
            val chat = ChatStore(database)
            assertEquals("Me", chat.installation()!!.displayName)
            assertEquals("the profile is sent again", 8, chat.installation()!!.displayNameRevision)
            val contact = chat.installationDao().contact("c")!!
            assertEquals("Nick", contact.nickname)
            assertNull(contact.features)
            assertEquals(0, contact.receivedAvatarRevision)
            assertEquals(0, chat.installation()!!.avatarRevision)
            assertEquals("an older picture waits for consent", false, chat.installation()!!.shareAvatar)
            assertEquals("kept", chat.messageDao().history("v").single().content)
            assertNull(chat.fileDao().file("p", "me", "m"))
            assertEquals(fingerprint, e2ee(chat).fingerprintHex())
        } finally {
            database.close()
            context.deleteDatabase(name)
            scratch.close()
        }
    }

    /** The released versions 0.12.0 to 0.23.0 use version 5. */
    @Test
    fun versionFiveHistoriesAndQueuedWorkSurviveTheGroupTables() {
        val name = "migration-${UUID.randomUUID()}"
        val file = context.getDatabasePath(name)
        file.parentFile!!.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            createVersion(db, 5)
            db.execSQL(
                "INSERT INTO installation VALUES (1,'Available','Active','Me',NULL,4,'System',NULL,1,1,NULL,9,2,1)",
            )
            db.execSQL(
                "INSERT INTO message (id,conversationId,recipientIdentityId,senderIdentityId,direction," +
                    "contentType,content,contentDigest,replyToId,senderTimestampMs,evidence,sendStatus," +
                    "retryable,failureReason,acceptedAtMs,updatedAtMs) VALUES ('m','v','p','me','Outgoing'," +
                    "'text.v1','kept','d',NULL,1,'Queued','Queued',0,NULL,1,1)",
            )
            db.execSQL(
                "INSERT INTO outbox (id,kind,conversationId,recipientIdentityId,routeId,relationshipId," +
                    "generation,dedupeKey,payload,contentDigest,state,attemptCount,nextAttemptAtMs,lastError," +
                    "terminalReason,createdAtMs,updatedAtMs,postExpiryCount,lastPostExpiryAtMs) VALUES " +
                    "('o','Message','v','p','r','rel',0,'m',X'7B7D',NULL,'Pending',0,NULL,NULL,NULL,1,1,0,NULL)",
            )
        }
        val database = Room.databaseBuilder(context, ChatDatabase::class.java, name)
            .addMigrations(MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10).allowMainThreadQueries().build()
        try {
            val chat = ChatStore(database)
            assertEquals(0, chat.installation()!!.groupRefusals)
            assertEquals("nothing is sent again", 4L, chat.installation()!!.displayNameRevision)
            assertEquals("kept", chat.messageDao().history("v").single().content)
            assertEquals(OutboxState.Pending, chat.outboxDao().outbox("o")!!.state)
            assertEquals(emptyList<GroupEntity>(), chat.groupDao().groups("me"))
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    /** The released versions 0.24.0 to 0.28.0 use version 6. */
    @Test
    fun versionSixLosesOnlyWhatTheOldRouteRepairLeft() {
        val name = "migration-${UUID.randomUUID()}"
        val file = context.getDatabasePath(name)
        file.parentFile!!.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            createVersion(db, 6)
            for ((id, kind) in listOf("life:RepairWindow:c:x" to "life.RepairWindow", "life:Link:c:y" to "life.Link")) {
                db.execSQL(
                    "INSERT INTO cleanup_task (id,type,targetKind,targetId,state,attemptCount,nextAttemptAtMs," +
                        "lastError,terminalReason,createdAtMs,updatedAtMs) VALUES " +
                        "('$id','Other','$kind','y','Pending',0,NULL,NULL,NULL,1,1)",
                )
            }
        }
        val database = Room.databaseBuilder(context, ChatDatabase::class.java, name)
            .addMigrations(MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10).allowMainThreadQueries().build()
        try {
            val chat = ChatStore(database)
            assertEquals(listOf("life:Link:c:y"), chat.transportDao().dueCleanup(Long.MAX_VALUE, 10).map { it.id })
            assertEquals(emptyList<LinkFixEntity>(), chat.linkFixDao().all())
            assertEquals(0, chat.reactionDao().held())
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun versionEightKeepsHowFarGroupMessagesHaveCome() {
        val file = context.getDatabasePath(ChatDatabase.DATABASE_NAME).apply { parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            createVersion(db, 8)
            db.execSQL(
                "INSERT INTO group_delivery (member, messageId, localIdentity, groupId, evidence, sendStatus, retryable, " +
                    "failureReason, gone, updatedAtMs) VALUES ('m', 'id', 'me', 'g', 'ServerAccepted', 'Settled', 0, NULL, 0, 5)",
            )
        }
        val room = Room.databaseBuilder(context, ChatDatabase::class.java, ChatDatabase.DATABASE_NAME)
            .addMigrations(MIGRATION_8_9, MIGRATION_9_10).allowMainThreadQueries().build()
        try {
            val delivery = room.groupDao().delivery("m", "id")!!
            assertEquals(Evidence.ServerAccepted, delivery.evidence)
            assertEquals(null, delivery.acceptedFrame)
            assertEquals(false, delivery.paused)
        } finally {
            room.close()
        }
    }

    /** Version 9 is that of 0.37.5, the first release. */
    @Test
    fun theFirstReleaseKeepsWhoHasReadWhat() {
        val file = context.getDatabasePath(ChatDatabase.DATABASE_NAME).apply { parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            createVersion(db, 9)
            for ((member, evidence) in listOf("m" to "Read", "n" to "PeerAccepted")) db.execSQL(
                "INSERT INTO group_delivery (member, messageId, localIdentity, groupId, evidence, sendStatus, retryable, " +
                    "failureReason, gone, updatedAtMs, transferId, acceptedFrame, paused) " +
                    "VALUES ('$member', 'id', 'me', 'g', '$evidence', 'Settled', 0, NULL, 0, 5, 't', 7, 1)",
            )
        }
        val room = Room.databaseBuilder(context, ChatDatabase::class.java, ChatDatabase.DATABASE_NAME)
            .addMigrations(MIGRATION_9_10).allowMainThreadQueries().build()
        try {
            val deliveries = room.groupDao().deliveries("me", "id")
            assertEquals(listOf(Evidence.Read, Evidence.PeerAccepted), deliveries.map { it.evidence })
            assertEquals("no time is made up", listOf(null, null), deliveries.map { it.readAtMs })
            assertEquals(listOf("t", "t"), deliveries.map { it.transferId })
            assertEquals(listOf(7L, 7L), deliveries.map { it.acceptedFrame })
            assertEquals(listOf(true, true), deliveries.map { it.paused })
        } finally {
            room.close()
        }
    }
}
