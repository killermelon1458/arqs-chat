package us.voidpoint.arqs.chat.runtime.security

import us.voidpoint.arqs.chat.contract.APPLICATION_CONTEXT
import us.voidpoint.arqs.chat.runtime.storage.StorageTestFixture
import us.voidpoint.arqs.e2ee.ApplicationContext
import us.voidpoint.arqs.e2ee.CreatedInvitation
import us.voidpoint.arqs.e2ee.E2ee
import us.voidpoint.arqs.e2ee.E2eeConfig
import us.voidpoint.arqs.e2ee.E2eeClock
import us.voidpoint.arqs.e2ee.E2eeException
import us.voidpoint.arqs.e2ee.InspectedInvitation
import us.voidpoint.arqs.e2ee.store.KeyProtector
import us.voidpoint.arqs.e2ee.store.KeyUnavailableException
import us.voidpoint.arqs.e2ee.store.SecurityStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.charset.StandardCharsets
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class ChatE2eeTest {

    private class TestKeyProtector : KeyProtector {
        private val entries = Collections.synchronizedMap(linkedMapOf<String, ByteArray>())
        private var next = 0L

        override fun wrap(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
            val id = next.toString()
            next += 1
            entries[id] = plaintext.copyOf()
            return id.toByteArray(StandardCharsets.UTF_8)
        }

        override fun unwrap(wrapped: ByteArray, associatedData: ByteArray): ByteArray {
            return entries[String(wrapped, StandardCharsets.UTF_8)]
                ?: throw KeyUnavailableException(true, "wrapped key is unknown to the test double")
        }
    }

    private fun newFacade(store: SecurityStore, protector: KeyProtector): ChatE2ee {
        return ChatE2ee(
            store = store,
            protector = protector,
            context = ApplicationContext.of(APPLICATION_CONTEXT),
            config = E2eeConfig.defaults(),
            clock = E2eeClock.system(),
        )
    }

    @Test
    fun explicitInitializationLoadsSameIdentityAndInspectionEstablishesNoTrust() {
        val fixture = StorageTestFixture()
        try {
            val chatStore = fixture.open()
            val store: SecurityStore = ChatE2eeSecurityStore(chatStore)
            val protector = TestKeyProtector()

            val setup = newFacade(store, protector)
            val fingerprint = setup.initializeIdentity()
            assertTrue(fingerprint.isNotEmpty())
            assertEquals(64, fingerprint.length)

            assertThrows(E2eeException::class.java) { setup.initializeIdentity() }

            val loaded = newFacade(store, protector)
            assertEquals(fingerprint, loaded.fingerprintHex())
            assertEquals(E2ee.IdentityStatus.PRESENT, E2ee.probe(store))

            val created: CreatedInvitation = loaded.createInvitation()
            val inspected = loaded.inspectArtifact(created.text())
            assertTrue(inspected is InspectedInvitation)
            val invitation = inspected as InspectedInvitation
            assertEquals(created.invitationId, invitation.invitationId)
            assertEquals(fingerprint, invitation.peerIdentityId.toHex())
            assertTrue(loaded.relationships().isEmpty())
        } finally {
            fixture.close()
        }
    }
}
