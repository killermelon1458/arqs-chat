package us.voidpoint.arqs.chat.updates

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection

sealed interface Answer {
    class Ok(val bytes: ByteArray) : Answer
    /** GitHub's limit on requests from one address. */
    data object Limited : Answer
    data class Refused(val status: Int) : Answer
    data object TooLarge : Answer
    data object Unreachable : Answer
}

fun interface ReleaseSource {
    /** Blocks. Never throws, and never returns more than [limit] bytes. */
    fun get(address: String, limit: Int): Answer
}

/** Asks GitHub over HTTPS without an account, and tells it nothing about the phone, the app or the user. */
class GithubSource : ReleaseSource {
    override fun get(address: String, limit: Int): Answer = try {
        follow(URL(address), limit, System.nanoTime() + DEADLINE_NS)
    } catch (_: IOException) {
        Answer.Unreachable
    } catch (_: RuntimeException) {
        // Some Android versions throw these for broken answers.
        Answer.Unreachable
    }

    private fun follow(start: URL, limit: Int, deadline: Long): Answer {
        var url = start
        repeat(REDIRECTS + 1) {
            if (!allowed(url)) return Answer.Unreachable
            val connection = url.openConnection() as HttpsURLConnection
            try {
                connection.connectTimeout = STEP_MS
                connection.readTimeout = STEP_MS
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                // Without this Android sends its version and the phone's model.
                connection.setRequestProperty("User-Agent", "ARQS-Chat")
                connection.setRequestProperty("Accept", "application/json, application/octet-stream")
                val status = connection.responseCode
                if (status in REDIRECT) {
                    url = URL(url, connection.getHeaderField("Location") ?: return Answer.Refused(status))
                    return@repeat
                }
                if (status == 429 || status == 403 && connection.getHeaderField("X-RateLimit-Remaining") == "0") {
                    return Answer.Limited
                }
                if (status != HttpURLConnection.HTTP_OK) return Answer.Refused(status)
                return read(connection, limit, deadline)
            } finally {
                connection.disconnect()
            }
        }
        return Answer.Unreachable
    }

    private fun read(connection: HttpsURLConnection, limit: Int, deadline: Long): Answer {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        connection.inputStream.use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) return Answer.Ok(out.toByteArray())
                if (out.size() + count > limit) return Answer.TooLarge
                if (System.nanoTime() > deadline) return Answer.Unreachable
                out.write(buffer, 0, count)
            }
        }
    }

    companion object {
        private const val STEP_MS = 10_000
        private const val DEADLINE_NS = 30_000_000_000L
        private const val REDIRECTS = 3
        private val REDIRECT = setOf(301, 302, 303, 307, 308)

        /** GitHub itself, and where it keeps attached files. */
        internal fun allowed(url: URL) = url.protocol == "https" && url.userInfo == null &&
            (url.port == -1 || url.port == 443) &&
            (url.host == "api.github.com" || url.host == "github.com" || url.host.endsWith(".githubusercontent.com"))
    }
}
