package us.voidpoint.arqs.chat.runtime.transport

import java.net.ConnectException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import us.voidpoint.arqs.ARQSConnectionError

/** Why the server could not be talked to. Carries nothing about the request. */
enum class ConnectionFault {
    Unreachable,

    /** No secure connection could be made: protocol versions, ciphers or the certificate. */
    Insecure,
}

private fun causes(error: Throwable) = generateSequence(error) { it.cause }.take(8)

/** Null when [error] is not a connection failure, so the server answered or nothing was tried. */
internal fun connectionFault(error: Throwable): ConnectionFault? = when {
    error !is ARQSConnectionError -> null
    causes(error).any { it is SSLException } -> ConnectionFault.Insecure
    else -> ConnectionFault.Unreachable
}

/** True only for failures that happen before any request byte is sent. */
internal fun neverSent(error: Throwable): Boolean = causes(error).any {
    it is SSLHandshakeException || it is SSLPeerUnverifiedException ||
        it is UnknownHostException || it is ConnectException
}
