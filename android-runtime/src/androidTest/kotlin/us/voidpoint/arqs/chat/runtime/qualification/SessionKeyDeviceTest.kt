package us.voidpoint.arqs.chat.runtime.qualification

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.contract.PairingRole
import us.voidpoint.arqs.chat.contract.PairingStage
import us.voidpoint.arqs.chat.contract.Route
import us.voidpoint.arqs.chat.contract.SessionId
import us.voidpoint.arqs.chat.runtime.pairing.ChatStorePairingSessionStore
import us.voidpoint.arqs.chat.runtime.pairing.LOST_KEY_OBSERVATIONS
import us.voidpoint.arqs.chat.runtime.pairing.LOST_KEY_SPACING_MS
import us.voidpoint.arqs.chat.runtime.pairing.LostKeyConsequence
import us.voidpoint.arqs.chat.runtime.pairing.PairingSession
import us.voidpoint.arqs.chat.runtime.pairing.PairingSessionUnreadableException
import us.voidpoint.arqs.chat.runtime.security.AndroidSessionKeySource
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.chat.runtime.security.ChatE2eeSecurityStore
import us.voidpoint.arqs.chat.runtime.security.PairingSessionKeyProtector
import us.voidpoint.arqs.chat.runtime.storage.ChatDatabase
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.e2ee.android.AndroidKeystoreKeyProtector
import java.security.KeyStore
import java.util.UUID

/** KEY-R1 against the real Keystore. No network. */
@RunWith(AndroidJUnit4::class)
class SessionKeyDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "session-key.db"
    private val open = mutableListOf<ChatDatabase>()
    private val created = mutableSetOf<String>()
    private var now = 1_000_000L

    @Before fun clean() {
        context.deleteDatabase(name)
    }

    @After fun close() {
        open.forEach { it.close() }
        created.toList().forEach(::delete)
        context.deleteDatabase(name)
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun aliases(prefix: String) = keyStore().aliases().toList().filter { it.startsWith(prefix) }.toSet()

    private fun sessionAliases() = aliases("arqs-chat.pairing-session.")

    private fun identityAliases() = aliases("arqs-e2ee.identity.")

    /** Only session keys this test made. */
    private fun delete(alias: String) {
        require(alias.startsWith("arqs-chat.pairing-session.") && alias in created)
        keyStore().deleteEntry(alias)
        created -= alias
    }

    private fun reopen(): Pair<ChatStore, ChatStorePairingSessionStore> {
        open.forEach { it.close() }
        open.clear()
        val chat = ChatStore(Room.databaseBuilder(context, ChatDatabase::class.java, name).build().also { open += it })
        val identity = AndroidKeystoreKeyProtector.create(context)
        val protector = PairingSessionKeyProtector(chat, AndroidSessionKeySource(), identity::unwrap)
        return chat to ChatStorePairingSessionStore(chat, protector) { now }
    }

    private fun session() = PairingSession(
        id = SessionId(UUID.randomUUID()), mode = PairingMode.IdentityOnly, role = PairingRole.Initiator,
        stage = PairingStage.IdentityOnly, expiresAt = null, fingerprint = null, source = null, review = null,
        route = Route.Missing, remoteCompletionKnown = false, displayHint = null, error = null,
        exchangeId = UUID.randomUUID(), invitationId = null, invitationText = null, responseText = null,
        localIdentityId = null, expectedPeerIdentityId = null, origin = null, routeGeneration = null,
        contactUpdatedAtMs = null, linkId = null, linkOfferCode = null, linkOfferExpiresAt = null,
        relationshipId = null, replacing = false, createdAtMs = now,
    )

    private fun saveThree(store: ChatStorePairingSessionStore): List<PairingSession> {
        val before = sessionAliases()
        val sessions = List(3) { session().also(store::save) }
        val added = sessionAliases() - before
        created += added
        assertEquals(1, added.size)
        return sessions
    }

    /** A row the library protector really wrote. Its per-row identity key is left behind. */
    @Test fun aLibraryWrappedRowReadsAndMovesOnSave() {
        val (chat, store) = reopen()
        val legacy = ChatStorePairingSessionStore(chat, AndroidKeystoreKeyProtector.create(context)) { now }
        val session = session()
        legacy.save(session)
        fun firstByte() = chat.inTransaction {
            chat.pairingSessionDao().session(session.id.value.toString())!!.protectedPayload[0]
        }
        assertEquals(0x01.toByte(), firstByte())
        assertEquals(session.id, store.load(session.id)!!.id)
        assertEquals(0x01.toByte(), firstByte())
        val before = sessionAliases()
        store.save(session)
        created += sessionAliases() - before
        assertEquals(0xC1.toByte(), firstByte())
        assertEquals(session.id, store.load(session.id)!!.id)
    }

    @Test fun savesUseOneKeyAcrossReopenAndLeaveIdentityKeysAlone() {
        val identity = identityAliases()
        val sessions = saveThree(reopen().second)
        val store = reopen().second
        assertEquals(sessions.map { it.id }.toSet(), store.scan().sessions.map { it.id }.toSet())
        assertEquals(identity, identityAliases())
    }

    @Test fun aDeletedSessionKeyIsReportedAndRecoverableAndTheIdentityStillLoads() {
        val (chat, first) = reopen()
        val e2ee = ChatE2ee(ChatE2eeSecurityStore(chat), AndroidKeystoreKeyProtector.create(context))
        val fingerprint = e2ee.initializeIdentity()
        val identity = identityAliases()
        val sessions = saveThree(first)
        created.toList().forEach(::delete)

        val (reopened, store) = reopen()
        repeat(LOST_KEY_OBSERVATIONS) {
            sessions.forEach { s ->
                val failure = assertThrows(PairingSessionUnreadableException::class.java) { store.load(s.id) }
                assertTrue(failure.keyNotFound)
            }
            now += LOST_KEY_SPACING_MS
        }
        assertEquals(
            fingerprint,
            ChatE2ee(ChatE2eeSecurityStore(reopened), AndroidKeystoreKeyProtector.create(context)).fingerprintHex(),
        )
        val consequence = LostKeyConsequence.PairingUnrecoverableAndRelayLinkMayRemain
        val shown = store.lostKeyRows()
        assertEquals(3, shown.size)
        assertEquals(3, store.quarantineLostKey(shown, emptySet(), now, consequence).size)
        saveThree(store)
        assertEquals(identity, identityAliases())
    }
}
