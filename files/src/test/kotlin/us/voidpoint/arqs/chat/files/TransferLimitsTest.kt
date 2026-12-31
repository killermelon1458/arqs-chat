package us.voidpoint.arqs.chat.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferLimitsTest {
    /** Stands in for TACR: proportional to the chunk size, which is all these tests rely on. */
    private val capacity = ChunkedCapacity { _, chunk -> chunk * 1000 }

    private fun limits(packet: Long, memory: Long = FileLimits.DEFAULT_MEMORY_PAYLOAD) =
        FileLimits({ packet }, memory)

    @Test
    fun budgetsMatchTheDesignTable() {
        assertEquals(196_061, limits(262_144).frameBudget())
        assertEquals(785_885, limits(1_048_576).frameBudget())
        assertEquals(5_699_453, limits(7_600_000, 16L shl 20).frameBudget())
        val plan = limits(262_144).chunkPlan(capacity)!!
        assertEquals(196_025, plan.chunkSize)
        assertEquals(FileLimit(196_025_000, LimitCause.PacketLimit), plan.limit)
    }

    @Test
    fun memoryAndPeerBoundTheFrame() {
        val small = limits(7_600_000, 1L shl 20).chunkPlan(capacity)!!
        assertEquals((1L shl 20) - 6, small.frameBudget)
        assertEquals(LimitCause.Memory, small.limit.cause)
        val peer = limits(262_144).chunkPlan(capacity, peerFrameBudget = 100_036)!!
        assertEquals(100_000, peer.chunkSize)
        assertEquals(LimitCause.Memory, peer.limit.cause)
        assertNull(limits(262_144).chunkPlan(capacity, peerFrameBudget = 36))
        assertEquals(1, limits(262_144).chunkPlan(capacity, peerFrameBudget = 37)!!.chunkSize)
    }

    @Test
    fun storageIsTheCauseWhenItIsSmaller() {
        val destination = limits(262_144).chunkPlan(capacity, destinationFree = 1_000_000)!!.limit
        assertEquals(LimitCause.Storage, destination.cause)
        assertTrue(storageNeeded(destination.bytes, 196_025) <= 1_000_000)
        assertTrue(storageNeeded(destination.bytes + 1, 196_025) > 1_000_000)
        assertEquals(
            FileLimit(5, LimitCause.Storage),
            limits(262_144).chunkPlan(capacity, sourceCopyFree = 5)!!.limit,
        )
        assertEquals(0, limits(262_144).chunkPlan(capacity, destinationFree = -1)!!.limit.bytes)
    }

    @Test
    fun largeValuesDoNotOverflow() {
        assertEquals(Long.MAX_VALUE, storageNeeded(Long.MAX_VALUE, 1))
        val fits = largestStorable(Long.MAX_VALUE, 196_025)
        assertTrue(fits > Long.MAX_VALUE / 2)
        assertTrue(storageNeeded(fits, 196_025) <= Long.MAX_VALUE)
    }

    @Test
    fun windowStaysNearFourMegabytes() {
        assertEquals(120, chunkWindow(480, 200))
        assertEquals(14, chunkWindow(480, 7))
        assertEquals(1200, chunkWindow(4800, 1000))
        assertEquals(2, chunkWindow(1, 1))
    }

    @Test
    fun largerPacketsDoNotPutMoreBytesAheadOfAText() {
        for ((chunk, least, first) in listOf(Triple(196_025L, 16, 122), Triple(785_849L, 4, 30))) {
            assertEquals(least, leastQueued(chunk))
            assertEquals(first, firstQueued(chunk))
        }
        assertEquals("small packets keep the count they had", 16, leastQueued(64))
        assertEquals(2, leastQueued(5_699_417))
        assertEquals(4, firstQueued(5_699_417))
        assertEquals(2, firstQueued(100_000_000))
    }
}
