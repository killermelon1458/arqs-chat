package us.voidpoint.arqs.chat.core.limits

import org.junit.Assert.assertTrue
import org.junit.Test

class UploadPaceTest {
    /** Uploads of [bytes] sharing a link of [kilobits]; returns the longest one and where it settles. */
    private fun run(kilobits: Int, bytes: Int): Pair<Long, Int> {
        val pace = UploadPace()
        var longest = 0L
        repeat(100) {
            val millis = pace.parallel * bytes * 8L / kilobits
            longest = maxOf(longest, millis)
            pace.succeeded(millis, 8)
        }
        return longest to pace.parallel
    }

    @Test fun slowUplinksKeepEveryUploadFarFromItsTimeLimit() {
        // The limits are those the transport gives: 30 s, and 60 s for a 1 MiB packet.
        for (kilobits in listOf(500, 750)) {
            val (small, smallParallel) = run(kilobits, 262_144)
            assertTrue("$kilobits: $small ms", small <= 15_000 && smallParallel <= 2)
            val (large, largeParallel) = run(kilobits, 1_048_576)
            assertTrue("$kilobits: $large ms", large <= 40_000 && largeParallel == 1)
        }
        assertTrue(run(50_000, 262_144).second == 8)
    }
}
