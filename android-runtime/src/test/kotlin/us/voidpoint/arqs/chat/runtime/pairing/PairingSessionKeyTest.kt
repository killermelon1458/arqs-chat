package us.voidpoint.arqs.chat.runtime.pairing

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ChatError
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.NextAction
import us.voidpoint.arqs.chat.contract.PairingMode
import us.voidpoint.arqs.chat.runtime.security.PairingSessionKeyProtector
import us.voidpoint.arqs.chat.runtime.storage.PairingSessionEntity
import us.voidpoint.arqs.e2ee.android.KeystoreKeyException
import us.voidpoint.arqs.e2ee.store.KeyUnavailableException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One app-owned key for all pairing-session rows (KEY-R1). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PairingSessionKeyTest {
    private val keys = InMemorySessionKeys()
    private val alice = TestParty(sessionKeys = keys)

    @After fun tearDown() = alice.close()

    private val consequence = LostKeyConsequence.PairingUnrecoverableAndRelayLinkMayRemain

    private fun payload(rowId: String): ByteArray? =
        alice.chatStore.inTransaction { alice.chatStore.pairingSessionDao().session(rowId)?.protectedPayload }

    private fun write(rowId: String, bytes: ByteArray) = alice.chatStore.inTransaction {
        alice.chatStore.pairingSessionDao().saveSession(PairingSessionEntity(rowId, bytes))
    }

    private fun rows(): Map<String, List<Byte>> = alice.chatStore.inTransaction {
        alice.chatStore.pairingSessionDao().sessions().associate { it.id to it.protectedPayload.toList() }
    }

    private fun current(): String? = payload("key:current")?.let { String(it) }

    private fun start() = alice.start(PairingMode.IdentityOnly)

    private fun store() = alice.coordinator.store

    private fun id(session: PairingSession) = session.id.value.toString()

    private fun startError(): ChatError = alice.coordinator.startPairing(PairingMode.IdentityOnly, null).rejected()

    private val retry = ChatError(ErrorCode.KeyUnavailable, true, NextAction.Retry)
    private val review = ChatError(ErrorCode.KeyUnavailable, false, NextAction.Review)

    private fun recovery() = alice.coordinator.recoverPending()

    private fun shown() = (alice.coordinator.lostSessionKeyPairings() as Admission.Accepted<Set<String>>).value

    private fun preview() = shown().size

    /** Previews, then confirms exactly what was shown. */
    private fun bulk() = alice.coordinator.quarantineLostSessionKey(shown(), consequence)

    private fun accepted() = (bulk() as Admission.Accepted<List<QuarantinedSession>>).value

    private fun refused() = (bulk() as Admission.Rejected).error

    /** Three spaced observations of whatever the rows report now. */
    private fun confirm() {
        repeat(LOST_KEY_OBSERVATIONS) {
            recovery()
            alice.clock.nowMillis += LOST_KEY_SPACING_MS
        }
    }

    @Test
    fun manySavesShareOneKeyWithARecognisablePrefix() {
        val sessions = List(5) { start() }
        assertEquals(1, keys.generated)
        val alias = current()!!
        assertTrue(Regex("arqs-chat\\.pairing-session\\.[0-9a-f]{32}").matches(alias))
        assertFalse(alias.startsWith("arqs-e2ee."))
        alice.restart()
        assertEquals(sessions.map { it.id }.toSet(), recovery().sessions.map { it.id }.toSet())
        assertEquals(1, keys.generated)
    }

    @Test
    fun concurrentFirstSavesAndSavesInAnOuterTransactionMakeOneKey() {
        val model = TestParty().use { it.start(PairingMode.IdentityOnly) }
        val store = store()
        val go = CountDownLatch(1)
        val done = CountDownLatch(4)
        val workers = List(4) { i ->
            thread {
                go.await()
                val session = model.copy(id = us.voidpoint.arqs.chat.contract.SessionId(java.util.UUID.randomUUID()))
                if (i % 2 == 0) store.save(session) else alice.chatStore.inTransaction { store.save(session) }
                done.countDown()
            }
        }
        go.countDown()
        assertTrue("deadlock", done.await(30, TimeUnit.SECONDS))
        workers.forEach { it.join() }
        assertEquals(1, keys.generated)
        assertEquals(4, store.scan().sessions.size)
    }

    @Test
    fun aRolledBackFirstSaveLeavesNoRecord() {
        val model = TestParty().use { it.start(PairingMode.IdentityOnly) }
        assertThrows(IllegalStateException::class.java) {
            alice.chatStore.inTransaction {
                alice.coordinator.store.save(model)
                error("roll back")
            }
        }
        assertNull(current())
        assertTrue(rows().isEmpty())
        start()
        assertEquals(2, keys.generated)
    }

    private fun failure(block: () -> Unit): KeyUnavailableException =
        assertThrows(KeyUnavailableException::class.java) { block() }

    @Test
    fun blobsAreBoundToTheirRowAndHeader() {
        val protector = alice.sessionProtector()
        val data = "row-a".toByteArray()
        val blob = protector.wrap("secret".toByteArray(), data)
        assertArrayEquals("secret".toByteArray(), protector.unwrap(blob, data))
        assertTrue(failure { protector.unwrap(blob, "row-b".toByteArray()) }.permanent)
        val aliasEnd = 2 + (blob[1].toInt() and 0xff)
        fun flipped(at: Int) = blob.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }
        // Version, IV length, IV, ciphertext.
        for (at in listOf(0, aliasEnd, aliasEnd + 1, blob.size - 1)) {
            assertTrue("$at", failure { protector.unwrap(flipped(at), data) }.permanent)
        }
        // Another well-formed alias that names no key is not found, never plaintext.
        val last = aliasEnd - 1
        val other = blob.copyOf().also { it[last] = if (it[last] == '0'.code.toByte()) '1'.code.toByte() else '0'.code.toByte() }
        val missing = failure { protector.unwrap(other, data) }
        assertFalse(missing.permanent)
        assertTrue((missing.cause as KeystoreKeyException).keyNotFound)
        // An edited alias that is a key still fails authentication.
        val spare = String(other, 2, aliasEnd - 2)
        keys.generate(spare)
        assertTrue(failure { protector.unwrap(other, data) }.permanent)
        // A legacy first byte reaches the legacy protector, which rejects it.
        assertTrue(failure { protector.unwrap(blob.copyOf().also { it[0] = 1 }, data) }.permanent)
        for (bad in listOf(byteArrayOf(), byteArrayOf(0x42), blob.copyOf(4), blob.copyOf(aliasEnd + 3))) {
            assertTrue(failure { protector.unwrap(bad, data) }.permanent)
        }
    }

    @Test
    fun temporaryErrorsChangeNothingAndOnlyNotFoundCounts() {
        start()
        val before = rows()
        for (injected in listOf<() -> Exception>(
            { UnrecoverableKeyException("x") }, { ProviderException("x") }, { RuntimeException("x") },
        )) {
            keys.loadFailure = injected
            confirm()
            val row = recovery().unreadable.single()
            assertEquals(UnreadableSession.Unavailable, row.reason)
            assertFalse(row.keyNotFound)
            assertEquals(before, rows())
        }
        keys.loadFailure = null
        keys.existsFailure = { RuntimeException("x") }
        confirm()
        assertFalse(recovery().unreadable.single().keyNotFound)
        assertEquals(before, rows())
        keys.existsFailure = null
        keys.keys.clear()
        assertTrue(recovery().unreadable.single().keyNotFound)
        assertEquals(before.size + 1, rows().size)
    }

    @Test
    fun aTamperedCurrentRecordNeverReachesAnIdentityKeyOrOverwritesOne() {
        start()
        val first = current()!!
        val original = keys.keys.getValue(first)
        val identity = "arqs-e2ee.identity." + "a".repeat(32)
        for (value in listOf(identity, "arqs-chat.pairing-session.XYZ", first + "\n")) {
            write("key:current", value.toByteArray())
            start()
            assertNotEquals(value, current())
        }
        assertFalse(identity in keys.asked)
        assertThrows(IllegalArgumentException::class.java) { keys.generate(identity) }
        assertThrows(IllegalStateException::class.java) { keys.generate(first) }
        assertEquals(original, keys.keys.getValue(first))

        // Another well-formed alias: nothing is generated over an existing key.
        write("key:current", first.toByteArray())
        val generated = keys.generated
        start()
        assertEquals(generated, keys.generated)

        keys.existsFailure = { RuntimeException("x") }
        assertThrows(RuntimeException::class.java) { keys.generate("arqs-chat.pairing-session." + "b".repeat(32)) }
        assertEquals(retry, startError())
        assertEquals(first, current())
        assertEquals(generated, keys.generated)
    }

    @Test
    fun aMissingKeyBlocksSavingUntilTheUserSetsItsRowsAside() {
        val first = start()
        val second = start()
        val damaged = start()
        // Permanently unreadable in the same group, and a row without a session identifier.
        write(id(damaged), payload(id(damaged))!!.let { it.copyOf(2 + it[1].toInt() + 3) })
        write("not-a-uuid", payload(id(first))!!)
        keys.keys.clear()
        val before = rows()

        assertEquals(retry, startError())
        assertEquals(1, keys.generated)
        assertEquals(before, rows())
        assertEquals(0, preview())
        assertEquals(ErrorCode.KeyUnavailable, refused().code)

        confirm()
        assertEquals(review, startError())
        assertEquals(
            review,
            (alice.coordinator.quarantineSession(id(first)) as Admission.Rejected).error,
        )
        assertEquals(1, keys.generated)
        assertEquals(3, preview())
        assertTrue(recovery().quarantined.isEmpty())

        val records = accepted()
        assertEquals(setOf(id(first), id(second), id(damaged)), records.map { it.rowId }.toSet())
        assertEquals(2, records.count { it.reason == UnreadableSession.KeyMissing })
        assertNull(current())
        for ((rowId, bytes) in before) if (rowId != "key:current" && !rowId.startsWith("missing:")) {
            assertEquals(bytes, payload(rowId)!!.toList())
        }

        val after = rows()
        assertEquals(ErrorCode.Invalid, refused().code)
        assertEquals(after, rows())

        val fresh = start()
        assertEquals(2, keys.generated)
        assertEquals(listOf(fresh.id), alice.coordinator.store.scan().sessions.map { it.id })
        assertEquals(3, recovery().quarantined.size)
    }

    @Test
    fun aRowThatReadsOrFailsTemporarilyKeepsItsKeyOutOfTheBulkAction() {
        start()
        val other = start()
        val before = rows()
        // Both rows read.
        assertEquals(ErrorCode.Invalid, refused().code)
        // One row not yet confirmed, then confirmed but now failing another way.
        val alias = current()!!
        val key = keys.keys.remove(alias)!!
        assertEquals(ErrorCode.KeyUnavailable, refused().code)
        confirm()
        assertEquals(2, preview())
        keys.loadFailure = { ProviderException("x") }
        keys.keys[alias] = key
        assertEquals(ErrorCode.KeyUnavailable, refused().code)
        assertTrue(recovery().quarantined.isEmpty())
        assertEquals(before.getValue(id(other)), payload(id(other))!!.toList())
        assertEquals(alias, current())
    }

    @Test
    fun theActionRefusesUnlessExactlyTheShownRowsQualify() {
        val first = start()
        val second = start()
        keys.keys.clear()
        recovery()
        alice.clock.nowMillis += LOST_KEY_SPACING_MS
        recovery()
        alice.clock.nowMillis += LOST_KEY_SPACING_MS
        // Nothing confirmed yet at preview time; the action's own observation confirms both.
        val none = emptySet<String>()
        val refusal = alice.coordinator.quarantineLostSessionKey(none, consequence) as Admission.Rejected
        assertEquals(ErrorCode.KeyUnavailable, refusal.error.code)
        assertTrue(recovery().quarantined.isEmpty())
        val both = setOf(id(first), id(second))
        assertEquals(both, shown())
        for (stale in listOf(none, setOf(id(first)), both + "other")) {
            assertTrue(alice.coordinator.quarantineLostSessionKey(stale, consequence) is Admission.Rejected)
        }
        assertTrue(recovery().quarantined.isEmpty())
        assertTrue(alice.coordinator.quarantineLostSessionKey(both, consequence) is Admission.Accepted)
    }

    @Test
    fun anInvalidatedKeyWithATemporarilyFailingRowIsNotSetAside() {
        start()
        start()
        val alias = current()!!
        var calls = 0
        // Each pass reads the two rows twice; the second row fails temporarily both times.
        keys.loadFailure = {
            calls++
            if (calls == 2 || calls == 4) ProviderException("x")
            else android.security.keystore.KeyPermanentlyInvalidatedException()
        }
        assertTrue(store().lostKeyRows().isEmpty())
        assertTrue(calls >= 4)
        calls = 0
        assertTrue(store().quarantineLostKey(emptySet(), emptySet(), alice.clock.nowMillis, consequence).isEmpty())
        assertTrue(calls >= 4)
        assertTrue(recovery().quarantined.isEmpty())
        assertEquals(alias, current())
        keys.loadFailure = null
        keys.invalidated += alias
        assertEquals(2, preview())
    }

    @Test
    fun aWrapFailureInsideAnOuterTransactionRollsItAllBack() {
        val model = TestParty().use { it.start(PairingMode.IdentityOnly) }
        keys.loadFailure = { ProviderException("x") }
        assertThrows(PairingSessionKeyException::class.java) {
            alice.chatStore.inTransaction {
                write("outer", byteArrayOf(1))
                alice.coordinator.store.save(model)
            }
        }
        // The key was generated, but neither its record nor the outer write survived.
        assertEquals(1, keys.generated)
        assertTrue(rows().isEmpty())
    }

    @Test
    fun aKeyThatIsNoLongerCurrentCanStillBeSetAside() {
        val old = start()
        val oldAlias = current()!!
        write("key:current", "gone".toByteArray())
        val recent = start()
        val newAlias = current()!!
        keys.keys.remove(oldAlias)
        confirm()
        assertEquals(listOf(id(old)), accepted().map { it.rowId })
        assertEquals(newAlias, current())
        assertEquals(listOf(recent.id), alice.coordinator.store.scan().sessions.map { it.id })
    }

    @Test
    fun anUnusableKeyThatNoRowNeedsIsReplacedBySaving() {
        for (invalidate in listOf(true, false)) {
            val session = start()
            val alias = current()!!
            if (invalidate) keys.invalidated += alias else keys.keys.remove(alias)
            // Deleting the only row naming it leaves nothing that depends on the key.
            alice.coordinator.store.delete(session.id)
            start()
            assertNotEquals(alias, current())
            keys.invalidated.clear()
            alice.coordinator.store.scan().sessions.forEach { alice.coordinator.store.delete(it.id) }
        }
    }

    @Test
    fun anInvalidatedKeyWithRowsNeedsTheUser() {
        val session = start()
        val alias = current()!!
        keys.invalidated += alias
        assertEquals(review, startError())
        assertEquals(UnreadableSession.KeyRejected, recovery().unreadable.single().reason)
        assertEquals(alias, current())
        assertEquals(1, preview())
        assertEquals(listOf(id(session)), accepted().map { it.rowId })
        assertNull(current())
        start()
        assertNotEquals(alias, current())
    }

    @Test
    fun aPersistentlyAmbiguousKeyIsOnlyEverRetried() {
        start()
        val alias = current()!!
        for (injected in listOf<() -> Exception>({ UnrecoverableKeyException("x") }, { ProviderException("x") })) {
            keys.loadFailure = injected
            confirm()
            val before = rows()
            assertEquals(retry, startError())
            assertEquals(ErrorCode.KeyUnavailable, refused().code)
            assertEquals(before, rows())
            assertEquals(alias, current())
        }
        assertEquals(1, keys.generated)
    }

    @Test
    fun generationFailureIsTemporaryAndNeverIdentityLoss() {
        keys.createFailure = { android.security.keystore.KeyPermanentlyInvalidatedException() }
        assertEquals(retry, startError())
        assertNull(current())
        assertTrue(rows().isEmpty())
    }

    @Test
    fun aReturnedKeyMakesRowsReadableAndSavingUsesTheCurrentKey() {
        val session = start()
        val oldAlias = current()!!
        val key = keys.keys.remove(oldAlias)!!
        confirm()
        accepted()
        start()
        keys.keys[oldAlias] = key
        val recovered = alice.coordinator.store.scan()
        assertTrue(session.id in recovered.sessions.map { it.id })
        assertTrue(recovered.quarantined.isEmpty())
        alice.coordinator.store.save(alice.coordinator.session(session.id)!!)
        val protector = alice.sessionProtector() as PairingSessionKeyProtector
        assertEquals(current(), protector.aliasOf(payload(id(session))!!))
    }

    @Test
    fun aLegacyRowReadsAndMovesOnSave() {
        val session = start()
        val protector = alice.sessionProtector() as PairingSessionKeyProtector
        val data = id(session).toByteArray()
        val plaintext = protector.unwrap(payload(id(session))!!, data)
        // The library's blobs start 0x01; the harness protector's do not, so mark them here.
        val legacy = PairingSessionKeyProtector(alice.chatStore, keys) { wrapped, associated ->
            alice.protector.unwrap(wrapped.copyOfRange(1, wrapped.size), associated)
        }
        val row = byteArrayOf(1) + alice.protector.wrap(plaintext, data)
        write(id(session), row)
        assertArrayEquals(plaintext, legacy.unwrap(row, data))
        val store = ChatStorePairingSessionStore(alice.chatStore, legacy) { alice.clock.nowMillis }
        val loaded = store.load(session.id)!!
        assertArrayEquals(row, payload(id(session)))

        alice.protector.missingKeys += id(session)
        repeat(LOST_KEY_OBSERVATIONS - 1) {
            assertThrows(PairingSessionUnreadableException::class.java) { store.load(session.id) }
            alice.clock.nowMillis += LOST_KEY_SPACING_MS
        }
        val confirmed = assertThrows(PairingSessionUnreadableException::class.java) { store.load(session.id) }
        assertTrue(confirmed.keyMissingConfirmed)
        // Not a session alias, so only the single-row action covers it.
        assertTrue(store.lostKeyRows().isEmpty())
        alice.protector.missingKeys.clear()

        store.save(loaded)
        assertEquals(current(), legacy.aliasOf(payload(id(session))!!))
    }
}
