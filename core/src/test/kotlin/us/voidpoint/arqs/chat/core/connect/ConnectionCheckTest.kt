package us.voidpoint.arqs.chat.core.connect

import us.voidpoint.arqs.chat.contract.ConnectionProblem
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Certificates are made here with the JDK's keytool, so no key is kept in the repository. */
class ConnectionCheckTest {
    companion object {
        private val dir = createTempDir("tls")
        private val pass = "test-only"

        private fun keytool(vararg args: String) {
            val process = ProcessBuilder(listOf(File(System.getProperty("java.home"), "bin/keytool").path) + args)
                .directory(dir).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { output }
        }

        private fun store(name: String) = arrayOf("-keystore", "$name.p12", "-storetype", "PKCS12", "-storepass", pass)

        private fun authority(name: String) {
            keytool("-genkeypair", "-alias", "k", "-keyalg", "EC", "-dname", "CN=$name", "-validity", "3650",
                "-ext", "bc:c=ca:true", *store(name))
            keytool("-exportcert", "-alias", "k", "-rfc", "-file", "$name.pem", *store(name))
        }

        /** A server key with a certificate for [host], signed by the "ca" authority. */
        private fun issue(name: String, host: String, start: String, days: Int) {
            keytool("-genkeypair", "-alias", "k", "-keyalg", "EC", "-dname", "CN=$host", "-validity", "30", *store(name))
            keytool("-certreq", "-alias", "k", "-file", "$name.csr", *store(name))
            keytool("-gencert", "-alias", "k", "-rfc", "-infile", "$name.csr", "-outfile", "$name.pem",
                "-startdate", start, "-validity", "$days", "-ext", "san=dns:$host", *store("ca"))
            keytool("-importcert", "-noprompt", "-alias", "ca", "-file", "ca.pem", *store(name))
            keytool("-importcert", "-noprompt", "-alias", "k", "-file", "$name.pem", *store(name))
        }

        private val prepared by lazy {
            authority("ca")
            authority("stranger")
            issue("good", "localhost", "-1d", 30)
            issue("expired", "localhost", "-30d", 2)
            issue("future", "localhost", "+30d", 30)
            issue("other", "other.invalid", "-1d", 30)
        }

        private fun load(name: String) = KeyStore.getInstance("PKCS12").apply {
            File(dir, "$name.p12").inputStream().use { load(it, pass.toCharArray()) }
        }

        private fun serverContext(name: String): SSLContext {
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            keys.init(load(name), pass.toCharArray())
            return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        }

        /** A client that trusts only the test authority. */
        private fun clientContext(): SSLContext {
            val trusted = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null)
                File(dir, "ca.pem").inputStream().use {
                    setCertificateEntry("ca", CertificateFactory.getInstance("X.509").generateCertificate(it))
                }
            }
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            trust.init(trusted)
            return SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        }

        @JvmStatic @AfterClass fun clean() {
            dir.deleteRecursively()
        }
    }

    private class Server(name: String, protocol: String, reply: String) : AutoCloseable {
        private val socket = serverContext(name).serverSocketFactory.createServerSocket(0) as SSLServerSocket
        val origin = "https://localhost:${socket.localPort}"

        init {
            socket.enabledProtocols = arrayOf(protocol)
            thread(isDaemon = true) {
                while (!socket.isClosed) runCatching {
                    (socket.accept() as SSLSocket).use { client ->
                        val input = client.inputStream.bufferedReader()
                        while (!input.readLine().isNullOrEmpty()) Unit
                        client.outputStream.write(reply.toByteArray())
                        client.outputStream.flush()
                    }
                }
            }
        }

        override fun close() = socket.close()
    }

    private fun reply(status: String, type: String, body: String) =
        "HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"

    private val healthy = reply("200 OK", "application/json", """{"status":"ok","time":"2026-01-01T00:00:00Z"}""")

    private fun run(origin: String, check: ConnectionCheck): List<CheckResult> {
        val results = ArrayList<CheckResult>()
        runBlocking { check.run(origin) { results += it } }
        return results
    }

    private fun against(
        certificate: String = "good",
        protocol: String = "TLSv1.3",
        reply: String = healthy,
        versions: List<String>? = null,
    ): List<CheckResult> {
        prepared
        val context = clientContext()
        return Server(certificate, protocol, reply).use {
            run(it.origin, ConnectionCheck(context, versions ?: deviceTlsVersions(context), timeoutMillis = 5_000))
        }
    }

    private fun List<CheckResult>.failure() = single { !it.passed }

    @Test fun passesOverTls12AndTls13() {
        for (protocol in listOf("TLSv1.2", "TLSv1.3")) {
            val results = against(protocol = protocol)
            assertEquals(results.toString(), CheckStep.entries, results.filter { it.passed }.map { it.step })
            assertEquals(protocol, results[2].note)
        }
    }

    @Test fun aPhoneWithoutTls13IsToldSoAboutATls13OnlyServer() {
        val failed = against(versions = listOf("TLSv1.2")).failure()
        assertEquals(CheckStep.Secure, failed.step)
        assertEquals(connectionFailureText(ConnectionProblem.TlsVersion), failed.note)
    }

    @Test fun certificateProblemsAreNamed() {
        val expected = mapOf(
            "expired" to ConnectionProblem.CertificateExpired,
            "future" to ConnectionProblem.CertificateNotYetValid,
            "other" to ConnectionProblem.CertificateWrongName,
            "stranger" to ConnectionProblem.CertificateUntrusted,
        )
        for ((certificate, failure) in expected) {
            val failed = against(certificate).failure()
            assertEquals(certificate, CheckStep.Certificate to connectionFailureText(failure), failed.step to failed.note)
        }
        // A certificate problem is not blamed on the TLS version.
        assertEquals(CheckStep.Certificate, against("stranger", "TLSv1.2", versions = listOf("TLSv1.2")).failure().step)
    }

    @Test fun refusedUnknownAndSilentServers() {
        prepared
        val closed = ServerSocket(0).use { it.localPort }
        val check = ConnectionCheck(clientContext(), timeoutMillis = 500)
        assertEquals(CheckStep.Connection, run("https://localhost:$closed", check).failure().step)
        val unknown = ConnectionCheck(resolve = { throw UnknownHostException(it) })
        assertEquals(CheckStep.Name, run("https://nothing.invalid", unknown).failure().step)
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { silent ->
            val failed = run("https://localhost:${silent.localPort}", check).failure()
            assertEquals(CheckStep.Secure, failed.step)
            assertTrue(failed.note, "within" in failed.note)
        }
        assertEquals(CheckStep.Name, run("http://localhost", check).failure().step)
    }

    @Test fun cancellingStopsAWaitingCheck() = runBlocking {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { silent ->
            val job = launch {
                ConnectionCheck(timeoutMillis = 60_000).run("https://localhost:${silent.localPort}") {}
            }
            delay(300)
            val started = System.nanoTime()
            job.cancelAndJoin()
            assertTrue(System.nanoTime() - started < 5_000_000_000)
        }
    }

    @Test fun privateHealthPassesAndOtherRepliesDoNot() {
        val private = against(reply = reply("403 Forbidden", "application/json", """{"detail":"no"}""")).last()
        assertEquals(true to "Server answered, but health is private", private.passed to private.note)
        val page = against(reply = reply("200 OK", "text/html", "<html>Sign in to Wi-Fi</html>")).failure()
        assertEquals(CheckStep.Arqs, page.step)
        assertTrue(page.note, "not from ARQS" in page.note)
        val redirect = "HTTP/1.1 302 Found\r\nLocation: http://portal.invalid/\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        assertTrue("not from ARQS" in against(reply = redirect).failure().note)
    }

    @Test fun requestFailuresAreClassifiedByTypeAndCapability() {
        val handshake = RuntimeException(SSLHandshakeException("protocol_version"))
        assertEquals(ConnectionProblem.TlsVersion, classifyConnectionFailure(handshake, tls13 = false))
        assertEquals(ConnectionProblem.Insecure, classifyConnectionFailure(handshake, tls13 = true))
        val reset = RuntimeException(javax.net.ssl.SSLException("Connection reset"))
        assertEquals(ConnectionProblem.Insecure, classifyConnectionFailure(reset, tls13 = false))
        val refused = RuntimeException(java.net.ConnectException("refused"))
        assertEquals(ConnectionProblem.Unreachable, classifyConnectionFailure(refused, tls13 = false))
    }

    @Test fun theReportHoldsOnlyVersionsAddressAndSteps() {
        val text = connectionReport(
            "0.9.0", "8.0.0", "https://arqs.example", listOf("TLSv1.2"),
            listOf(CheckResult(CheckStep.Name, true, "arqs.example")),
        )
        assertEquals(
            "ARQS Chat 0.9.0, Android 8.0.0\nServer: https://arqs.example\nTLS on this phone: TLSv1.2\nOK  Server name found: arqs.example\n",
            text,
        )
    }
}
