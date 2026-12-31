package us.voidpoint.arqs.chat.runtime.transport

import org.junit.Assert.assertEquals
import org.junit.Test

class UploadTimeoutTest {
    @Test fun largerPacketsGetLonger() {
        // Base64 of a 256 KiB and of a 1 MiB packet.
        assertEquals(30.0, uploadTimeoutSeconds(350_000), 0.0)
        assertEquals(120.0, uploadTimeoutSeconds(1_400_000), 0.0)
    }
}
