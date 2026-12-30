package us.voidpoint.arqs.chat.core.limits

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LimitsTest {
    @Test fun eachLimitIsTheServersElseTheSettingElseTheDefault() {
        var server: LimitValues? = null
        var user = LimitValues()
        val limits = Limits({ server }, { user })
        assertEquals(ServerLimits(1_048_576, 1200, 60, 200), limits.current())
        user = LimitValues(packetBytes = 524_288, sendsPerWindow = 600)
        assertEquals(ServerLimits(524_288, 600, 60, 200), limits.current())
        server = LimitValues(sendsPerWindow = 900, windowSeconds = 30)
        assertEquals(ServerLimits(524_288, 900, 30, 200), limits.current())
    }

    private fun filesPerWindow(sends: Int): Int {
        val share = SendShare({ ServerLimits(sendsPerWindow = sends) }) { 0 }
        return generateSequence { share.take().takeIf { it } }.count()
    }

    @Test fun onlyTheSendLimitChangesHowManyFilePacketsAMinuteHolds() {
        assertEquals(listOf(480, 960, 4800), listOf(600, 1200, 6000).map(::filesPerWindow))
    }

    @Test fun aSlowDownReplySettlesJustUnderWhatTheServerAccepted() {
        var now = 0L
        val share = SendShare({ ServerLimits(sendsPerWindow = 600) }) { now }
        fun window() = generateSequence { share.take().takeIf { it } }.count()
        share.slowDown() // nothing sent: nothing to hold back
        repeat(300) { share.take() }
        share.slowDown()
        share.slowDown() // the same burst
        assertEquals("the window already holds more", 0, window())
        now += 60_000
        assertEquals(297, window())
        now += 60_000
        assertEquals(326, window())
        repeat(10) { now += 60_000; window() }
        now += 60_000
        assertEquals(480, window())
    }

    @Test fun aLargePacketSizeIsUsedForSendingOnlyOnceTheServerHasTakenIt() {
        val checks = MemoryPacketCheckStore()
        val limits = Limits(checks = checks)
        assertEquals(1_048_576L, limits.unchecked())
        assertEquals(262_144, limits.sendingBytes())
        assertEquals("what may be received does not wait", 1_048_576, limits.current().packetBytes)
        limits.packetTaken(1_048_576)
        assertEquals(null, limits.unchecked())
        assertEquals(1_048_576, limits.sendingBytes())
        assertEquals("kept across a restart", 1_048_576, Limits(checks = checks).sendingBytes())
        limits.serverChanged()
        assertEquals(262_144, limits.sendingBytes())
    }

    @Test fun aSizeUpTo256KiBNeedsNoCheck() {
        for (size in listOf(65_536L, 262_144L)) {
            val limits = Limits(user = { LimitValues(packetBytes = size) })
            assertEquals(null, limits.unchecked())
            assertEquals(size, limits.sendingBytes())
            assertFalse("nothing to fall back from", limits.packetRefused(size))
        }
    }

    @Test fun aRefusedPacketSizeFallsBackUntilTheSettingChangesOrAWeekHasPassed() {
        var now = 1_000L
        val checks = MemoryPacketCheckStore()
        val limits = Limits(checks = checks, clock = { now })
        limits.packetTaken(1_048_576)
        assertTrue(limits.packetRefused(1_048_576))
        assertEquals(262_144, limits.current().packetBytes)
        assertEquals("kept across a restart", 262_144, Limits(checks = checks, clock = { now }).current().packetBytes)
        assertEquals(null, limits.unchecked())
        limits.settingsChanged()
        assertEquals("tried again, not assumed", 262_144, limits.sendingBytes())
        assertEquals(1_048_576L, limits.unchecked())
        limits.packetRefused(1_048_576)
        now += 7L * 24 * 60 * 60 * 1000
        assertEquals(1_048_576L, limits.unchecked())
    }

    @Test fun aRefusedSizeAboveTheSettingLeavesTheSettingInUse() {
        val limits = Limits()
        limits.packetTaken(4_194_304)
        assertTrue(limits.packetRefused(4_194_304))
        limits.packetTaken(1_048_576)
        assertEquals(1_048_576, limits.sendingBytes())
    }
}
