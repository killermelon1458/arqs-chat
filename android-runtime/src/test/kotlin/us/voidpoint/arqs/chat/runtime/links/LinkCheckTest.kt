package us.voidpoint.arqs.chat.runtime.links

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkCheckTest {
    private val check = LinkCheck(
        LinkCheck.Kind.Response, "0f".repeat(32), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
    )

    @Test fun everythingIsReadBack() {
        val read = LinkCheck.decode(check.encode())!!
        assertEquals(
            listOf(check.kind, check.random, check.linkId, check.challenger, check.responder),
            listOf(read.kind, read.random, read.linkId, read.challenger, read.responder),
        )
    }

    @Test fun anythingElseIsRefusedButStillRecognized() {
        val bytes = check.encode()
        assertNull(LinkCheck.decode(bytes + 0))
        assertNull(LinkCheck.decode(bytes.copyOf(bytes.size - 1)))
        val kind = bytes.clone().also { it[15] = 3 }
        assertNull(LinkCheck.decode(kind))
        assertTrue(LinkCheck.marks(kind))
        assertFalse(LinkCheck.marks("{\"v\":1}".toByteArray()))
        assertFalse(LinkCheck.marks(ByteArray(0)))
    }
}
