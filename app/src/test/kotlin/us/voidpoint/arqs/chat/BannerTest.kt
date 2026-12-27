package us.voidpoint.arqs.chat.ui.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BannerTest {
    private val state = BannerState()

    @Test
    fun aQuickSwitchOfNetworksShowsNothing() {
        assertNull(state.tick(0, true, false, 1))
        assertNull(state.tick(1_000, false, false, 1))
        assertNull(state.tick(3_000, false, false, 1))
        assertNull(state.tick(3_500, true, false, 1))
        assertNull(state.tick(9_000, true, false, 1))
    }

    @Test
    fun backOnlineWaitsForTheServerAndGoesAfterThreeSeconds() {
        state.tick(0, false, false, 1)
        assertEquals(Banner.Offline, state.tick(3_000, false, false, 1))
        // A network is not yet the server.
        assertEquals(Banner.NoServer, state.tick(4_000, true, false, 1))
        assertEquals(Banner.Back, state.tick(5_000, true, false, 2))
        assertEquals(Banner.Back, state.tick(7_999, true, false, 2))
        assertNull(state.tick(8_000, true, false, 2))
    }

    @Test
    fun anUnreachableServerIsSaidSo() {
        assertNull(state.tick(0, true, true, null))
        assertEquals(Banner.NoServer, state.tick(3_000, true, true, null))
        assertEquals(Banner.Back, state.tick(4_000, true, false, 7))
    }

    @Test
    fun sendsThatKeepFailingAreSaidAndGreenWaitsForThem() {
        val banner = BannerState()
        assertNull(banner.tick(0, true, false, 1, unsent = true, stuck = true))
        assertEquals(Banner.NoUpload, banner.tick(3_000, true, false, 2, unsent = true, stuck = true))
        // Checks are answered, but something still waits to be sent.
        assertEquals(Banner.NoUpload, banner.tick(4_000, true, false, 3, unsent = true))
        assertEquals(Banner.Back, banner.tick(5_000, true, false, 4))
    }
}
