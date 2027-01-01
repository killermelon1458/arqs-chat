package us.voidpoint.arqs.chat.runtime.transport

import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Response
import us.voidpoint.arqs.ARQSClient
import us.voidpoint.arqs.chat.core.limits.Meter

/** Only on the measuring branch: how each request divides into sending, waiting for the answer and reading it. */
internal fun ARQSClient.metered(): ARQSClient = apply {
    val field = ARQSClient::class.java.getDeclaredField("http").apply { isAccessible = true }
    val old = field.get(this) as OkHttpClient
    field.set(this, old.newBuilder().eventListenerFactory { Listener() }.build())
}

private class Listener : EventListener() {
    private var began = 0L
    private var bodySent = 0L
    private var answered = 0L
    private var sent = 0L
    private var proto = ""

    override fun callStart(call: Call) { began = Meter.now(); bodySent = began }
    override fun connectStart(call: Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy) =
        Meter.mark("connect", "-", Meter.now())
    override fun requestBodyEnd(call: Call, byteCount: Long) { bodySent = Meter.now(); sent = byteCount }
    override fun responseHeadersEnd(call: Call, response: Response) { answered = Meter.now(); proto = response.protocol.toString() }
    override fun callFailed(call: Call, ioe: java.io.IOException) = Meter.mark("failed", call.request().url.encodedPath, began)
    override fun responseBodyEnd(call: Call, byteCount: Long) {
        val name = call.request().url.encodedPath.trim('/').substringBefore('/')
        if (bodySent > began && sent > 0) Meter.mark("$name.up", proto, began, sent, bodySent)
        Meter.mark("$name.wait", proto, bodySent, 0, answered)
        Meter.mark("$name.down", proto, answered, byteCount)
    }
}
