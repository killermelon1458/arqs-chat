package us.voidpoint.arqs.chat.core.connect

import us.voidpoint.arqs.chat.contract.ConnectionProblem
import java.io.Closeable
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

enum class CheckStep(val label: String) {
    Name("Server name found"),
    Connection("Connection made"),
    Secure("Secure connection"),
    Certificate("Certificate valid"),
    Arqs("ARQS answered"),
}

data class CheckResult(val step: CheckStep, val passed: Boolean, val note: String)

/**
 * Tries a server step by step and stops at the first failure. Sends no credential: the only request
 * is an anonymous GET of /health. It never uses plain HTTP or relaxes a check.
 */
class ConnectionCheck(
    private val context: SSLContext = SSLContext.getDefault(),
    /** What the device offers; the handshake is limited to these. */
    val versions: List<String> = deviceTlsVersions(context),
    /** An extra name check, where the platform's default verifier is a real one. */
    private val verifier: HostnameVerifier? = null,
    private val resolve: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    private val timeoutMillis: Int = 10_000,
) {
    suspend fun run(origin: String, onStep: (CheckResult) -> Unit) {
        suspendCancellableCoroutine { continuation ->
            val open = Open()
            continuation.invokeOnCancellation { open.close() }
            thread(isDaemon = true, name = "connection-check") {
                try {
                    steps(origin, open) { if (continuation.isActive) onStep(it) }
                } finally {
                    open.close()
                    if (continuation.isActive) continuation.resume(Unit)
                }
            }
        }
    }

    /** What is open now, so that cancelling interrupts a blocked call. */
    private class Open : Closeable {
        private var current: Closeable? = null
        private var closed = false

        @Synchronized fun <T : Closeable> hold(item: T): T {
            if (closed) item.close() else current = item
            return item
        }

        @Synchronized override fun close() {
            closed = true
            runCatching { current?.close() }
        }
    }

    private fun steps(origin: String, open: Open, report: (CheckResult) -> Unit) {
        fun pass(step: CheckStep, note: String) = report(CheckResult(step, true, note))
        fun fail(step: CheckStep, note: String) = report(CheckResult(step, false, note))
        val uri = runCatching { URI(origin) }.getOrNull()
        val host = uri?.host?.removePrefix("[")?.removeSuffix("]")
        if (uri?.scheme != "https" || host.isNullOrEmpty()) return fail(CheckStep.Name, "The address must start with https://.")
        val port = if (uri.port < 0) 443 else uri.port

        val addresses = try {
            resolve(host)
        } catch (_: UnknownHostException) {
            return fail(CheckStep.Name, "The server name was not found. Check the address and the internet connection.")
        }
        pass(CheckStep.Name, host)

        var reached: Socket? = null
        var problem = "The server can't be reached. Check the internet connection."
        for (address in addresses) {
            val candidate = open.hold(Socket())
            try {
                candidate.connect(InetSocketAddress(address, port), timeoutMillis)
                reached = candidate
                break
            } catch (_: SocketTimeoutException) {
                problem = "No answer within ${timeoutMillis / 1000} seconds."
            } catch (_: ConnectException) {
                problem = "The connection was refused or there is no network."
            } catch (_: IOException) {
                problem = "The server can't be reached. Check the internet connection."
            }
        }
        val plain = reached ?: return fail(CheckStep.Connection, problem)
        pass(CheckStep.Connection, "Port $port")

        val version = try {
            plain.soTimeout = timeoutMillis
            val socket = open.hold(context.socketFactory.createSocket(plain, host, port, true) as SSLSocket)
            socket.enabledProtocols = versions.toTypedArray()
            socket.sslParameters = socket.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            socket.startHandshake()
            if (verifier != null && !verifier.verify(host, socket.session)) throw SSLPeerUnverifiedException("name")
            socket.session.protocol.also { socket.close() }
        } catch (_: SocketTimeoutException) {
            return fail(CheckStep.Secure, "The secure connection was not set up within ${timeoutMillis / 1000} seconds.")
        } catch (e: Exception) {
            val failure = classifyConnectionFailure(e, "TLSv1.3" in versions, duringHandshake = true)
            val certificate = failure != ConnectionProblem.TlsVersion && failure != ConnectionProblem.Insecure
            if (certificate) pass(CheckStep.Secure, "Reached the certificate check")
            val step = if (certificate) CheckStep.Certificate else CheckStep.Secure
            val detail = if (failure == ConnectionProblem.Insecure) "\n" + failureDetails(e) else ""
            return fail(step, connectionFailureText(failure) + detail)
        }
        pass(CheckStep.Secure, version)
        pass(CheckStep.Certificate, "Trusted and for this server name")
        health(origin, open, report)
    }

    private fun health(origin: String, open: Open, report: (CheckResult) -> Unit) {
        fun done(passed: Boolean, note: String) = report(CheckResult(CheckStep.Arqs, passed, note))
        val notArqs = "The reply was not from ARQS. A Wi-Fi sign-in page or another service may be answering."
        try {
            val connection = URL("${origin.trimEnd('/')}/health").openConnection() as HttpsURLConnection
            open.hold(Closeable { connection.disconnect() })
            connection.sslSocketFactory = context.socketFactory
            connection.instanceFollowRedirects = false
            connection.connectTimeout = timeoutMillis
            connection.readTimeout = timeoutMillis
            connection.useCaches = false
            val status = connection.responseCode
            val json = connection.contentType?.contains("json") == true
            val body = if (status == 200 && json) {
                connection.inputStream.use { String(it.readNBytesCompat(4096), Charsets.UTF_8) }
            } else ""
            when {
                status == 200 && HEALTHY.containsMatchIn(body) -> done(true, "Server is healthy")
                status in PRIVATE && json -> done(true, "Server answered, but health is private")
                status in 500..599 -> done(false, "The server answered with an error ($status).")
                else -> done(false, "$notArqs (HTTP $status)")
            }
        } catch (e: IOException) {
            done(false, "No reply to the health request (${e.javaClass.simpleName}).")
        }
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val buffer = ByteArray(limit)
        var size = 0
        while (size < limit) {
            val n = read(buffer, size, limit - size)
            if (n < 0) break
            size += n
        }
        return buffer.copyOf(size)
    }

    private companion object {
        val HEALTHY = Regex(""""status"\s*:\s*"(ok|healthy)"""")
        val PRIVATE = setOf(401, 403, 404)
    }
}

/** The text of "Copy results". It holds nothing about identities, contacts, keys or messages. */
fun connectionReport(
    appVersion: String,
    androidVersion: String,
    origin: String,
    versions: List<String>,
    results: List<CheckResult>,
): String = buildString {
    appendLine("ARQS Chat $appVersion, Android $androidVersion")
    appendLine("Server: $origin")
    appendLine("TLS on this phone: ${versions.joinToString()}")
    results.forEach { appendLine("${if (it.passed) "OK" else "FAILED"}  ${it.step.label}: ${it.note}") }
}
