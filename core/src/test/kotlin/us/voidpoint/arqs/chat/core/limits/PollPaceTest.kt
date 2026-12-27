package us.voidpoint.arqs.chat.core.limits

import org.junit.Assert.assertTrue
import org.junit.Test

class PollPaceTest {
    /** Polls of up to [wanted] packets of [chars] over a link of [kilobits]; returns the timeouts. */
    private fun run(kilobits: Int, chars: Int, wanted: Int): Pair<Int, Int> {
        val pace = PollPace()
        var timeouts = 0
        var last = 0
        repeat(100) {
            val asked = minOf(wanted, pace.most)
            val millis = asked * chars * 8L / kilobits
            if (millis > 30_000) {
                timeouts++
                pace.timedOut(asked)
            } else {
                pace.received(asked, asked, asked.toLong() * chars, millis)
            }
            last = asked
        }
        return timeouts to last
    }

    @Test fun aSlowDownlinkSettlesWithoutRepeatedTimeouts() {
        for (kilobits in listOf(500, 750, 1_000)) {
            val (timeouts, _) = run(kilobits, 350_000, 16)
            assertTrue("$kilobits: $timeouts timeouts", timeouts <= 3)
        }
        assertTrue(run(50_000, 350_000, 16) == 0 to 16)
    }

    /** A link too slow for one packet within the usual 30 seconds still gets it in the end. */
    @Test fun aVeryWeakLinkIsGivenMoreTimeInsteadOfFailingForEver() {
        val pace = PollPace()
        var got = 0
        var waited = 0L
        repeat(20) {
            val asked = minOf(16, pace.most)
            val millis = asked * 260_000L * 8 / 40 // 40 kilobits a second: 52 s a packet
            val limit = 30_000L * pace.patience
            if (millis > limit) {
                waited += limit
                pace.timedOut(asked)
            } else {
                waited += millis
                got += asked
                pace.received(asked, asked, asked * 260_000L, millis)
            }
            if (got == 0) assertTrue("nothing after ${waited / 1000} s", waited <= 300_000)
        }
        assertTrue("$got", got >= 10)
        repeat(4) { pace.received(1, 0, 0, 25_000) }
        assertTrue(pace.patience == 1)
    }
}
