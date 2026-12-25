package us.voidpoint.arqs.chat

import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Debug
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.files.PhotoCleaner

/**
 * One step of a two-device file transfer against the live server with dedicated test identities,
 * chosen with `-e step`; the host carries the pairing bytes between the devices. Does nothing
 * without a step. Run it only in the `.lab` package.
 */
@RunWith(AndroidJUnit4::class)
class TransferDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()
    private val context = instrumentation.targetContext
    private val engine get() = (context.applicationContext as ChatApplication).engine
    private val files = context.filesDir
    private var peakKb = 0L

    private fun report(text: String) {
        instrumentation.sendStatus(0, Bundle().apply { putString("lab", text) })
    }

    private suspend fun <T> await(what: String, seconds: Int = 600, check: suspend () -> T?): T =
        withTimeout(seconds * 1000L) {
            var found = check()
            while (found == null) {
                peakKb = maxOf(peakKb, Debug.getPss())
                delay(500)
                found = check()
            }
            found
        }.also { report("reached $what") }

    private fun <T> Admission<T>.ok(): T = when (this) {
        is Admission.Accepted -> value
        is Admission.Rejected -> error("rejected ${error.code}")
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Takes the pairing bytes the host wrote here. */
    private suspend fun incoming(): PairingBytes {
        val file = File(files, "pair.in")
        val text = await("peer pairing data") { if (file.isFile) file.readText().trim().takeIf { it.endsWith("#") } else null }
        file.delete()
        return PairingBytes(Base64.decode(text.dropLast(1), Base64.DEFAULT))
    }

    private suspend fun outgoing(session: SessionId) {
        val bytes = engine.exportPairing(session).ok()
        File(files, "pair.out").writeText(Base64.encodeToString(bytes.copyBytes(), Base64.NO_WRAP) + "#")
        report("pairing data ready")
    }

    private suspend fun approve(session: SessionId) {
        val view = (engine.pairing(session).first { it !is Load.Loading } as Load.Data).value
        engine.submit(Command.ApprovePairing(session, view.review!!, null)).ok()
    }

    private suspend fun conversation() = await("conversation") { engine.conversations.value.singleOrNull() }

    private suspend fun messages(): List<Message> =
        (engine.history(conversation().id, HistoryWindow(null, 50)).first { it !is Load.Loading } as Load.Data).value.messages

    private fun describe(message: Message): String = message.attachment!!.let {
        "${it.name} size=${it.size} ${it.transfer?.phase} ${((it.transfer?.fraction ?: 0f) * 100).toInt()}% ${message.evidence}"
    }

    /** Waits for [id] to finish, reporting progress. */
    private suspend fun finished(id: MessageId, started: Long) {
        var last = ""
        val done = await("transfer end", 3600) {
            val message = messages().single { it.id == id }
            val now = describe(message)
            if (now != last) report(now.also { last = it } + " at ${(System.currentTimeMillis() - started) / 1000}s")
            message.takeIf {
                it.attachment!!.transfer?.phase in setOf(TransferPhase.Done, TransferPhase.Failed, TransferPhase.Cancelled)
            }
        }
        assertEquals(TransferPhase.Done, done.attachment!!.transfer!!.phase)
    }

    @Test
    fun step() = runBlocking<Unit> {
        val step = arguments.getString("step")
        assumeTrue(step != null)
        check(context.packageName.endsWith(".lab")) { "only the lab package may be used" }
        engine.setForeground(true)
        await("loaded") { engine.loaded.value.takeIf { it } }
        when (step) {
            "setup" -> {
                if (engine.installation.value.identity == IdentityStatus.Uninitialized) {
                    engine.submit(Command.Initialize(arguments.getString("name")!!)).ok()
                }
                await("enrollment") { engine.installation.value.enrollment.takeIf { it == EnrollmentStatus.Active } }
                Unit
            }
            "invite", "respond" -> {
                val session = if (step == "invite") {
                    engine.submit(Command.StartPairing(PairingMode.Combined, null)).ok().also {
                        outgoing(it)
                        assertEquals(it, engine.importPairing(incoming(), PairingSource.File).ok())
                        approve(it)
                    }
                } else {
                    engine.importPairing(incoming(), PairingSource.File).ok().also {
                        approve(it)
                        outgoing(it)
                    }
                }
                engine.submit(Command.RetryPairingRoute(session))
                await("active route") { engine.conversations.value.singleOrNull()?.takeIf { it.route == Route.Active } }
                await("file transfer support") {
                    engine.fileAllowance(conversation().id, "a.bin", "application/octet-stream")
                        .let { it as? Admission.Accepted }?.value?.takeIf { it.maxBytes > 1_000_000 }
                }.also { report("limit ${it.maxBytes} ${it.cause}") }
            }
            "send" -> {
                // Prepared by the host; cleaned as the app cleans a picked photo.
                val original = File(files, arguments.getString("file")!!)
                val photo = arguments.getString("photo") == "true"
                val source = File(context.cacheDir, "send")
                if (photo) source.writeBytes(PhotoCleaner.clean(original.readBytes())!!) else original.copyTo(source, true)
                report("sending size=${source.length()} sha256=${sha256(source)}")
                val started = System.currentTimeMillis()
                val id = engine.sendFile(
                    SendFile(UUID.randomUUID(), conversation().id, original.name, arguments.getString("type")!!,
                        ByteArray(0), source = source),
                ).ok()
                finished(id, started)
                report("sent in ${(System.currentTimeMillis() - started) / 1000}s peakPssKb=$peakKb")
            }
            // Continues a send that was interrupted: opens the app and waits for it to end.
            "watch" -> {
                val name = arguments.getString("file")!!
                val found = await("sent file") {
                    messages().lastOrNull { it.direction == Direction.Outgoing && it.attachment?.name == name }
                }
                report("resumed at " + describe(found))
                val started = System.currentTimeMillis()
                finished(found.id, started)
                report("sent after resume in ${(System.currentTimeMillis() - started) / 1000}s peakPssKb=$peakKb")
            }
            "receive" -> {
                val name = arguments.getString("file")!!
                val found = await("offer") {
                    messages().lastOrNull { it.direction == Direction.Incoming && it.attachment?.name == name }
                }
                val started = System.currentTimeMillis()
                if (found.attachment!!.transfer?.phase == TransferPhase.Offered) {
                    engine.submit(Command.DownloadFile(conversation().id, found.id)).ok()
                }
                finished(found.id, started)
                val file = engine.file(conversation().id, found.id, Direction.Incoming)!!
                report("received size=${file.length()} sha256=${sha256(file)}")
                if (found.attachment!!.mediaType.startsWith("image/")) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.path, bounds)
                    report("decodes ${bounds.outWidth}x${bounds.outHeight} ${bounds.outMimeType}")
                }
                report("received in ${(System.currentTimeMillis() - started) / 1000}s peakPssKb=$peakKb")
                // Stay a moment so that the confirmation leaves.
                delay(8000)
            }
            else -> error("unknown step")
        }
    }
}
