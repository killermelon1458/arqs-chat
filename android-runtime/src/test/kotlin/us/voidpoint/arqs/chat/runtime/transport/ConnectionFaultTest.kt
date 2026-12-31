package us.voidpoint.arqs.chat.runtime.transport

import us.voidpoint.arqs.chat.contract.ConnectionProblem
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
        assertEquals(ConnectionProblem.Insecure, connectionFault(handshake, tls13 = true)?.problem)
        assertEquals("us.voidpoint.arqs.ARQSConnectionError\njavax.net.ssl.SSLHandshakeException: protocol version",
            connectionFault(handshake, tls13 = true)?.details)
        assertEquals(ConnectionFault(ConnectionProblem.TlsVersion), connectionFault(handshake, tls13 = false))
        assertTrue(neverSent(handshake))
        assertEquals(ConnectionFault(ConnectionProblem.Unreachable), connectionFault(failed(ConnectException())))
        assertTrue(neverSent(failed(ConnectException())))
    }

    @Test fun aLostResponseStaysUncertainAndAnAnswerIsNoFault() {
        assertFalse(neverSent(failed(SocketTimeoutException())))
        assertFalse(neverSent(failed(IOException())))
        assertNull(connectionFault(ARQSProtocolError("bad")))
    }
}
