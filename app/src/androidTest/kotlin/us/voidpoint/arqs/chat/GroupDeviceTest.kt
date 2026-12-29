package us.voidpoint.arqs.chat

import android.os.Bundle
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.voidpoint.arqs.chat.contract.*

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

    private suspend fun history(id: ConversationId): List<Message> =
        (engine.history(id, HistoryWindow(null, 100)).first { it !is Load.Loading } as Load.Data).value.messages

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

    /** Takes the pairing bytes the host wrote here. */
    private suspend fun incoming(): PairingBytes {
        val file = File(context.filesDir, "pair.in")
        val text = await("peer pairing data") { if (file.isFile) file.readText().trim().takeIf { it.endsWith("#") } else null }
        file.delete()
        return PairingBytes(Base64.decode(text.dropLast(1), Base64.DEFAULT))
    }

    private suspend fun outgoing(session: SessionId) {
        val bytes = engine.exportPairing(session).ok()
        File(context.filesDir, "pair.out").writeText(Base64.encodeToString(bytes.copyBytes(), Base64.NO_WRAP) + "#")
        report("pairing data ready")
    }

    private suspend fun approve(session: SessionId) {
        val view = (engine.pairing(session).first { it !is Load.Loading } as Load.Data).value
        engine.submit(Command.ApprovePairing(session, view.review!!, null)).ok()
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
                if (engine.installation.value.identity == IdentityStatus.Uninitialized) {
                    engine.submit(Command.Initialize(arguments.getString("name")!!)).ok()
                }
                await("enrollment") { engine.installation.value.enrollment.takeIf { it == EnrollmentStatus.Active } }
                report("fingerprint=" + await("fingerprint") { engine.installation.value.fingerprint })
                report("contacts=" + engine.conversations.value.size + " groups=" + engine.groups.value.size)
            }
            "invite", "respond" -> {
                val before = contacts().keys
                val session = if (step == "invite") {
                    engine.submit(Command.StartPairing(PairingMode.Combined, null)).ok().also {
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
            else -> error("unknown step")
        }
        report("step done")
    }
}
