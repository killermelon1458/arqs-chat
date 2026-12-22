package us.voidpoint.arqs.chat.runtime.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID

class PairingSessionStorageTest : StorageTest() {
    @Test
    fun protectedSessionPayloadSurvivesDatabaseReopenAndCanBeDeleted() {
        val id = UUID.randomUUID().toString()
        val protectedPayload = byteArrayOf(0x01, 0x7f, 0x00, 0x42)
        store.pairingSessionDao().saveSession(
            PairingSessionEntity(id = id, protectedPayload = protectedPayload),
        )

        store = fixture.reopen()

        assertArrayEquals(protectedPayload, store.pairingSessionDao().session(id)?.protectedPayload)
        assertEquals(listOf(id), store.pairingSessionDao().sessions().map { it.id })
        assertEquals(1, store.pairingSessionDao().deleteSession(id))
        assertNull(store.pairingSessionDao().session(id))
    }

    @Test
    fun savingSameSessionReplacesItsProtectedPayload() {
        val id = UUID.randomUUID().toString()
        store.pairingSessionDao().saveSession(PairingSessionEntity(id, byteArrayOf(1, 2)))
        store.pairingSessionDao().saveSession(PairingSessionEntity(id, byteArrayOf(3, 4)))

        assertArrayEquals(byteArrayOf(3, 4), store.pairingSessionDao().session(id)?.protectedPayload)
        assertEquals(1, store.pairingSessionDao().sessions().size)
    }
}
