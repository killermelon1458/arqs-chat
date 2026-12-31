package us.voidpoint.arqs.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import us.voidpoint.arqs.chat.contract.DownloadLimits
import us.voidpoint.arqs.chat.ui.logic.asksForMobileData
import us.voidpoint.arqs.chat.ui.logic.sizeBytes
import us.voidpoint.arqs.chat.ui.logic.sizeParts

class DownloadsTest {
    @Test
    fun sizesAreReadInMegabytesAndGigabytes() {
        assertEquals(25L shl 20, sizeBytes("25", false))
        assertEquals(3L shl 29, sizeBytes("1,5", true))
        assertNull(sizeBytes("", false))
        assertNull(sizeBytes("0", false))
        assertNull(sizeBytes("NaN", true))
        assertEquals("1" to true, sizeParts(1L shl 30))
        assertEquals("25" to false, sizeParts(25L shl 20))
    }

    @Test
    fun onlyAFileOverTheMobileLimitOnAMeteredNetworkAsks() {
        val limits = DownloadLimits()
        assertTrue(asksForMobileData(true, (25L shl 20) + 1, limits))
        assertFalse(asksForMobileData(true, 25L shl 20, limits))
        assertFalse(asksForMobileData(false, 1L shl 40, limits))
    }
}
