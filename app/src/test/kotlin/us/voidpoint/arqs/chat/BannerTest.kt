package us.voidpoint.arqs.chat.ui.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BannerTest {
    private val state = BannerState()

    @Test
    fun aQuickSwitchOfNetworksShowsNothing() {
        assertNull(state.watched(0, true, false, 1))
        assertNull(state.watched(1_000, false, false, 1))
        assertNull(state.watched(3_000, false, false, 1))
        assertNull(state.watched(3_500, true, false, 1))
        assertNull(state.watched(9_000, true, false, 1))
    }

    @Test
    fun backOnlineWaitsForTheServerAndGoesAfterThreeSeconds() {
        state.watched(0, false, false, 1)
        assertEquals(Banner.Offline, state.watched(3_000, false, false, 1))
        // A network is not yet the server.
        assertEquals(Banner.NoServer, state.watched(4_000, true, false, 1))
        assertEquals(Banner.Back, state.watched(5_000, true, false, 2))
        assertEquals(Banner.Back, state.watched(7_999, true, false, 2))
        assertNull(state.watched(8_000, true, false, 2))
    }

    @Test
    fun anUnreachableServerIsSaidSo() {
        assertNull(state.watched(0, true, true, null))
        assertEquals(Banner.NoServer, state.watched(3_000, true, true, null))
        assertEquals(Banner.Back, state.watched(4_000, true, false, 7))
    }

    @Test
    fun sendsThatKeepFailingAreSaidAndGreenWaitsForThem() {
        val banner = BannerState()
        assertNull(banner.watched(0, true, false, 1, unsent = true, stuck = true))
        assertEquals(Banner.NoUpload, banner.watched(3_000, true, false, 2, unsent = true, stuck = true))
        // Checks are answered, but something still waits to be sent.
        assertEquals(Banner.NoUpload, banner.watched(4_000, true, false, 3, unsent = true))
        assertEquals(Banner.Back, banner.watched(5_000, true, false, 4))
    }

    @Test
    fun withNothingWaitingAShortDropIsNotToldAndOldTroubleIsForgotten() {
        val banner = BannerState()
        assertNull(banner.watched(0, false, false, 1, busy = false))
        assertNull(banner.watched(9_000, false, false, 1, busy = false))
        assertEquals(Banner.Offline, banner.watched(10_000, false, false, 1, busy = false))
        // Not looked at for a minute: the next drop is timed afresh.
        assertNull(banner.tick(70_000, false, false, 1, busy = false))
    }

    private var at = 0L

    /** Ticks every second up to [now], as the screen does, and returns what shows then. */
    private fun BannerState.watched(
        now: Long, network: Boolean, unreachable: Boolean, reached: Long?,
        unsent: Boolean = false, stuck: Boolean = false, busy: Boolean = true,
    ): Banner? {
        while (now - at > 1_000) {
            at += 1_000
            tick(at, network, unreachable, reached, unsent, stuck, busy)
        }
        at = now
        return tick(now, network, unreachable, reached, unsent, stuck, busy)
    }
}
