package us.voidpoint.arqs.chat.runtime.qualification

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import us.voidpoint.arqs.chat.runtime.platform.AndroidChatRuntime
import us.voidpoint.arqs.chat.runtime.platform.CredentialSource
import us.voidpoint.arqs.chat.runtime.security.ChatE2ee
import us.voidpoint.arqs.chat.runtime.security.ChatE2eeSecurityStore
import us.voidpoint.arqs.chat.runtime.storage.ChatDatabase
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.e2ee.InspectedInvitation
import us.voidpoint.arqs.e2ee.InspectedResponse
import us.voidpoint.arqs.e2ee.PairingApproval
import us.voidpoint.arqs.e2ee.android.AndroidE2eeClock
import us.voidpoint.arqs.e2ee.android.AndroidKeystoreKeyProtector

/** First device check: real Keystore, E2EE library, Room files and runtime composition. No network. */
@RunWith(AndroidJUnit4::class)
class DeviceSmokeTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val names = listOf("smoke-a.db", "smoke-b.db")
    private val open = mutableListOf<ChatDatabase>()

    @Before fun clean() = names.forEach { context.deleteDatabase(it) }

    @After fun close() {
        open.forEach { it.close() }
        open.clear()
        clean()
    }

    private fun party(name: String): ChatE2ee {
        val database = Room.databaseBuilder(context, ChatDatabase::class.java, name).build().also { open += it }
        return ChatE2ee(
            ChatE2eeSecurityStore(ChatStore(database)),
            AndroidKeystoreKeyProtector.create(context),
            clock = AndroidE2eeClock.create(context),
        )
    }

    @Test fun identitiesPairSealAndSurviveReopen() {
        val alice = party(names[0])
        val bob = party(names[1])
        val aliceId = alice.initializeIdentity()
        bob.initializeIdentity()

        val invitation = bob.inspectArtifact(alice.createInvitation().text()) as InspectedInvitation
        val accepted = bob.acceptInvitation(invitation, PairingApproval.of(invitation.peerIdentityId))
        val response = alice.inspectArtifact(accepted.responseText()) as InspectedResponse
        val completed = alice.completePairing(response, PairingApproval.of(response.peerIdentityId))
        val sealed = alice.seal(completed.relationshipId, "device smoke".toByteArray()).envelopeBytes()

        open.forEach { it.close() }
        open.clear()

        assertEquals(aliceId, party(names[0]).fingerprintHex())
        val verified = party(names[1]).open(sealed).verifiedMessage
        assertNotNull(verified)
        assertArrayEquals("device smoke".toByteArray(), verified!!.payload())
    }

    @Test fun runtimeComposesAndMaintainsWithoutEnrollment() = runBlocking {
        context.deleteDatabase(ChatDatabase.DATABASE_NAME)
        val runtime = AndroidChatRuntime.create(context, CredentialSource { null })
        try {
            runtime.start()
            runtime.maintain()
            runtime.sync()
            runtime.schedule()
            runtime.stop()
        } finally {
            runtime.shutdown()
        }
        assertEquals(false, runtime.identityLost())
    }
}
