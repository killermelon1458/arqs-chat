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
}
