package us.voidpoint.arqs.chat.runtime.transport

import java.net.ConnectException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import us.voidpoint.arqs.ARQSConnectionError
import us.voidpoint.arqs.chat.contract.ConnectionProblem
import us.voidpoint.arqs.chat.core.connect.causes
import us.voidpoint.arqs.chat.core.connect.classifyConnectionFailure
import us.voidpoint.arqs.chat.core.connect.deviceTlsVersions
import us.voidpoint.arqs.chat.core.connect.failureDetails

/** Why the server could not be talked to. Carries nothing about the request. */
data class ConnectionFault(val problem: ConnectionProblem, val details: String? = null)

private val deviceHasTls13 by lazy { "TLSv1.3" in deviceTlsVersions() }

/** Null when [error] is not a connection failure, so the server answered or nothing was tried. */
internal fun connectionFault(error: Throwable, tls13: Boolean = deviceHasTls13): ConnectionFault? {
    if (error !is ARQSConnectionError) return null
    val problem = classifyConnectionFailure(error, tls13)
    return ConnectionFault(problem, if (problem == ConnectionProblem.Insecure) failureDetails(error) else null)
}

/** True only for failures that happen before any request byte is sent. */
internal fun neverSent(error: Throwable): Boolean = causes(error).any {
    it is SSLHandshakeException || it is SSLPeerUnverifiedException ||
        it is UnknownHostException || it is ConnectException
}
