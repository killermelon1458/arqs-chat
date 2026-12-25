package us.voidpoint.arqs.chat.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FileLimitsTest {
    private fun limits(packet: Long, memory: Long = FileLimits.DEFAULT_MEMORY_PAYLOAD) =
        FileLimits({ packet }, memory)

    @Test
    fun largestPayloadIsExactAtEveryPacketLimit() {
        for (packet in listOf(65_536L, 262_144L, 500_000L, 1_048_576L, 7_600_000L)) {
            val limits = limits(packet)
            val max = limits.maxPacketPayload()
            assertTrue(limits.accountedSize(limits.envelopeSize(max)) <= packet)
            assertTrue(limits.accountedSize(limits.envelopeSize(max + 1)) > packet)
        }
        assertEquals(231, FileLimits.JSON_OVERHEAD)
        assertEquals(196_067, limits(262_144).maxPacketPayload())
        assertEquals(785_891, limits(1_048_576).maxPacketPayload())
        assertEquals(5_699_459, limits(7_600_000).maxPacketPayload())
    }

    @Test
    fun inboxBatchStaysUnderTheResponseCap() {
        assertEquals(200, limits(262_144).maxInboxBatch())
        assertEquals(63, limits(1_048_576).maxInboxBatch())
        assertEquals(1, limits(100L * 1024 * 1024).maxInboxBatch())
    }

    @Test
    fun onlyThePacketValueMovesTheSingleFileLimit() {
        val small = limits(262_144).singlePacket(200)
        val large = limits(1_048_576).singlePacket(200)
        assertEquals(FileLimit(196_067L - 208, LimitCause.PacketLimit), small)
        assertEquals(FileLimit(785_891L - 208, LimitCause.PacketLimit), large)
    }

    @Test
    fun memoryAndStorageAreReportedAsTheCause() {
        assertEquals(
            FileLimit(1_048_576L - 208, LimitCause.Memory),
            limits(7_600_000).singlePacket(200),
        )
        assertEquals(FileLimit(1000, LimitCause.Storage), limits(262_144).singlePacket(200, 1000))
        assertEquals(FileLimit(0, LimitCause.Storage), limits(262_144).singlePacket(200, 0))
    }

    @Test
    fun reserveIsTheLargerOfOneGibibyteAndFivePercent() {
        val gib = 1L shl 30
        assertEquals(gib, FileLimits.reserve(10 * gib))
        assertEquals(5 * gib, FileLimits.reserve(100 * gib))
        assertEquals(0, FileLimits.availableForFiles(gib - 1, 8 * gib))
        assertEquals(gib, FileLimits.availableForFiles(2 * gib, 8 * gib))
    }
}
