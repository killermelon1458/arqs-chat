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
