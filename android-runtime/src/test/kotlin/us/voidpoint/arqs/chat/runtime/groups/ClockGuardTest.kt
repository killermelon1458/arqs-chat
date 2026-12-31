package us.voidpoint.arqs.chat.runtime.groups

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClockGuardTest {
    private val hour = 3_600_000L
    private var wall = 1_000_000 * hour
    private var running = hour
    private var boot = 1
    private val store = MemoryClockAnchorStore()
    private fun guard() = ClockGuard({ wall }, { running }, { boot }, store)

    private fun pass(hours: Int) {
        wall += hours * hour
        running += hours * hour
    }

    private fun restartDevice() {
        boot++
        running = 0
    }

    @Test fun aDoubtOutlastsARestartOfTheDeviceUntilTheClockHasSettled() {
        assertTrue(guard().steady())
        wall += 40 * 24 * hour
        assertFalse(guard().steady())
        restartDevice()
        assertFalse(guard().steady())
        pass(23)
        assertFalse(guard().steady())
        restartDevice()
        assertFalse("another restart starts it over", guard().steady())
        pass(24)
        assertTrue(guard().steady())
        restartDevice()
        assertTrue(guard().steady())
    }

    @Test fun aRestartWithoutADoubtIsTrusted() {
        assertTrue(guard().steady())
        wall += 5 * 24 * hour // switched off meanwhile
        restartDevice()
        assertTrue(guard().steady())
    }

    @Test fun aClockSetBackIsTrustedAtOnce() {
        assertTrue(guard().steady())
        wall += 40 * 24 * hour
        assertFalse(guard().steady())
        wall -= 40 * 24 * hour
        assertTrue(guard().steady())
    }
}
