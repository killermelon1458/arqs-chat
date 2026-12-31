package us.voidpoint.arqs.chat.runtime.storage

import android.database.sqlite.SQLiteDatabase
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RuntimeEnvironment

class SchemaExportTest : StorageTest() {
    @Test
    fun schemaExportIsVersionTwoWithExpectedConstraints() {
        val schema = schemaJson()
        val database = JSONObject(schema).getJSONObject("database")
        assertEquals(2, database.getInt("version"))
        assertEquals(15, database.getJSONArray("entities").length())

        val expectedTables = setOf(
            "installation",
            "contact",
            "conversation",
            "message",
            "message_dedup",
            "message_tombstone",
            "outbox",
            "outbox_attempt",
            "receipt_intent",
            "server",
            "route",
            "quarantine",
            "cleanup_task",
            "pairing_session",
            "file_transfer",
        )
        expectedTables.forEach { table(it) }

        assertEquals(listOf("localOrder"), primaryKeyColumns("message"))
        assertTrue(primaryKeyAutoGenerate("message"))
        assertEquals(
            listOf("recipientIdentityId", "senderIdentityId", "messageId"),
            primaryKeyColumns("message_dedup"),
        )
        assertEquals(
            listOf("recipientIdentityId", "senderIdentityId", "messageId"),
            primaryKeyColumns("message_tombstone"),
        )
        assertEquals(
            listOf("outboxId", "attemptNumber"),
            primaryKeyColumns("outbox_attempt"),
        )

        assertTrue(uniqueIndex("contact", "activeIdentityId").getBoolean("unique"))
        assertTrue(uniqueIndex("contact", "conversationId").getBoolean("unique"))
        assertTrue(uniqueIndex("message", "recipientIdentityId", "senderIdentityId", "id").getBoolean("unique"))
        assertTrue(uniqueIndex("outbox", "recipientIdentityId", "kind", "dedupeKey").getBoolean("unique"))
        assertTrue(uniqueIndex("receipt_intent", "recipientIdentityId", "kind", "targetMessageId").getBoolean("unique"))
        assertTrue(uniqueIndex("route", "linkId").getBoolean("unique"))
        assertTrue(uniqueIndex("route", "activeKey").getBoolean("unique"))
        assertTrue(uniqueIndex("server", "activeKey").getBoolean("unique"))

        assertTrue(notNull("message", "id"))
        assertTrue(notNull("message", "contentDigest"))
        assertTrue(notNull("message", "senderIdentityId"))
        assertTrue(notNull("outbox", "dedupeKey"))
        assertTrue(notNull("quarantine", "envelope"))
        assertTrue(notNull("quarantine", "sizeBytes"))
        assertTrue(notNull("pairing_session", "protectedPayload"))
    }

    @Test
    fun generatedRoomImplementationExists() {
        val implementation = Class.forName("us.voidpoint.arqs.chat.runtime.storage.ChatDatabase_Impl")
        assertTrue(ChatDatabase::class.java.isAssignableFrom(implementation))
    }

    @Test
    fun incompatibleSchemaVersionIsRejectedWithoutDestructiveFallback() {
        installation()
        val c = contact()
        val message = incoming(conversationId = c.conversationId)
        accept(recipient, message)

        val database = fixture.database()
        database.openHelper.writableDatabase.execSQL("PRAGMA user_version = 99")
        database.openHelper.writableDatabase.execSQL("CREATE TABLE sentinel (id INTEGER PRIMARY KEY, value TEXT NOT NULL)")
        database.openHelper.writableDatabase.execSQL("INSERT INTO sentinel (id, value) VALUES (1, 'keep')")
        fixture.closeDatabase()

        val reopened = fixture.open()
        assertThrows(Exception::class.java) { reopened.installation() }

        val raw = SQLiteDatabase.openDatabase(fixture.file.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            raw.rawQuery("SELECT value FROM sentinel WHERE id = 1", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("keep", cursor.getString(0))
            }
            raw.rawQuery("SELECT COUNT(*) FROM installation", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }
            raw.rawQuery("SELECT COUNT(*) FROM message", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }
        } finally {
            raw.close()
        }
    }

    private fun schemaJson(): String {
        val assets = RuntimeEnvironment.getApplication().assets
        val assetPath = "us.voidpoint.arqs.chat.runtime.storage.ChatDatabase/2.json"
        return try {
            assets.open(assetPath).bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            val disk = File("schemas/$assetPath")
            if (disk.exists()) disk.readText()
            else error("schema export not found at assets/$assetPath or $disk; assets root: ${assets.list("")?.toList() ?: emptyList()}")
        }
    }

    private fun database(): JSONObject = JSONObject(schemaJson()).getJSONObject("database")

    private fun table(name: String): JSONObject {
        val entities = database().getJSONArray("entities")
        for (index in 0 until entities.length()) {
            val entity = entities.getJSONObject(index)
            if (entity.getString("tableName") == name) return entity
        }
        throw AssertionError("missing table $name")
    }

    private fun primaryKeyColumns(name: String): List<String> {
        val primaryKey = table(name).getJSONObject("primaryKey")
        val columns = primaryKey.getJSONArray("columnNames")
        return (0 until columns.length()).map { columns.getString(it) }
    }

    private fun primaryKeyAutoGenerate(name: String): Boolean =
        table(name).getJSONObject("primaryKey").getBoolean("autoGenerate")

    private fun uniqueIndex(name: String, vararg columns: String): JSONObject {
        val indices = table(name).getJSONArray("indices")
        for (index in 0 until indices.length()) {
            val candidate = indices.getJSONObject(index)
            if (!candidate.getBoolean("unique")) continue
            val actual = (0 until candidate.getJSONArray("columnNames").length())
                .map { candidate.getJSONArray("columnNames").getString(it) }
            if (actual == columns.toList()) return candidate
        }
        throw AssertionError("missing unique index (${"$name"}(${columns.joinToString(", ")}))")
    }

    private fun notNull(table: String, column: String): Boolean {
        val fields = table(table).getJSONArray("fields")
        for (index in 0 until fields.length()) {
            val field = fields.getJSONObject(index)
            if (field.getString("columnName") == column) return field.getBoolean("notNull")
        }
        throw AssertionError("missing column $table.$column")
    }
}