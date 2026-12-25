package us.voidpoint.arqs.chat.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import us.voidpoint.arqs.chat.ui.logic.wasAtNewest

class FollowNewestTest {
    private val keys = listOf("e", "d", "c", "b", "a")

    @Test fun followsAWholeBatchThatArrivedAtOnce() {
        // At the newest item "b" before three arrived; the list moved to index 3 to stay on it.
        assertTrue(wasAtNewest(keys, "b", 3))
        assertTrue(wasAtNewest(keys, "d", 1))
    }

    @Test fun staysPutWhileTheUserReadsOlderMessages() {
        assertFalse(wasAtNewest(keys, "b", 5))
        assertFalse(wasAtNewest(keys, "d", 3))
    }

    @Test fun aDeletedPreviousNewestFollowsOnlyFromTheEnd() {
        assertTrue(wasAtNewest(keys, "gone", 1))
        assertFalse(wasAtNewest(keys, "gone", 2))
    }
}
