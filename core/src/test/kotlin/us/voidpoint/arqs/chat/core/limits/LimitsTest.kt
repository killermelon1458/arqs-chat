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
        assertEquals(ServerLimits(262_144, 600, 60, 200), limits.current())
        user = LimitValues(packetBytes = 1_048_576, sendsPerWindow = 1200)
        assertEquals(ServerLimits(1_048_576, 1200, 60, 200), limits.current())
        server = LimitValues(sendsPerWindow = 900, windowSeconds = 30)
        assertEquals(ServerLimits(1_048_576, 900, 30, 200), limits.current())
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
        val share = SendShare({ ServerLimits() }) { now }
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

    @Test fun aRefusedPacketSizeFallsBackUntilTheSettingChanges() {
        var user = LimitValues()
        val limits = Limits(user = { user })
        assertFalse("nothing to fall back from", limits.packetRefused())
        user = LimitValues(packetBytes = 1_048_576)
        assertTrue(limits.packetRefused())
        assertEquals(262_144, limits.current().packetBytes)
        assertFalse(limits.packetRefused())
        limits.settingsChanged()
        assertEquals(1_048_576, limits.current().packetBytes)
    }
}
