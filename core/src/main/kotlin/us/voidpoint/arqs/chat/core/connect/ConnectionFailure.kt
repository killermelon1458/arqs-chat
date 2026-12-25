package us.voidpoint.arqs.chat.core.connect

import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLProtocolException
import us.voidpoint.arqs.chat.contract.ConnectionProblem

/** The TLS versions this app may use that the device offers, oldest first. */
fun deviceTlsVersions(context: SSLContext = SSLContext.getDefault()): List<String> {
    val offered = context.supportedSSLParameters.protocols.toSet()
    return listOf("TLSv1.2", "TLSv1.3").filter { it in offered }
}

fun causes(error: Throwable): List<Throwable> = generateSequence(error) { it.cause }.take(8).toList()

/** The certificate problem in [error], or null when it is not about the certificate. */
private fun certificateFailure(chain: List<Throwable>): ConnectionProblem? {
    val messages = chain.mapNotNull { it.message }
    return when {
        chain.any { it is CertificateExpiredException } -> ConnectionProblem.CertificateExpired
        chain.any { it is CertificateNotYetValidException } -> ConnectionProblem.CertificateNotYetValid
        // Neither has a type of its own on every platform.
        chain.any { it is SSLPeerUnverifiedException } || messages.any {
            it.startsWith("HTTPS hostname wrong") || it.startsWith("No subject alternative") ||
                it.startsWith("No name matching")
        } -> ConnectionProblem.CertificateWrongName
        chain.any { it is CertPathValidatorException || it is CertPathBuilderException } ->
            ConnectionProblem.CertificateUntrusted
        chain.any { it is CertificateException } -> ConnectionProblem.Certificate
        else -> null
    }
}

/**
 * Classifies a failed request. [duringHandshake] is set by a caller that knows the handshake was
 * under way; otherwise only the handshake's own exception types count as one.
 */
fun classifyConnectionFailure(
    error: Throwable,
    tls13: Boolean,
    duringHandshake: Boolean = false,
): ConnectionProblem {
    val chain = causes(error)
    certificateFailure(chain)?.let { return it }
    val secure = duringHandshake || chain.any { it is SSLException }
    val handshake = duringHandshake || chain.any { it is SSLHandshakeException || it is SSLProtocolException }
    return when {
        chain.any { it is java.net.SocketTimeoutException } -> ConnectionProblem.Unreachable
        handshake && !tls13 -> ConnectionProblem.TlsVersion
        secure -> ConnectionProblem.Insecure
        else -> ConnectionProblem.Unreachable
    }
}

/** Exception types and, for TLS and certificate errors only, their messages; for the user to copy. */
fun failureDetails(error: Throwable): String = causes(error).joinToString("\n") { cause ->
    val message = cause.message.takeIf { cause is SSLException || cause is CertificateException || cause is CertPathValidatorException }
    cause.javaClass.name + if (message == null) "" else ": " + message.take(300)
}

fun connectionFailureText(failure: ConnectionProblem): String {
    val certificate = "This server's certificate couldn't be verified. Check that this phone's date and time are correct."
    return when (failure) {
        ConnectionProblem.Unreachable ->
            "The server can't be reached. Check the internet connection and the server address."
        ConnectionProblem.TlsVersion ->
            "This server may require TLS 1.3, which this phone doesn't support. The server owner can allow " +
                "TLS 1.2, or you can use a phone with Android 10 or later."
        ConnectionProblem.CertificateExpired -> "$certificate The certificate has expired."
        ConnectionProblem.CertificateNotYetValid -> "$certificate The certificate is not valid yet."
        ConnectionProblem.CertificateUntrusted -> "$certificate The certificate is not from a trusted issuer."
        ConnectionProblem.CertificateWrongName -> "$certificate The certificate is for a different server name."
        ConnectionProblem.Certificate -> certificate
        ConnectionProblem.Insecure -> "A secure connection to the server couldn't be made."
    }
}
