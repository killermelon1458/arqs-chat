package us.voidpoint.arqs.chat.runtime.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class QuarantineTest : StorageTest() {
    @Test
    fun quarantineCapacityIsBoundedByEntryCount() {
        val max = StorageLimits.MAX_QUARANTINE_ENTRIES
        for (index in 0 until max) {
            val entity = quarantine(
                id = "entry-$index",
                envelope = ByteArray(100) { it.toByte() },
                deadlineMs = 100_000L,
            )
            insertQuarantine(entity)
        }
        assertEquals(max, store.transportDao().quarantineStats().count)

        val overflow = quarantine(
            id = "overflow-entry",
            envelope = ByteArray(100) { it.toByte() },
            deadlineMs = 100_000L,
        )
        assertThrows(QuarantineCapacityException::class.java) {
            insertQuarantine(overflow)
        }
        assertEquals(max, store.transportDao().quarantineStats().count)
        assertNull(store.transportDao().quarantine("overflow-entry"))
    }

    @Test
    fun quarantineCapacityIsBoundedByTotalBytes() {
        val size = 21_000
        val fillCount = 49
        for (index in 0 until fillCount) {
            insertQuarantine(
                quarantine(
                    id = "bytes-$index",
                    envelope = ByteArray(size) { (it + index).toByte() },
                    deadlineMs = 100_000L,
                ),
            )
        }
        val stats = store.transportDao().quarantineStats()
        assertEquals(fillCount, stats.count)
        assertEquals(fillCount * size, stats.bytes)

        val overflow = quarantine(
            id = "overflow-bytes",
            envelope = ByteArray(20_000),
            deadlineMs = 100_000L,
        )
        assertThrows(QuarantineCapacityException::class.java) {
            insertQuarantine(overflow)
        }
        assertEquals(fillCount, store.transportDao().quarantineStats().count)
        assertNull(store.transportDao().quarantine("overflow-bytes"))

        updateQuarantine("bytes-0") { it.copy(deadlineMs = 1L) }
        assertEquals(listOf("bytes-0"), store.expiredQuarantine(2_000L).map { it.id })
        assertEquals(1, store.inTransaction { store.removeReleasedQuarantine(listOf("bytes-0")) })
        insertQuarantine(quarantine(id = "after-cleanup", envelope = ByteArray(1_000), deadlineMs = 100_000L))
        assertEquals(fillCount, store.transportDao().quarantineStats().count)
    }

    @Test
    fun quarantineRequiresExplicitReleaseAndPreservesTerminalMarker() {
        val future = quarantine(id = "future", envelope = ByteArray(10), deadlineMs = 100_000L)
        store.inTransaction { store.transportDao().insertQuarantine(future) }

        val terminal = quarantine(
            id = "terminal",
            envelope = ByteArray(20),
            deadlineMs = 100_000L,
            terminal = true,
        )
        insertQuarantine(terminal)

        val expired = quarantine(id = "expired", envelope = ByteArray(30), deadlineMs = 1L)
        store.inTransaction { store.transportDao().insertQuarantine(expired) }

        insertQuarantine(quarantine("unrelated", deadlineMs = 100_000L))
        assertNotNull(store.transportDao().quarantine("terminal"))
        assertEquals(listOf("expired"), store.expiredQuarantine(2_000L).map { it.id })
        assertEquals(1, store.inTransaction { store.removeReleasedQuarantine(listOf("expired")) })
        assertNull(store.transportDao().quarantine("expired"))
        assertNotNull(store.transportDao().quarantine("terminal"))
        assertNotNull(store.transportDao().quarantine("future"))
    }

    @Test
    fun quarantinePreservesEnvelopeBytesAndMetadata() {
        val envelope = ByteArray(64) { (it * 31).toByte() }
        val entity = quarantine(
            id = "bytes-and-metadata",
            envelope = envelope,
            contactId = "contact-1",
            relationshipId = "relationship-1",
            deadlineMs = 7_777L,
            state = QuarantineState.Eligible,
        )
        insertQuarantine(entity)

        val stored = store.transportDao().quarantine("bytes-and-metadata")!!
        assertArrayEquals(envelope, stored.envelope)
        assertEquals(envelope.size, stored.sizeBytes)
        assertEquals("contact-1", stored.contactId)
        assertEquals("relationship-1", stored.relationshipId)
        assertEquals(7_777L, stored.deadlineMs)
        assertEquals(QuarantineState.Eligible, stored.state)
        assertFalse(stored.terminal)
        assertNull(stored.processedAtMs)
        assertNull(stored.lastError)
    }

    @Test
    fun rejectFalseSizeAndKeepOriginalCustodyDeadline() {
        val entry = quarantine("id", ByteArray(40), deadlineMs = 4_000L)
        assertThrows(IllegalArgumentException::class.java) { insertQuarantine(entry.copy(sizeBytes = 1)) }
        assertThrows(IllegalArgumentException::class.java) { insertQuarantine(entry, now = 4_000L) }
        insertQuarantine(entry)
        val again = insertQuarantine(entry.copy(deadlineMs = 9_000L))
        assertEquals(4_000L, again.deadlineMs)
        assertThrows(IllegalArgumentException::class.java) {
            insertQuarantine(entry.copy(envelope = ByteArray(40) { 1 }))
        }
        assertEquals(40, store.transportDao().quarantineStats().bytes)
    }

    @Test
    fun heldCustodyHasItsOwnBoundsPerRelationshipAndInTotal() {
        fun held(id: String, relationship: String, size: Int = 100) = store.inTransaction {
            store.addHeld(
                quarantine(
                    id = StorageLimits.HELD_PREFIX + id, envelope = ByteArray(size),
                    relationshipId = relationship, deadlineMs = 1L,
                ),
            )
        }
        val perPeer = StorageLimits.MAX_HELD_ENTRIES_PER_RELATIONSHIP
        val peers = StorageLimits.MAX_HELD_ENTRIES / perPeer
        for (peer in 0 until peers) {
            repeat(perPeer) { assertTrue(held("$peer-$it", "rel-$peer")) }
            assertFalse(held("$peer-over", "rel-$peer"))
        }
        assertFalse("total", held("other", "rel-other"))
        assertTrue("already held", held("0-0", "rel-0"))

        // Neither budget counts against the other, and generic expiry skips held rows.
        assertEquals(0, store.transportDao().quarantineStats().count)
        insertQuarantine(quarantine("plain", deadlineMs = 100_000L))
        assertTrue(store.expiredQuarantine(2_000L).isEmpty())
        assertEquals(StorageLimits.MAX_HELD_ENTRIES, store.transportDao().heldQuarantine().size)
    }

    @Test
    fun heldCustodyIsBoundedByBytesPerRelationship() {
        fun held(id: String, relationship: String, size: Int) = store.inTransaction {
            store.addHeld(
                quarantine(
                    id = StorageLimits.HELD_PREFIX + id, envelope = ByteArray(size),
                    relationshipId = relationship, deadlineMs = 100_000L,
                ),
            )
        }
        val quarter = StorageLimits.MAX_HELD_BYTES_PER_RELATIONSHIP / 4
        repeat(4) { assertTrue(held("a$it", "a", quarter)) }
        assertFalse(held("a4", "a", 1))
        assertTrue(held("b", "b", quarter))
        assertThrows(IllegalArgumentException::class.java) {
            insertQuarantine(quarantine(StorageLimits.HELD_PREFIX + "c", deadlineMs = 100_000L))
        }
    }

    private fun updateQuarantine(id: String, transform: (QuarantineEntity) -> QuarantineEntity) {
        val current = store.transportDao().quarantine(id) ?: error("missing quarantine $id")
        store.inTransaction { store.transportDao().updateQuarantine(transform(current)) }
    }
}