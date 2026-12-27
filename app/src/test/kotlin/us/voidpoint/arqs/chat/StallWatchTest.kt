package us.voidpoint.arqs.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import us.voidpoint.arqs.chat.runtime.files.TransferActivity
import us.voidpoint.arqs.chat.ui.logic.Conditions
import us.voidpoint.arqs.chat.ui.logic.StallWatch

class StallWatchTest {
    private val fine = Conditions(false, false, "Wi-Fi", false, false, false, false, 10, null)
    private val watch = StallWatch()
    private var now = 0L

    private fun tick(moved: Long, conditions: Conditions = fine, after: Long = 5_000, onScreen: Boolean = false): List<String> {
        now += after
        return watch.tick(now, TransferActivity(sending = 1, moved = moved), onScreen, conditions)
    }

    @Test
    fun aMinuteWithoutProgressIsRecordedOnceWithItsCauseAndSoIsItsEnd() {
        assertTrue(tick(1).isEmpty())
        val quiet = (1..20).flatMap { tick(1, fine.copy(network = "none")) }
        assertEquals(1, quiet.size)
        assertTrue(quiet[0], "no progress for 60 s, there is no network" in quiet[0])
        assertTrue(quiet[0], "screen off, instant off, network none" in quiet[0])
        assertTrue("moving again after 105 s" in tick(2).single())
    }

    @Test
    fun aSuspendedAppIsRecorded() {
        tick(1)
        assertTrue("Android did not run the app for 120 s" in tick(2, after = 120_000).single())
    }

    @Test
    fun nothingIsRecordedWhileTheAppIsOnScreenOrProgressing() {
        assertTrue((1..30).flatMap { tick(it.toLong()) }.isEmpty())
        assertTrue((1..30).flatMap { tick(30, onScreen = true) }.isEmpty())
    }
}
