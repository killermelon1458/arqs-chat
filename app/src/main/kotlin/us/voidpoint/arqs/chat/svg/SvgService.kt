package us.voidpoint.arqs.chat.svg

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val FILE = "file"
private const val SIDE = "side"
private const val PART = "part"
private const val SIZE = "size"
private const val PICTURE = "picture"

/** The time a drawing may take. */
private const val DRAWING_MS = 5_000L
/** That, and the time to start the process and hand the picture over. */
private const val WAIT_MS = 12_000L
private const val START_MS = 4_000L
private const val KEPT_MS = 20_000L
private const val STACK = 16L * 1024 * 1024

/** Draws SVG files in an isolated process, one at a time as [SvgDrawer] asks for them. */
class SvgService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { draw(it); true })

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun draw(message: Message) {
        val answer = message.replyTo ?: return
        val data = message.data.apply { classLoader = ParcelFileDescriptor::class.java.classLoader }
        @Suppress("DEPRECATION")
        val file = data.getParcelable<ParcelFileDescriptor>(FILE) ?: return
        val size = data.getIntArray(SIZE)
        val part = data.getFloatArray(PART)?.takeIf { it.size == 4 && size?.size == 2 }
            ?.let { SvgPart(it[0], it[1], it[2], it[3], size!![0], size[1]) }
        val ask = SvgAsk(data.getInt(SIDE), part)
        // Nothing can interrupt the library, so the process ends instead. The app sees that and goes on.
        val end = Runnable { Process.killProcess(Process.myPid()) }
        main.postDelayed(end, DRAWING_MS)
        Thread(null, {
            val picture = try {
                val bytes = ParcelFileDescriptor.AutoCloseInputStream(file).use { it.readBytes() }
                SvgDrawing.draw(bytes, ask)
            } catch (_: IOException) {
                null
            }
            main.removeCallbacks(end)
            runCatching {
                answer.send(Message.obtain().apply { this.data = Bundle().apply { putParcelable(PICTURE, picture) } })
            }
        }, "svg", STACK).start()
    }
}

/** The app's side of [SvgService]. */
class SvgDrawer(context: Context) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val turn = Mutex()
    private var link: Link? = null
    private var ending: Job? = null

    /**
     * Files that could not be drawn at a size, so that a harmful one is not tried again each time it is on
     * the screen. Another size counts by itself: a slow drawing may still do as a small picture.
     */
    private val refused = LinkedHashSet<Pair<Long, Int>>()

    private class Link : ServiceConnection {
        val service = CompletableDeferred<Messenger?>()
        val ended = CompletableDeferred<Unit>()
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) { service.complete(binder?.let(::Messenger)) }
        override fun onServiceDisconnected(name: ComponentName?) = end()
        override fun onBindingDied(name: ComponentName?) = end()
        override fun onNullBinding(name: ComponentName?) = end()
        fun end() {
            service.complete(null)
            ended.complete(Unit)
        }
    }

    /** [judged] when a missing picture is the file's own fault, and not that of a process that was not there. */
    private class Outcome(val picture: Bitmap?, val judged: Boolean, val answered: Boolean)

    suspend fun draw(bytes: ByteArray, ask: SvgAsk): Bitmap? {
        if (bytes.size > SvgDrawing.MAX_BYTES) return null
        val key = withContext(Dispatchers.Default) { bytes.contentHashCode().toLong() shl 32 or bytes.size.toLong() } to ask.maxSide
        return turn.withLock {
            // To the end once begun, so that two are never drawn at a time.
            withContext(Dispatchers.Main + NonCancellable) {
                if (key in refused) return@withContext null
                // Android may end the process while it is idle.
                link?.let { if (it.ended.isCompleted) close(it) }
                val used = link != null
                val begun = SystemClock.elapsedRealtime()
                var outcome = ask(bytes, ask)
                val quick = SystemClock.elapsedRealtime() - begun < DRAWING_MS - 500
                // Once more in a new process, when the first was not there or may have been spoilt by another file.
                if (outcome.picture == null && (!outcome.judged || used && quick && !outcome.answered)) outcome = ask(bytes, ask)
                if (outcome.picture == null && outcome.judged && ask.part == null) {
                    refused += key
                    if (refused.size > 200) refused.remove(refused.first())
                }
                outcome.picture
            }
        }
    }

    private suspend fun ask(bytes: ByteArray, ask: SvgAsk): Outcome {
        ending?.cancel()
        val link = link ?: Link().also {
            link = it
            if (!app.bindService(Intent(app, SvgService::class.java), it, Context.BIND_AUTO_CREATE)) it.end()
        }
        var sent = false
        var answered = false
        val picture = withTimeoutOrNull<Bitmap?>(WAIT_MS) {
            // Android 14 can end a new isolated process again if the last one was given up just before.
            val service = withTimeoutOrNull(START_MS) { link.service.await() } ?: return@withTimeoutOrNull null
            val answer = CompletableDeferred<Bitmap?>()
            val reply = Messenger(Handler(Looper.getMainLooper()) {
                it.data.classLoader = Bitmap::class.java.classLoader
                @Suppress("DEPRECATION")
                answer.complete(runCatching { it.data.getParcelable<Bitmap>(PICTURE) }.getOrNull())
                true
            })
            sent = runCatching { send(service, reply, bytes, ask) }.isSuccess
            if (!sent) return@withTimeoutOrNull null
            select<Bitmap?> {
                answer.onAwait { answered = true; it }
                link.ended.onAwait { null }
            }
        }
        if (answered) ending = scope.launch { delay(KEPT_MS); close(link) } else close(link)
        val most = ask.part?.let { maxOf(it.width, it.height) } ?: ask.maxSide
        return Outcome(
            picture?.takeIf { it.config == Bitmap.Config.ARGB_8888 && it.width in 1..most && it.height in 1..most },
            sent, answered,
        )
    }

    private fun send(service: Messenger, reply: Messenger, bytes: ByteArray, ask: SvgAsk) {
        val (read, write) = ParcelFileDescriptor.createPipe()
        try {
            service.send(Message.obtain().apply {
                replyTo = reply
                data = Bundle().apply {
                    putParcelable(FILE, read)
                    putInt(SIDE, ask.maxSide)
                    ask.part?.let {
                        putFloatArray(PART, floatArrayOf(it.left, it.top, it.right, it.bottom))
                        putIntArray(SIZE, intArrayOf(it.width, it.height))
                    }
                }
            })
        } catch (e: RemoteException) {
            write.close()
            throw e
        } finally {
            read.close()
        }
        // By itself: a process that does not read holds up this write, but not the time limit.
        scope.launch(Dispatchers.IO) {
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(write).use { it.write(bytes) } }
        }
    }

    private fun close(which: Link) {
        if (link === which) link = null
        runCatching { app.unbindService(which) }
    }
}
