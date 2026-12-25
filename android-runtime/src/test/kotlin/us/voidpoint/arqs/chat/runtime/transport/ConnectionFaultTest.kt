package us.voidpoint.arqs.chat.runtime.transport

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import us.voidpoint.arqs.ARQSConnectionError
import us.voidpoint.arqs.ARQSProtocolError

class ConnectionFaultTest {
    private fun failed(cause: Throwable) = ARQSConnectionError("failed", cause)

    @Test fun tlsFailuresAreToldApartAndKnownNotToHaveBeenSent() {
        val handshake = failed(SSLHandshakeException("protocol version"))
        assertEquals(ConnectionFault.Insecure, connectionFault(handshake))
        assertTrue(neverSent(handshake))
        assertEquals(ConnectionFault.Unreachable, connectionFault(failed(ConnectException())))
        assertTrue(neverSent(failed(ConnectException())))
    }

    @Test fun aLostResponseStaysUncertainAndAnAnswerIsNoFault() {
        assertFalse(neverSent(failed(SocketTimeoutException())))
        assertFalse(neverSent(failed(IOException())))
        assertNull(connectionFault(ARQSProtocolError("bad")))
    }
}
