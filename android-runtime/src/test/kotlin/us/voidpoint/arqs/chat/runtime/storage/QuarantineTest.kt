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

    private fun updateQuarantine(id: String, transform: (QuarantineEntity) -> QuarantineEntity) {
        val current = store.transportDao().quarantine(id) ?: error("missing quarantine $id")
        store.inTransaction { store.transportDao().updateQuarantine(transform(current)) }
    }
}