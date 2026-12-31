package us.voidpoint.arqs.chat.runtime.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkChangesTest {
    private var reports = 0
    private fun changes() = NetworkChanges("mobile", true) { reports++ }

    @Test fun whatIsSeenAtRegistrationIsNotAChange() {
        changes().capabilities(true)
        assertEquals(0, reports)
    }

    @Test fun gettingBackOntoTheNetworkCountsAndBeingKeptOffDoesNot() {
        val changes = changes()
        changes.blocked(false)
        changes.blocked(true)
        changes.blocked(true)
        assertEquals(0, reports)
        changes.blocked(false)
        changes.blocked(false)
        assertEquals(1, reports)
    }

    /** Android may not yet answer for the new network when it is only announced. */
    @Test fun aNewNetworkIsReportedAgainOnceItIsKnownWhatItIs() {
        val changes = changes()
        changes.lost("mobile")
        changes.available("wifi")
        assertEquals(1, reports)
        changes.capabilities(false)
        assertEquals(2, reports)
        changes.capabilities(false)
        assertEquals(2, reports)
        changes.capabilities(true)
        assertEquals(3, reports)
    }
}
