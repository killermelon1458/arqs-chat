package us.voidpoint.arqs.chat

import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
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

    /** The one conversation, or with more than one the contact named by the "with" argument. */
    private fun chosen() = arguments.getString("with")?.let { name ->
        engine.conversations.value.singleOrNull { it.title == name }
    } ?: engine.conversations.value.singleOrNull().takeIf { arguments.getString("with") == null }

    private suspend fun conversation() = await("conversation") { chosen() }

    private suspend fun messages(): List<Message> =
        (engine.history(conversation().id, HistoryWindow(null, 50)).first { it !is Load.Loading } as Load.Data).value.messages

    private fun describe(message: Message): String = message.attachment!!.let {
        "${it.name} size=${it.size} ${it.transfer?.phase} ${it.transfer?.hold ?: ""} ${((it.transfer?.fraction ?: 0f) * 100).toInt()}% ${message.evidence}"
    }

    private suspend fun pausePartway(id: MessageId) {
        await("part of the file") {
            messages().single { it.id == id }.takeIf { (it.attachment!!.transfer?.fraction ?: 0f) >= 0.1f }
        }
        engine.submit(Command.PauseFile(conversation().id, id)).ok()
        delay(5_000)
        val paused = messages().single { it.id == id }
        assertEquals(TransferHold.ByYou, paused.attachment!!.transfer!!.hold)
        report("paused " + describe(paused))
    }

    /** After a restart the pause still holds and what moved is kept; then it goes on. */
    private suspend fun resumeAfterRestart(id: MessageId) {
        val before = messages().single { it.id == id }
        assertEquals(TransferHold.ByYou, before.attachment!!.transfer!!.hold)
        delay(15_000)
        val still = messages().single { it.id == id }
        report("still " + describe(still))
        assertEquals(before.attachment!!.transfer!!.fraction, still.attachment!!.transfer!!.fraction)
        engine.submit(Command.ResumeFile(conversation().id, id)).ok()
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

    private fun writeHeic(to: File) {
        val width = 640
        val height = 480
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 1)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        val muxer = MediaMuxer(to.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_HEIF)
        muxer.setOrientationHint(90)
        val info = MediaCodec.BufferInfo()
        var track = -1
        var fed = 0
        var samples = 0
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            if (fed < 2) {
                val input = encoder.dequeueInputBuffer(100_000)
                if (input >= 0) {
                    if (fed == 0) {
                        val image = encoder.getInputImage(input)!!
                        // A bright top left corner on a grey ground, so that a lost rotation would show.
                        image.planes.forEachIndexed { plane, p ->
                            val w = if (plane == 0) width else width / 2
                            val h = if (plane == 0) height else height / 2
                            for (y in 0 until h) for (x in 0 until w) {
                                val value = if (plane != 0) 128 else if (x < w / 2 && y < h / 4) 235 else 90
                                p.buffer.put(y * p.rowStride + x * p.pixelStride, value.toByte())
                            }
                        }
                        encoder.queueInputBuffer(input, 0, width * height * 3 / 2, 0, 0)
                    } else {
                        encoder.queueInputBuffer(input, 0, 0, 1_000_000, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    }
                    fed++
                }
            }
            val index = encoder.dequeueOutputBuffer(info, 100_000)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // The muxer writes an image item, not a video track, for this type.
                track = muxer.addTrack(encoder.outputFormat.apply {
                    setString(MediaFormat.KEY_MIME, "image/vnd.android.heic")
                    setInteger(MediaFormat.KEY_IS_DEFAULT, 1)
                })
                muxer.start()
            } else if (index >= 0) {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    muxer.writeSampleData(track, encoder.getOutputBuffer(index)!!, info)
                    samples++
                }
                encoder.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        }
        report("encoder wrote $samples sample(s)")
        muxer.stop()
        muxer.release()
        encoder.stop()
        encoder.release()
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
                        assertEquals(it, engine.importPairing(incoming(), PairingSource.Paste).ok())
                        approve(it)
                    }
                } else {
                    engine.importPairing(incoming(), PairingSource.Paste).ok().also {
                        approve(it)
                        outgoing(it)
                    }
                }
                engine.submit(Command.RetryPairingRoute(session))
                await("active route") { chosen()?.takeIf { it.route == Route.Active } }
                await("file transfer support") {
                    engine.fileAllowance(conversation().id, "a.bin", "application/octet-stream")
                        .let { it as? Admission.Accepted }?.value?.takeIf { it.maxBytes > 1_000_000 }
                }.also { report("limit ${it.maxBytes} ${it.cause}") }
            }
            // Startup, one text out and one in, at whatever app memory this device now gives.
            "exchange" -> {
                report("maxMemoryMb=${Runtime.getRuntime().maxMemory() shr 20}")
                val theirs = arguments.getString("theirs")!!
                val id = engine.send(
                    SendText(UUID.randomUUID(), conversation().id, arguments.getString("mine")!!, null),
                ).ok()
                await("my text delivered", 240) {
                    messages().singleOrNull { it.id == id }
                        ?.takeIf { it.evidence == Evidence.PeerAccepted || it.evidence == Evidence.Read }
                }
                await("their text", 240) {
                    messages().firstOrNull { it.direction == Direction.Incoming && it.text == theirs }
                }
                report("failing now: ${engine.diagnostics.value.problem?.what ?: "nothing"}")
            }
            // Sends texts without waiting for the other side, which may not be able to accept them yet.
            "say" -> {
                val ids = (1..arguments.getString("count")!!.toInt()).map { n ->
                    engine.send(
                        SendText(UUID.randomUUID(), conversation().id, arguments.getString("mine") + " " + n, null),
                    ).ok()
                }
                await("all texts with the server", 240) {
                    messages().filter { it.id in ids }.takeIf { sent -> sent.all { it.evidence != Evidence.Queued } }
                }
                delay(3_000)
            }
            "hear" -> {
                val text = arguments.getString("theirs")!!
                await("their text", 240) {
                    messages().firstOrNull { it.direction == Direction.Incoming && it.text == text }
                }
                delay(5_000)
                val state = engine.diagnostics.value
                report(
                    "incoming=${messages().count { it.direction == Direction.Incoming }} " +
                        "waiting=${state.waitingMessages} lost=${state.lostMessages} route=${chosen()?.route}",
                )
                report("texts=" + messages().filter { it.direction == Direction.Incoming }.reversed().joinToString("|") { it.text })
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
                if (arguments.getString("pause") == "true") return@runBlocking pausePartway(id)
                finished(id, started)
                report("sent in ${(System.currentTimeMillis() - started) / 1000}s peakPssKb=$peakKb")
            }
            // For the screen-off runs, which go on in the app itself once this process has ended.
            "instant" -> InstantDelivery.remember(context, arguments.getString("on") == "true")
            "offer" -> {
                val source = File(files, arguments.getString("file")!!)
                engine.sendFile(
                    SendFile(UUID.randomUUID(), conversation().id, source.name, "application/octet-stream",
                        ByteArray(0), source = source),
                ).ok()
                // Long enough for the offer to leave.
                delay(10_000)
            }
            // Continues a send that was interrupted: opens the app and waits for it to end.
            "watch" -> {
                val name = arguments.getString("file")!!
                val found = await("sent file") {
                    messages().lastOrNull { it.direction == Direction.Outgoing && it.attachment?.name == name }
                }
                report("resumed at " + describe(found))
                if (arguments.getString("resume") == "true") resumeAfterRestart(found.id)
                val started = System.currentTimeMillis()
                finished(found.id, started)
                report("sent after resume in ${(System.currentTimeMillis() - started) / 1000}s peakPssKb=$peakKb")
            }
            // A HEIC from this device's own encoder, turned a quarter; cleaning must not change the picture.
            "heic" -> {
                val original = File(files, "lab.heic")
                writeHeic(original)
                val cleaned = File(files, "lab-cleaned.heic")
                cleaned.writeBytes(checkNotNull(PhotoCleaner.clean(original.readBytes())) { "cleaner refused it" })
                val before = checkNotNull(BitmapFactory.decodeFile(original.path)) { "original does not decode" }
                val after = checkNotNull(BitmapFactory.decodeFile(cleaned.path)) { "cleaned does not decode" }
                report("heic ${original.length()} -> ${cleaned.length()} decoded ${before.width}x${before.height} and ${after.width}x${after.height} same=${before.sameAs(after)}")
                assertEquals(true, before.sameAs(after))
            }
            "text" -> {
                val id = engine.send(SendText(UUID.randomUUID(), conversation().id, "Test message from " + arguments.getString("from"), null)).ok()
                await("delivery") {
                    messages().single { it.id == id }.takeIf { it.evidence == Evidence.PeerAccepted || it.evidence == Evidence.Read }
                }
                report("text delivered")
            }
            "receive" -> {
                val name = arguments.getString("file")!!
                val found = await("offer") {
                    messages().lastOrNull {
                        it.direction == Direction.Incoming && it.attachment?.name == name && it.attachment?.transfer != null
                    }
                }
                val started = System.currentTimeMillis()
                if (found.attachment!!.transfer?.phase == TransferPhase.Offered) {
                    engine.submit(Command.DownloadFile(conversation().id, found.id)).ok()
                }
                if (arguments.getString("pause") == "true") return@runBlocking pausePartway(found.id)
                if (arguments.getString("resume") == "true") resumeAfterRestart(found.id)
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
