package us.voidpoint.arqs.chat

import android.content.Intent
import android.os.Bundle
import android.os.Debug
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.voidpoint.arqs.chat.files.PhotoCleaner
import us.voidpoint.arqs.chat.ui.PairingScannerActivity
import us.voidpoint.arqs.chat.ui.logic.PairingCodeReader
import us.voidpoint.arqs.chat.ui.logic.pairingCodes
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.core.limits.Meter

/**
 * One step of a group test between installations against the live server, chosen with
 * `-e groupStep`; the host carries the pairing bytes. Does nothing without a step.
 *
 * It may run beside a user's real data, so it touches only the peers named by full fingerprint in
 * `-e peers` and the group named `-e group`, and it creates an identity only where there is none.
 */
@RunWith(AndroidJUnit4::class)
class GroupDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()
    private val context = instrumentation.targetContext
    private val engine get() = (context.applicationContext as ChatApplication).engine
    private val peers get() = arguments.getString("peers").orEmpty().split(',').filter { it.isNotEmpty() }
    private val groupName get() = arguments.getString("group") ?: "Device test group"

    private fun report(text: String) {
        instrumentation.sendStatus(0, Bundle().apply { putString("lab", text) })
    }

    private suspend fun <T> await(what: String, seconds: Int = 240, check: suspend () -> T?): T = try {
        withTimeout(seconds * 1000L) {
            var found = check()
            while (found == null) {
                delay(500)
                found = check()
            }
            found
        }.also { report("reached $what") }
    } catch (failure: kotlinx.coroutines.TimeoutCancellationException) {
        report("timed out: $what; " + state())
        throw AssertionError("timed out: $what")
    }

    private fun <T> Admission<T>.ok(): T = when (this) {
        is Admission.Accepted -> value
        is Admission.Rejected -> error("rejected ${error.code}")
    }

    private suspend fun contacts(): Map<String, ContactView> = engine.conversations.value.mapNotNull {
        (engine.contact(it.contact).first { load -> load !is Load.Loading } as? Load.Data)?.value
    }.filter { it.fingerprint != null }.associateBy { it.fingerprint!! }

    private fun group(): GroupView? = engine.groups.value.singleOrNull { it.title == groupName }

    private suspend fun page(id: ConversationId, before: Long?, count: Int): MessagePage =
        (engine.history(id, HistoryWindow(before, count)).first { it !is Load.Loading } as Load.Data).value

    private suspend fun history(id: ConversationId): List<Message> = page(id, null, 100).messages

    /** Files called [name], however many messages came after them, the newest first. */
    private suspend fun named(id: ConversationId, name: String): List<Message> {
        val found = mutableListOf<Message>()
        var before: Long? = null
        do {
            val page = page(id, before, 100)
            found += page.messages.filter { it.attachment?.name == name }
            before = page.nextBeforeOrder
        } while (before != null)
        return found.sortedByDescending { it.order }
    }

    private suspend fun state(): String = buildString {
        val group = group()
        append("groups=${engine.groups.value.size}")
        if (group != null) {
            append(" state=${group.state} canAccept=${group.canAccept} canSend=${group.canSend} unread=${group.unread}")
            group.members.forEach { append(" [${it.fingerprint.take(6)} ${it.answer} ${it.requirement}]") }
            history(group.conversation).forEach { message ->
                append(" {${message.direction} '${message.text}' ${message.notice ?: ""} ${message.evidence ?: ""} ")
                append(message.deliveries.joinToString(",") { it.evidence.name })
                append("}")
            }
        }
    }

    private fun shell(command: String) = android.os.ParcelFileDescriptor
        .AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }

    private fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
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

    /** Where the host puts files: a release build lets it only into the outer folder. */
    private val exchange: File get() =
        if (arguments.getString("outside") != null) context.getExternalFilesDir(null)!! else context.filesDir

    /** Takes the pairing bytes the host wrote here. */
    private suspend fun incoming(): PairingBytes {
        val file = File(exchange, "pair.in")
        val text = await("peer pairing data") { if (file.isFile) file.readText().trim().takeIf { it.endsWith("#") } else null }
        file.delete()
        return PairingBytes(Base64.decode(text.dropLast(1), Base64.DEFAULT))
    }

    private suspend fun outgoing(session: SessionId) {
        val bytes = engine.exportPairing(session).ok()
        File(exchange, "pair.out").writeText(Base64.encodeToString(bytes.copyBytes(), Base64.NO_WRAP) + "#")
        report("pairing data ready")
    }

    private suspend fun approve(session: SessionId) {
        val view = (engine.pairing(session).first { it !is Load.Loading } as Load.Data).value
        engine.submit(Command.ApprovePairing(session, view.review!!, null)).ok()
    }

    // Measuring a transfer: sizes given by "packet" (KiB) and "sends", either left out for the default.

    private suspend fun setLimits() {
        if (arguments.getString("keepLimits") != null) return
        engine.submit(
            Command.SetLimits(arguments.getString("packet")?.toInt(), arguments.getString("sends")?.toInt()),
        ).ok()
    }

    @Volatile private var peakPssKb = 0L
    @Volatile private var peakHeapKb = 0L

    private fun CoroutineScope.sampleMemory() = launch(Dispatchers.Default) {
        val runtime = Runtime.getRuntime()
        while (true) {
            peakPssKb = maxOf(peakPssKb, Debug.getPss())
            repeat(200) {
                peakHeapKb = maxOf(peakHeapKb, (runtime.totalMemory() - runtime.freeMemory()) shr 10)
                delay(100)
            }
        }
    }

    /** What the threads that are running are doing, by our own innermost frames: a sample every 50 ms. */
    private fun profile(into: File): () -> Unit {
        val within = HashMap<String, Int>()
        val seen = HashMap<String, Int>(); var on = true; var rounds = 0
        val cpu = java.util.TreeMap<String, Long>()
        val thread = kotlin.concurrent.thread(name = "profile") {
            while (on) {
                rounds++
                for ((t, stack) in Thread.getAllStackTraces()) {
                    if (t.state != Thread.State.RUNNABLE || t.name == "profile" || stack.isEmpty()) continue
                    val top = stack.first().let { "${it.className.substringAfterLast('.')}.${it.methodName}" }
                    if (top in setOf("MessageQueue.nativePollOnce", "Linux.poll", "SocketInputStream.socketRead0", "NativeCrypto.SSL_read", "Linux.recvfrom")) continue
                    val own = stack.filter { it.className.startsWith("us.voidpoint") || it.className.startsWith("org.tacr") }.take(5)
                        .joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                    val key = "${t.name.takeWhile { c -> !c.isDigit() }} | $top | $own"
                    seen[key] = (seen[key] ?: 0) + 1
                    // And everything of ours that it was inside of.
                    stack.filter { it.className.startsWith("us.voidpoint") }.map { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                        .toSet().forEach { within[it] = (within[it] ?: 0) + 1 }
                }
                Thread.sleep(50)
            }
        }
        return {
            on = false; thread.join()
            File("/proc/self/task").listFiles().orEmpty().forEach { task ->
                runCatching {
                    val f = File(task, "stat").readText(); val rest = f.substringAfterLast(") ").split(' ')
                    val name = f.substringAfter('(').substringBeforeLast(')')
                    cpu[name] = (cpu[name] ?: 0) + rest[11].toLong() + rest[12].toLong()
                }
            }
            into.appendText("== $rounds rounds\n" + cpu.entries.sortedByDescending { it.value }.take(12).joinToString("\n") { "cpu ${it.value * 10}ms ${it.key}" } + "\n" +
                seen.entries.sortedByDescending { it.value }.take(45).joinToString("\n") { "${it.value} ${it.key}" } + "\n" +
                within.entries.sortedByDescending { it.value }.take(110).joinToString("\n") { "in ${it.value} ${it.key}" } + "\n")
        }
    }

    private fun reportMemory() =
        report("memory peakPssMb=${peakPssKb shr 10} peakHeapMb=${peakHeapKb shr 10} maxHeapMb=${Runtime.getRuntime().maxMemory() shr 20}")

    /** Milliseconds until the other side confirmed a text, or null when it took over two minutes. */
    private suspend fun ping(to: ConversationId, text: String): Long? {
        val started = System.nanoTime()
        val id = engine.send(SendText(UUID.randomUUID(), to, text, null)).ok()
        return kotlinx.coroutines.withTimeoutOrNull(120_000) {
            while (page(to, null, 8).messages.none { it.id == id && it.evidence in setOf(Evidence.PeerAccepted, Evidence.Read) }) delay(300)
            (System.nanoTime() - started) / 1_000_000
        }
    }

    private fun CoroutineScope.pings(to: ConversationId, label: String) = launch(Dispatchers.Default) {
        var n = 0
        while (true) {
            report("text $label ${ping(to, "$label ${++n}") ?: "none"}ms")
            delay(15_000)
        }
    }

    /** Every block differs, and nothing repeats. Returns its SHA-256. */
    private fun writeLarge(to: File, mib: Int): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val block = ByteArray(1 shl 20).also { java.util.Random(to.name.hashCode().toLong()).nextBytes(it) }
        to.outputStream().use { out ->
            for (n in 0 until mib) {
                for (at in 0 until block.size step 4096) java.nio.ByteBuffer.wrap(block, at, 8).putInt(n).putInt(at)
                digest.update(block)
                out.write(block)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Waits until the transfer of [name] is over, reporting how far it is. */
    private suspend fun follow(to: ConversationId, name: String, direction: Direction, every: Long) {
        val order = await("$name in the chat") { named(to, name).firstOrNull { it.direction == direction } }.order
        kotlinx.coroutines.withTimeout(1_500_000) {
            while (true) {
                val message = page(to, order + 1, 1).messages.single()
                val transfer = message.attachment!!.transfer
                check(transfer?.phase !in setOf(TransferPhase.Failed, TransferPhase.Cancelled)) { "ended as ${transfer?.phase}" }
                if (if (direction == Direction.Incoming) message.attachment!!.available else transfer?.phase == TransferPhase.Done) break
                delay(every)
            }
        }
    }

    /** What the Wi-Fi gives this phone just now, in MB/s: from and to a computer on the same network, outside of the app's own code. */
    private suspend fun plain(lan: String): String = kotlinx.coroutines.withContext(Dispatchers.IO) {
        fun rate(bytes: Long, block: () -> Unit): String { val t = System.nanoTime(); block(); return "%.1f".format(bytes / 1000.0 / ((System.nanoTime() - t) / 1_000_000.0)) }
        val buffer = ByteArray(1 shl 16)
        val size = 24L shl 20
        val down = rate(size) { java.net.URL("$lan/plain/$size").openStream().use { while (it.read(buffer) >= 0) Unit } }
        val up = rate(size) {
            val c = java.net.URL("$lan/plain").openConnection() as java.net.HttpURLConnection
            c.requestMethod = "POST"; c.doOutput = true; c.setFixedLengthStreamingMode(size)
            c.outputStream.use { out -> repeat((size / buffer.size).toInt()) { out.write(buffer) } }
            check(c.responseCode == 200); c.disconnect()
        }
        "down=$down up=$up"
    }

    private suspend fun follow(to: ConversationId, name: String, direction: Direction) {
        var reported = -1
        val started = System.nanoTime()
        var moving = 0L
        val order = await("$name in the chat") { named(to, name).firstOrNull { it.direction == direction } }.order
        await("end of $name", arguments.getString("limit")?.toInt() ?: 1500) {
            val message = page(to, order + 1, 1).messages.single()
            val transfer = message.attachment!!.transfer
            val part = ((transfer?.fraction ?: 1f) * 100).toInt()
            if (moving == 0L && part > 0) moving = System.nanoTime()
            if (part / 10 != reported) {
                reported = part / 10
                report("$part% after ${(System.nanoTime() - started) / 1_000_000_000}s ${transfer?.phase} ${transfer?.hold ?: ""}")
            }
            check(transfer?.phase !in setOf(TransferPhase.Failed, TransferPhase.Cancelled)) { "ended as ${transfer?.phase}" }
            (if (direction == Direction.Incoming) message.attachment!!.available else transfer?.phase == TransferPhase.Done).takeIf { it }
        }
        report("finished in ${(System.nanoTime() - started) / 1_000_000}ms moving ${(System.nanoTime() - moving) / 1_000_000}ms")
    }

    private suspend fun awaitFixed(contact: ContactId) {
        val fix = await("an outcome", 720) { engine.linkFixes.value.find { it.contact == contact && it.result != null } }
        report("outcome=${fix.result}")
        check(fix.result == LinkFixResult.Fixed) { "ended as ${fix.result}" }
        engine.submit(Command.AcknowledgeLinkFix(contact)).ok()
        val chat = await("an active link") { engine.conversations.value.find { it.contact == contact && it.route == Route.Active } }
        report("text=${ping(chat.id, "After the fix")}ms")
        // Whatever waited is confirmed too.
        await("everything confirmed") {
            history(chat.id).filter { it.direction == Direction.Outgoing }.all { it.evidence in setOf(Evidence.PeerAccepted, Evidence.Read) }.takeIf { it }
        }
        report("finished")
    }

    @Test
    fun step() = runBlocking<Unit> {
        val step = arguments.getString("groupStep")
        assumeTrue(step != null)
        check(engine.groupsAvailable) { "this build has no groups" }
        engine.setForeground(true)
        await("loaded") { engine.loaded.value.takeIf { it } }
        when (step) {
            "setup" -> {
                Meter.origin = arguments.getString("origin")
                if (engine.installation.value.identity == IdentityStatus.Uninitialized) {
                    engine.submit(Command.Initialize(arguments.getString("name")!!)).ok()
                }
                await("enrollment") { engine.installation.value.enrollment.takeIf { it == EnrollmentStatus.Active } }
                report("fingerprint=" + await("fingerprint") { engine.installation.value.fingerprint })
                report("contacts=" + engine.conversations.value.size + " groups=" + engine.groups.value.size +
                    " pairings=" + engine.pendingPairings.value.size + " lost=" + engine.diagnostics.value.lostMessages)
            }
            // The codes of a real invitation, read back on this device, and what the scanner's camera gives.
            "codes" -> {
                var before = android.os.SystemClock.elapsedRealtime()
                fun took(): Long = android.os.SystemClock.elapsedRealtime().let { now -> (now - before).also { before = now } }
                val session = engine.submit(Command.StartPairing(PairingMode.Combined)).ok()
                val text = engine.exportPairing(session).ok().copyBytes().toString(Charsets.UTF_8)
                val made = took()
                engine.submit(Command.CancelPairing(session)).ok()
                took()
                val whole = us.voidpoint.arqs.chat.ui.logic.pairingCode(text)!!
                check(us.voidpoint.arqs.chat.ui.reads(us.voidpoint.arqs.chat.ui.singlePairingImage(whole)!!, whole)) { "unreadable" }
                report("invitation made in ${made}ms, one code drawn and read in ${took()}ms")
                report("single=${whole.length} modules=${us.voidpoint.arqs.chat.ui.pairingQr(whole, 1)!!.width - 8}")
                val codes = pairingCodes(text)!!
                val reader = PairingCodeReader()
                check(codes.mapNotNull(reader::add).single() == text) { "the codes give another text" }
                report("text=${text.length} codes=${codes.map { it.length }}")
                if (arguments.getString("camera") != null) {
                    context.startActivity(
                        Intent(context, PairingScannerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                    delay(16_000)
                }
            }
            // Approved on screen, then the screen goes off at once: does the pairing still finish?
            "inviteThenSleep", "respondThenSleep" -> {
                context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                delay(3_000)
                val session = if (step == "inviteThenSleep") {
                    engine.submit(Command.StartPairing(PairingMode.Combined)).ok().also {
                        outgoing(it)
                        check(engine.importPairing(incoming(), PairingSource.Paste).ok() == it)
                    }
                } else engine.importPairing(incoming(), PairingSource.Paste).ok()
                approve(session)
                if (step == "respondThenSleep") outgoing(session)
                CoroutineScope(Dispatchers.IO).launch { engine.submit(Command.RetryPairingRoute(session)) }
                delay(1_000)
                val started = System.nanoTime()
                shell("input keyevent KEYCODE_SLEEP")
                val power = context.getSystemService(android.os.PowerManager::class.java)
                await("the pairing finished", arguments.getString("limit")?.toInt() ?: 120) {
                    ((engine.pairing(session).first { it !is Load.Loading } as? Load.Data)?.value?.peerConfirmed == true)
                        .takeIf { it }
                }
                report("finished with the screen ${if (power.isInteractive) "ON" else "off"} after ${(System.nanoTime() - started) / 1_000_000}ms")
                delay(25_000) // the other side still needs what leaves last
            }
            "invite", "respond" -> {
                val before = contacts().keys
                val session = if (step == "invite") {
                    engine.submit(Command.StartPairing(PairingMode.Combined)).ok().also {
                        outgoing(it)
                        check(engine.importPairing(incoming(), PairingSource.Paste).ok() == it)
                        approve(it)
                    }
                } else {
                    engine.importPairing(incoming(), PairingSource.Paste).ok().also {
                        approve(it)
                        outgoing(it)
                    }
                }
                engine.submit(Command.RetryPairingRoute(session))
                await("active route") { (contacts() - before).values.firstOrNull { it.route == Route.Active } }
            }
            // Answers an invitation a person sent from their own phone, and leaves them time to take the response.
            "answer" -> {
                val before = contacts().keys
                val session = engine.importPairing(incoming(), PairingSource.Paste).ok()
                report("review=" + (engine.pairing(session).first { it !is Load.Loading } as Load.Data).value)
                approve(session)
                outgoing(session)
                engine.submit(Command.RetryPairingRoute(session))
                await("active route", 720) { (contacts() - before).values.firstOrNull { it.route == Route.Active } }
                delay(20_000)
                report("paired with ${contacts().values.map { it.fingerprint }}")
            }
            // A direct message each way, after which each side knows the other has groups.
            "hello" -> {
                for (peer in peers) {
                    val contact = await("contact") { contacts()[peer] }
                    engine.send(SendText(UUID.randomUUID(), contact.conversation, "hello for the group test", null)).ok()
                }
                var looked = 0
                await("group support of everyone") {
                    if (looked++ % 120 == 60) {
                        val seen = engine.conversations.value.map { row ->
                            val messages = engine.history(row.id, HistoryWindow(null, 6))
                                .first { it !is Load.Loading }.let { (it as? Load.Data)?.value?.messages.orEmpty() }
                                .joinToString { "${it.direction} ${it.evidence}" }
                            "[${row.contact.value.toString().take(6)} ${row.route} ${row.groupSupport} $messages]"
                        }
                        report("rows=$seen waiting=${engine.diagnostics.value.waitingMessages} " +
                            "lost=${engine.diagnostics.value.lostMessages} problem=${engine.diagnostics.value.problem}")
                    }
                    val rows = engine.conversations.value
                    peers.all { peer ->
                        val id = contacts()[peer]?.id
                        rows.any { it.contact == id && it.groupSupport == GroupSupport.Yes }
                    }.takeIf { it }
                }
                // The others may still wait for what this side has yet to send.
                delay(30_000)
            }
            "create" -> {
                val members = peers.map { contacts().getValue(it).id }
                engine.submit(Command.CreateGroup(UUID.randomUUID(), members, groupName)).ok()
                await("the new group") { group() }
                // The others are not running, so nothing is acknowledged yet.
                delay(30_000)
            }
            "accept" -> {
                val view = await("invitation that can be accepted") { group()?.takeIf { it.canAccept } }
                engine.submit(Command.AcceptGroup(view.conversation)).ok()
                delay(30_000)
            }
            "active" -> await("an active group") { group()?.takeIf { it.state == GroupState.Active && it.canSend } }
            "say" -> {
                val view = await("an active group") { group()?.takeIf { it.canSend } }
                val text = arguments.getString("text")!!.replace('_', ' ')
                val reply = arguments.getString("replyTo")?.replace('_', ' ')?.let { quoted ->
                    history(view.conversation).single { it.text == quoted }
                }
                engine.send(SendText(UUID.randomUUID(), view.conversation, text, reply?.id, reply?.sender)).ok()
                // With nobody else running, only the server's answer can be waited for.
                val wanted = if (arguments.getString("offline") == null) Evidence.PeerAccepted else Evidence.ServerAccepted
                await("'$text' $wanted") {
                    history(view.conversation).single { it.text == text }
                        .takeIf { m -> m.deliveries.all { it.evidence >= wanted } }
                }
            }
            "expect" -> {
                val texts = arguments.getString("texts")!!.split(',').map { it.replace('_', ' ') }
                val view = await("group") { group()?.takeIf { it.state == GroupState.Active } }
                val found = await("texts $texts") {
                    history(view.conversation).takeIf { all -> texts.all { text -> all.any { it.text == text } } }
                }
                found.filter { it.text in texts && it.direction == Direction.Incoming }.forEach {
                    check(it.sender in view.members.map { member -> member.fingerprint })
                }
                engine.submit(Command.MarkShown(view.conversation, found.map { it.id }.toSet(), ForegroundToken(UUID.randomUUID()))).ok()
                // Lets the receipts go out before the process ends.
                delay(8_000)
            }
            "read" -> {
                val text = arguments.getString("text")!!.replace('_', ' ')
                val view = await("group") { group() }
                await("'$text' read by all") {
                    history(view.conversation).single { it.text == text }
                        .takeIf { m -> m.deliveries.all { it.evidence == Evidence.Read } }
                }
            }
            "leave" -> {
                val view = await("group") { group() }
                engine.submit(Command.LeaveGroup(view.conversation)).ok()
                await("left") { group()?.takeIf { it.state == GroupState.Left } }
                delay(8_000)
            }
            "departed" -> {
                val view = await("group") { group() }
                await("someone left") {
                    history(view.conversation).firstOrNull { it.notice == MessageNotice.MemberLeft }
                }
            }
            // A file to the one peer named. "until": done, pause (the receiver pauses), cancel or block,
            // where the last two are done here once a tenth has gone.
            "fileSend" -> {
                val contact = await("contact") { contacts()[peers.single()] }
                val name = arguments.getString("file")!!
                val source = File(context.cacheDir, name)
                val random = java.util.Random(name.hashCode().toLong())
                source.outputStream().use { out ->
                    val block = ByteArray(1 shl 16)
                    repeat(arguments.getString("mib")!!.toInt() * 16) { random.nextBytes(block); out.write(block) }
                }
                report("sha256=${sha256(source)}")
                val id = engine.sendFile(
                    SendFile(
                        UUID.randomUUID(), contact.conversation, name, "application/octet-stream", ByteArray(0),
                        source = source, mobileData = true,
                    ),
                ).ok()
                source.delete()
                suspend fun transfer() = history(contact.conversation).single { it.id == id }.attachment!!.transfer!!
                when (val until = arguments.getString("until")!!) {
                    "done", "pause" -> await("sent", 900) { transfer().takeIf { it.phase == TransferPhase.Done } }
                    else -> {
                        await("a tenth sent", 900) { transfer().takeIf { it.fraction >= 0.1f } }
                        report("at ${transfer().fraction} ${transfer().phase}")
                        if (until == "cancel") {
                            engine.submit(Command.CancelFile(contact.conversation, id)).ok()
                        } else {
                            engine.submit(Command.SetBlocked(contact.id, true)).ok()
                        }
                        await("cancelled here") { transfer().takeIf { it.phase == TransferPhase.Cancelled } }
                        // Long enough for anything wrongly still waiting to go out.
                        delay(60_000)
                        check(transfer().phase == TransferPhase.Cancelled)
                    }
                }
            }
            "fileReceive" -> {
                val contact = await("contact") { contacts()[peers.single()] }
                val name = arguments.getString("file")!!
                suspend fun row() = history(contact.conversation)
                    .lastOrNull { it.direction == Direction.Incoming && it.attachment?.name == name }
                val id = await("offer") { row() }.id
                suspend fun transfer() = history(contact.conversation).single { it.id == id }.attachment!!.transfer
                engine.submit(Command.DownloadFile(contact.conversation, id)).ok()
                when (arguments.getString("until")!!) {
                    "pause" -> {
                        await("a tenth received", 900) { transfer()?.takeIf { it.fraction >= 0.1f } }
                        engine.submit(Command.PauseFile(contact.conversation, id)).ok()
                        delay(10_000)
                        val paused = transfer()!!
                        check(paused.hold == TransferHold.ByYou) { "not paused: $paused" }
                        delay(20_000)
                        check(transfer()!!.fraction == paused.fraction) { "moved while paused" }
                        report("paused at ${paused.fraction}")
                        engine.submit(Command.ResumeFile(contact.conversation, id)).ok()
                    }
                    "cancel" -> await("cancelled by the sender", 900) {
                        transfer()?.takeIf { it.phase == TransferPhase.Cancelled }
                    }
                    // Nothing tells the receiver of a block: what arrives simply stops.
                    "block" -> {
                        var last = -1f
                        var still = 0
                        await("nothing more arrives", 900) {
                            val now = transfer()?.fraction ?: 0f
                            still = if (now == last && now > 0f) still + 1 else 0
                            last = now
                            true.takeIf { still >= 120 }
                        }
                        check(transfer()?.phase != TransferPhase.Done) { "the whole file arrived" }
                        report("stopped at $last")
                    }
                }
                if (arguments.getString("until") in listOf("done", "pause")) {
                    // A finished file no longer carries a transfer.
                    await("received", 900) { row()?.takeIf { it.attachment!!.available } }
                    report("sha256=${sha256(engine.file(contact.conversation, id, Direction.Incoming)!!)}")
                    delay(8_000)
                }
            }
            // Many measured files one after the other, both sides with the same "plan": name:packetKiB:parallel:aheadMB:sends,
            // where 0 is what the app does by itself. "from" skips runs that are done.
            "planSend", "planReceive" -> {
                val sending = step == "planSend"
                Meter.sink = java.io.FileOutputStream(File(context.filesDir, "meter.log"), true).bufferedWriter().let { out ->
                    { line -> synchronized(out) { out.write(line); out.newLine(); if (line.startsWith("run ")) out.flush() } }
                }
                val to = await("contact") { contacts()[peers.single()] }.conversation
                val mib = arguments.getString("mib")!!.toInt()
                val lan = arguments.getString("lan")!!
                val stop = if (arguments.getString("prof") != null) profile(File(context.filesDir, "profile.txt")) else null
                for (line in arguments.getString("plan")!!.split(',')) {
                    val (run, packet, parallel, ahead, sends) = line.split(':')
                    val name = "$run.bin"
                    // Both must have cut and limited alike before the file is offered.
                    Meter.parallel = parallel.toInt().takeIf { it > 0 }
                    Meter.ahead = ahead.toLong().takeIf { it > 0 }?.let { it shl 20 }
                    engine.submit(Command.SetLimits(packet.toInt().takeIf { it > 0 }, sends.toInt().takeIf { it > 0 })).ok()
                    val cpu = android.os.Process.getElapsedCpuTime()
                    peakPssKb = 0; peakHeapKb = 0
                    if (sending) {
                        delay(6_000)
                        val source = File(context.cacheDir, name)
                        val sha = writeLarge(source, mib)
                        report("$run plain ${plain(lan)}")
                        ping(to, "ready $run")
                        // The other side measures its Wi-Fi before the file is offered: it may download by itself.
                        await("go $run", 240) { page(to, null, 20).messages.firstOrNull { it.direction == Direction.Incoming && it.text == "go $run" } }
                        val memory = sampleMemory()
                        Meter.mark("run", "$line begin", Meter.now())
                        val began = android.os.Process.getElapsedCpuTime()
                        engine.sendFile(SendFile(UUID.randomUUID(), to, name, "application/octet-stream", ByteArray(0), source = source, mobileData = true)).ok()
                        source.delete()
                        val texts = pings(to, "$run out")
                        follow(to, name, Direction.Outgoing, 1_000)
                        Meter.mark("run", "$line end", Meter.now())
                        texts.cancel(); memory.cancel()
                        report("$run cpu=${android.os.Process.getElapsedCpuTime() - began}ms pss=${peakPssKb shr 10} heap=${peakHeapKb shr 10} sha256=$sha")
                    } else {
                        await("ready $run", 240) { page(to, null, 20).messages.firstOrNull { it.direction == Direction.Incoming && it.text == "ready $run" } }
                        report("$run plain ${plain(lan)}")
                        Meter.mark("run", "$line begin", Meter.now())
                        ping(to, "go $run")
                        val offer = await("offer of $name", 240) {
                            history(to).lastOrNull { it.direction == Direction.Incoming && it.attachment?.name == name }
                        }
                        val memory = sampleMemory()
                        val began = android.os.Process.getElapsedCpuTime()
                        engine.submit(Command.DownloadFile(to, offer.id))
                        val texts = pings(to, "$run in")
                        follow(to, name, Direction.Incoming, 1_000)
                        Meter.mark("run", "$line end", Meter.now())
                        texts.cancel(); memory.cancel()
                        val file = engine.file(to, offer.id, Direction.Incoming)!!
                        report("$run cpu=${android.os.Process.getElapsedCpuTime() - began}ms pss=${peakPssKb shr 10} heap=${peakHeapKb shr 10} sha256=${sha256(file)}")
                        delay(4_000)
                    }
                    named(to, name).forEach { engine.submit(Command.ConfirmDelete(to, it.id, it.order)).ok() }
                }
                stop?.invoke()
                delay(8_000)
            }
            // A measured file to the one peer named, with texts timed before and during it.
            "measureSend", "offerLarge" -> {
                setLimits()
                val to = await("contact") { contacts()[peers.single()] }.conversation
                val name = arguments.getString("file")!!
                val source = File(context.cacheDir, name)
                report("sha256=" + writeLarge(source, arguments.getString("mib")!!.toInt()))
                if (step == "measureSend") repeat(3) { report("text before ${ping(to, "before ${it + 1}") ?: "none"}ms") }
                val memory = sampleMemory()
                engine.sendFile(
                    SendFile(
                        UUID.randomUUID(), to, name, "application/octet-stream", ByteArray(0),
                        source = source, mobileData = true,
                    ),
                ).ok()
                source.delete()
                if (step == "offerLarge") {
                    // For the screen-off runs, which go on in the app itself once this process has ended.
                    delay(arguments.getString("stay")?.toLong() ?: 10_000)
                } else {
                    val texts = pings(to, "out")
                    follow(to, name, Direction.Outgoing)
                    texts.cancel()
                }
                memory.cancel()
                reportMemory()
            }
            "measureReceive" -> {
                setLimits()
                val to = await("contact") { contacts()[peers.single()] }.conversation
                val name = arguments.getString("file")!!
                val offer = await("offer", 600) {
                    history(to).lastOrNull { it.direction == Direction.Incoming && it.attachment?.name == name }
                }
                val memory = sampleMemory()
                engine.submit(Command.DownloadFile(to, offer.id))
                val texts = pings(to, "in")
                follow(to, name, Direction.Incoming)
                texts.cancel()
                memory.cancel()
                reportMemory()
                val file = engine.file(to, offer.id, Direction.Incoming)!!
                report("size=${file.length()} sha256=${sha256(file)}")
                delay(8_000)
            }
            // One file to the whole group; "act" is what the sender does meanwhile, to the member in "peers" if any.
            "groupSend" -> {
                val to = await("an active group", 300) { group()?.takeIf { it.canSendFiles } }.conversation
                val name = arguments.getString("file")!!
                val source = File(context.cacheDir, name)
                report("sha256=" + writeLarge(source, arguments.getString("mib")!!.toInt()))
                val id = UUID.randomUUID()
                engine.sendFile(
                    SendFile(id, to, name, "application/octet-stream", ByteArray(0), source = source, mobileData = true),
                ).ok()
                source.delete()
                val member = peers.singleOrNull()
                val act = arguments.getString("act")
                var acted = false
                var last = ""
                fun over(one: RecipientDelivery) = one.leftBeforeArrival || one.transfer?.phase.let {
                    it == TransferPhase.Done || it == TransferPhase.Cancelled || it == TransferPhase.Failed
                }
                await("the end of every copy", arguments.getString("limit")?.toInt() ?: 900) {
                    val message = history(to).single { it.id.value == id }
                    val now = message.deliveries.joinToString(" ") { one ->
                        val part = ((one.transfer?.fraction ?: 0f) * 10).toInt() * 10
                        "${one.member.take(6)}:${one.transfer?.phase}:$part:${one.transfer?.hold}:${one.evidence}"
                    }
                    if (now != last) report(now)
                    last = now
                    val copy = message.deliveries.find { it.member == member }?.transfer
                    if (!acted && act != null && copy?.phase == TransferPhase.Active && copy.fraction > 0.1f) {
                        acted = true
                        val target = message.id
                        when (act) {
                            "cancel" -> engine.submit(Command.CancelFile(to, target, member)).ok()
                            "pause" -> {
                                engine.submit(Command.PauseFile(to, target, member)).ok()
                                delay(20_000)
                                report("paused at ${history(to).single { it.id == target }.deliveries.map { it.transfer?.fraction to it.transfer?.hold }}")
                                engine.submit(Command.ResumeFile(to, target, member)).ok()
                            }
                        }
                    }
                    message.takeIf { it.deliveries.all(::over) }
                }
                delay(5_000)
                val end = history(to).single { it.id.value == id }
                report("end ${end.evidence} ${end.sendStatus} " + end.deliveries.joinToString(" ") { "${it.member.take(6)}:${it.transfer?.phase}:${it.evidence}:left=${it.leftBeforeArrival}" })
            }
            // Takes the file, or with "act" declines it, or leaves the group while it arrives.
            "groupReceive" -> {
                val to = await("the group", 300) { group()?.takeIf { it.state == GroupState.Active } }.conversation
                val name = arguments.getString("file")!!
                val act = arguments.getString("act")
                val offer = await("offer", 600) { history(to).firstOrNull { it.attachment?.name == name && it.attachment?.transfer != null } }
                check(contacts().values.none { named(it.conversation, name).isNotEmpty() }) { "it is in a direct chat too" }
                report("offered ${offer.attachment?.transfer?.phase} ${offer.attachment?.size}")
                if (act == "decline") {
                    engine.submit(Command.CancelFile(to, offer.id)).ok()
                    delay(15_000)
                } else {
                    if (offer.attachment?.transfer?.phase == TransferPhase.Offered) engine.submit(Command.DownloadFile(to, offer.id))
                    if (act == "leave") {
                        await("some of it") { named(to, name).single().attachment!!.transfer!!.takeIf { it.fraction > 0.1f } }
                        engine.submit(Command.LeaveGroup(to)).ok()
                        delay(15_000)
                        val left = named(to, name).single().attachment!!
                        report("after leaving ${left.transfer?.phase} available=${left.available}")
                        check(!left.available)
                    } else {
                        follow(to, name, Direction.Incoming)
                        val file = engine.file(to, offer.id, Direction.Incoming)!!
                        report("size=${file.length()} sha256=${sha256(file)}")
                        delay(8_000)
                    }
                }
            }
            // After the process was killed or the app ran by itself: waits for the end and checks the file.
            "followOut", "followIn" -> {
                setLimits()
                val direction = if (step == "followOut") Direction.Outgoing else Direction.Incoming
                val to = await("contact") { contacts()[peers.single()] }.conversation
                val name = arguments.getString("file")!!
                val memory = sampleMemory()
                follow(to, name, direction)
                memory.cancel()
                reportMemory()
                if (direction == Direction.Incoming) {
                    val id = named(to, name).first { it.direction == direction }.id
                    val file = engine.file(to, id, direction)!!
                    report("size=${file.length()} sha256=${sha256(file)}")
                }
                delay(8_000)
            }
            // Removes the test file and its message, to free the space.
            // Fix link. The run may end in between, which is what a restart is.
            "fixBreak" -> {
                engine.submit(Command.Disconnect(contacts().getValue(peers.single()).id)).ok()
                await("link gone here") { contacts().getValue(peers.single()).route.takeIf { it != Route.Active } }
            }
            "fixGet", "fixEnter" -> {
                val contact = contacts().getValue(peers.single())
                report("route=${contact.route}")
                if (step == "fixGet") {
                    engine.submit(Command.GetLinkCode(contact.id)).ok()
                    val fix = await("a code") { engine.linkFixes.value.find { it.contact == contact.id && it.code != null } }
                    File(exchange, "pair.out").writeText(fix.code + "#")
                } else {
                    val code = String(incoming().copyBytes())
                    engine.submit(Command.EnterLinkCode(contact.id, code)).ok()
                }
                report("under way " + engine.linkFixes.value.map { "${it.checking} ${it.result}" })
                if (arguments.getString("stop") == null) awaitFixed(contact.id)
            }
            "fixWait" -> awaitFixed(contacts().getValue(peers.single()).id)
            "drop" -> {
                val to = await("contact") { contacts()[peers.single()] }.conversation
                val files = named(to, arguments.getString("file")!!)
                files.forEach { engine.submit(Command.ConfirmDelete(to, it.id, it.order)).ok() }
                report("dropped ${files.size}")
                delay(3_000)
            }
            "limits" -> {
                setLimits()
                report("limits=" + engine.diagnostics.value.limits)
            }
            // An own picture of 3000 x 2000: red where the circle is, green around it. With `where` its middle, from the left.
            "picture" -> {
                val files = us.voidpoint.arqs.chat.ui.PictureFiles(context)
                val where = arguments.getString("where")?.toFloat() ?: .5f
                val made = android.graphics.Bitmap.createBitmap(3000, 2000, android.graphics.Bitmap.Config.ARGB_8888)
                made.eraseColor(android.graphics.Color.GREEN)
                android.graphics.Canvas(made).drawRect(
                    3000 * where - 500, 500f, 3000 * where + 500, 1500f, android.graphics.Paint().apply { color = android.graphics.Color.RED },
                )
                val bytes = java.io.ByteArrayOutputStream().also { made.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
                val name = files.add { bytes.inputStream() }
                engine.submit(Command.SetOwnAvatar(files.finish(name, PicturePart(where, .5f, 2f)))).ok()
                files.keepOnly(emptyList())
                val source = engine.avatarSource(await("own picture") { engine.installation.value.avatar })!!
                report("part=${source.part} whole=${source.picture.size}")
                delay(15_000)
            }
            // A real photo that the host put into cache/lab, cleaned as the app cleans it, to the one peer named.
            "photoSend" -> {
                val contact = await("contact") { contacts()[peers.single()] }
                val name = arguments.getString("file")!!
                val cleaned = File(context.cacheDir, "photo-to-send")
                val started = System.currentTimeMillis()
                us.voidpoint.arqs.chat.ui.PhotoFile.source(File(context.cacheDir, "lab/$name")) { source ->
                    cleaned.outputStream().buffered().use { PhotoCleaner.clean(source)!!.writeTo(it) }
                }
                report("cleaned in ${System.currentTimeMillis() - started} ms, size=${cleaned.length()} sha256=${sha256(cleaned)}")
                val id = engine.sendFile(
                    SendFile(
                        UUID.randomUUID(), contact.conversation, name, arguments.getString("type") ?: "image/jpeg", ByteArray(0),
                        source = cleaned, mobileData = true,
                    ),
                ).ok()
                cleaned.delete()
                await("sent", arguments.getString("limit")?.toInt() ?: 900) {
                    history(contact.conversation).single { it.id == id }.attachment?.transfer?.takeIf { it.phase == TransferPhase.Done }
                }
                report("sent in ${(System.currentTimeMillis() - started) / 1000} s")
            }
            "state" -> report(state())
            // Removes only what the test made: the named group and the named peers.
            "cleanup" -> {
                group()?.let { view ->
                    if (view.state == GroupState.Active) engine.submit(Command.LeaveGroup(view.conversation)).ok()
                    if (view.state == GroupState.Waiting) engine.submit(Command.CancelGroup(view.conversation)).ok()
                    if (view.state == GroupState.Invited) engine.submit(Command.DeclineGroup(view.conversation)).ok()
                    delay(8_000)
                    engine.submit(Command.DeleteGroup(view.conversation)).ok()
                }
                for (peer in peers) {
                    val contact = contacts()[peer] ?: continue
                    engine.submit(Command.ConfirmRemove(contact.id, deleteHistory = true)).ok()
                }
                delay(10_000)
                report("contacts=" + engine.conversations.value.size + " groups=" + engine.groups.value.size)
            }
            // Blocks and an unfinished pairing that an earlier test left behind.
            "release" -> {
                val held = engine.diagnostics.first { it.held.any { it.fingerprint in peers } || peers.isEmpty() }.held
                for (contact in held.filter { it.fingerprint in peers && it.blocked }) {
                    engine.submit(Command.SetBlocked(contact.id, false)).ok()
                }
                if (arguments.getString("pairings") != null) {
                    engine.pendingPairings.value.singleOrNull()?.let { engine.submit(Command.CancelPairing(it)).ok() }
                }
                delay(8_000)
                report(
                    "released; held test contacts=" + engine.diagnostics.value.held.count { it.fingerprint in peers } +
                        " other held=" + engine.diagnostics.value.held.count { it.fingerprint !in peers } +
                        " pairings=" + engine.pendingPairings.value.size,
                )
            }
            else -> error("unknown step")
        }
        report("step done")
    }
}
