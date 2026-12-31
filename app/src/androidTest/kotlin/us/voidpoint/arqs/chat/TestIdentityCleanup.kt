package us.voidpoint.arqs.chat

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.voidpoint.arqs.chat.runtime.engine.AndroidCredentialKey
import us.voidpoint.arqs.chat.runtime.engine.CredentialVault
import us.voidpoint.arqs.chat.runtime.storage.ChatDatabase

/**
 * Deletes THIS installation's server identity with its own stored credential, for dedicated test
 * identities only. Does nothing unless run with `-e deleteTestIdentity true`. Never prints the key.
 * The caller clears app data afterward.
 */
@RunWith(AndroidJUnit4::class)
class TestIdentityCleanup {
    @Test
    fun deleteServerIdentity() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("deleteTestIdentity") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val vault = CredentialVault(
            context.getSharedPreferences("arqs-chat-credentials", Context.MODE_PRIVATE),
            AndroidCredentialKey::find, AndroidCredentialKey::obtain,
        )
        val servers = mutableListOf<Triple<String, String, String?>>()
        SQLiteDatabase.openDatabase(
            context.getDatabasePath(ChatDatabase.DATABASE_NAME).path, null, SQLiteDatabase.OPEN_READWRITE,
        ).use { db ->
            db.rawQuery("SELECT origin, credentialRef, defaultEndpoint FROM server", null).use {
                while (it.moveToNext()) servers += Triple(it.getString(0), it.getString(1), it.getString(2))
            }
        }
        var deleted = 0
        for ((origin, ref, endpoint) in servers) {
            val key = vault.apiKey(ref) ?: continue
            check(origin.startsWith("https://"))
            val first = delete(origin, key)
            check(first in 200..299 || first == 401) { "identity deletion returned $first" }
            assertEquals(401, delete(origin, key))
            deleted++
            instrumentation.sendStatus(0, Bundle().apply { putString("deletedEndpoint", "$endpoint status=$first") })
        }
        instrumentation.sendStatus(0, Bundle().apply { putString("deletedIdentities", "$deleted of ${servers.size}") })
        assertEquals(servers.size, deleted)
    }

    private fun delete(origin: String, key: String): Int {
        val connection = URL("$origin/identity").openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "DELETE"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 30_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("X-ARQS-API-Key", key)
            connection.responseCode
        } finally {
            connection.disconnect()
        }
    }
}
