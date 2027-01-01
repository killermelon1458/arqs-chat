package us.voidpoint.arqs.chat.ui

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.Screen
import us.voidpoint.arqs.chat.ui.logic.Section

/**
 * Takes pictures of the screens with made-up content, for a person to look at. Only with `-e look Plum,Forest`;
 * they are in the app's files folder, under "look". It touches none of the app's data but the colors of the next start.
 */
class LookDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val at = Instant.now().minusSeconds(3_600)
    private fun print(name: String) = name.first().lowercase().repeat(64)

    private fun contact(name: String, route: Route = Route.Active) = ContactView(
        ContactId(UUID.nameUUIDFromBytes(name.toByteArray())), ConversationId(UUID.nameUUIDFromBytes("c$name".toByteArray())),
        name, null, null, print(name), Trust.Verified, route, null, false, false,
    )

    private var order = 0L
    private fun line(
        text: String, outgoing: Boolean = false, evidence: Evidence? = Evidence.Read, file: Attachment? = null,
        status: SendStatus = SendStatus.Settled, sender: String? = null, reactions: List<Reaction> = emptyList(), reply: Reply? = null,
    ) = Message(
        MessageId(UUID.randomUUID()), if (outgoing) Direction.Outgoing else Direction.Incoming, text, ++order,
        at.plusSeconds(order * 60), reply, evidence.takeIf { outgoing }, status.takeIf { outgoing },
        retryable = status == SendStatus.Failed, attachment = file, sender = sender, reactions = reactions,
    )

    private fun member(name: String, self: Boolean = false) = GroupMemberView(
        print(name), if (self) null else contact(name).id, name, null, self, self, GroupAnswer.Accepted, GroupRequirement.Ready, false,
    )

    @Test fun theReadBadgeIsClearInThePhonesOwnColors() {
        assumeTrue(phoneHasColors)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        fun contrast(a: Color, b: Color) = (maxOf(a.luminance(), b.luminance()) + .05f) / (minOf(a.luminance(), b.luminance()) + .05f)
        for (scheme in listOf(dynamicDarkColorScheme(context), dynamicLightColorScheme(context))) {
            val grounds = listOf(scheme.primaryContainer, scheme.tertiaryContainer, scheme.background).map { contrast(scheme.primary, it) }
            val marks = contrast(scheme.onPrimary, scheme.primary)
            println("read badge on own, highlight, chat: $grounds, marks: $marks")
            assertTrue("$grounds", grounds.all { it >= 3 })
            assertTrue("$marks", marks >= 4.5f)
        }
    }

    /** A person who stands to the left in a wide photo. */
    private fun drawFace() = Bitmap.createBitmap(1600, 1000, Bitmap.Config.ARGB_8888).also {
        val canvas = android.graphics.Canvas(it)
        fun paint(color: Long) = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { this.color = color.toInt() }
        canvas.drawColor(0xFF9CC7E8.toInt())
        canvas.drawRect(0f, 700f, 1600f, 1000f, paint(0xFF7DA86B))
        canvas.drawCircle(1300f, 180f, 90f, paint(0xFFFFE08A))
        canvas.drawOval(330f, 640f, 870f, 1300f, paint(0xFF3D5A80))
        canvas.drawCircle(600f, 460f, 210f, paint(0xFFE8B996))
        canvas.drawArc(380f, 230f, 820f, 640f, 180f, 180f, true, paint(0xFF5B3A29))
        for (x in listOf(520f, 680f)) canvas.drawCircle(x, 470f, 20f, paint(0xFF2B2B2B))
        canvas.drawArc(520f, 480f, 680f, 600f, 20f, 140f, false, paint(0xFFA34A4A).apply { style = android.graphics.Paint.Style.STROKE; strokeWidth = 12f })
    }

    @Test fun pictures() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val wanted = InstrumentationRegistry.getArguments().getString("look")
        assumeTrue("only on request", wanted != null)
        val folder = File(instrumentation.targetContext.filesDir, "look").apply { deleteRecursively(); mkdirs() }
        val sam = contact("Sam")
        val kim = contact("Kim", Route.Unavailable)
        val trip = ConversationId(UUID.randomUUID())
        val picture = ByteArrayOutputStream().also {
            Bitmap.createBitmap(400, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF7FA8C9.toInt()) }.compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        val chat = listOf(
            line("Are you coming on Saturday? The weather looks good: https://example.org/weather"),
            line("Yes, I'll bring the map.", true, reactions = listOf(Reaction("\uD83D\uDC4D", "Sam", false))),
            line("photo.png", file = Attachment("photo.png", "image/png", picture.size.toLong(), true)),
            line("Great! Look at this", reply = Reply(MessageId(UUID.randomUUID()), "Yes, I'll bring the map.", ReplyAvailability.Available), reactions = listOf(Reaction("\u2764\uFE0F", "You", true))),
            line("route.pdf", true, Evidence.Queued, Attachment("route.pdf", "application/pdf", 9_000_000, true, transfer = TransferState(TransferPhase.Active, .4f)), SendStatus.Sending),
            line("Voice message.m4a", true, Evidence.PeerAccepted, Attachment("Voice message.m4a", "audio/mp4", 40_000, true)),
            line("Voice message.m4a", file = Attachment("Voice message.m4a", "audio/mp4", 40_000, true)),
            line("holiday.dng", file = Attachment("holiday.dng", "image/x-adobe-dng", 81_600_000, true)),
            line("empty.dng", file = Attachment("empty.dng", "image/x-adobe-dng", 40_000_000, true)),
            line("Accepted by the server", true, Evidence.ServerAccepted),
            line("This one was not sent", true, Evidence.Queued, status = SendStatus.Failed),
        )
        val group = listOf(
            line("Who has the tent?", sender = print("Sam")), line("Me", sender = print("Kim")),
            line("Then I'll bring food", true, Evidence.Read, sender = print("Me")),
        )
        val scenario = ScenarioEngine(
            contacts = listOf(sam, kim, contact("Alex")), initialMessages = mapOf(sam.conversation to chat, trip to group),
            groups = listOf(GroupView(trip, "Trip", null, GroupState.Active, false, listOf(member("Me", true), member("Sam"), member("Kim")),
                null, false, false, 0, canSend = true, updatedAt = at)),
        )
        val session = SessionId(UUID.randomUUID())
        scenario.setPairing(PairingView(
            session, PairingMode.Combined, PairingRole.Responder, PairingStage.Review, Instant.now().plusSeconds(500), print("Sam"),
            PairingSource.Camera, null, Route.Unavailable, false, displayHint = "Sam",
        ))
        val look = MutableStateFlow(Preferences(Appearance.Dark, DEFAULT_THEME, true, true))
        val setup = MutableStateFlow(scenario.installation.value)
        val engine = object : ChatEngine by scenario {
            override val preferences = look
            override val installation = setup
            override suspend fun fileBytes(conversation: ConversationId, message: MessageId, direction: Direction) =
                when (chat.find { it.id == message }?.text) {
                    "photo.png" -> picture
                    "holiday.dng" -> rawSample(ByteArrayOutputStream().also { drawFace().compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray(), 1)
                    "empty.dng" -> rawSample(null)
                    else -> null
                }
        }
        val model = AppViewModel(engine)
        val face = File(instrumentation.targetContext.cacheDir, "face.jpg").apply { outputStream().use { drawFace().compress(Bitmap.CompressFormat.JPEG, 92, it) } }
        compose.runOnUiThread {
            compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            compose.activity.enableEdgeToEdge()
        }
        // On its side only when asked for; the test's own window turns, not the device's setting.
        InstrumentationRegistry.getArguments().getString("side")?.let {
            compose.activity.requestedOrientation =
                if (it == "landscape") ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        compose.setContent { ChatApp(model) }
        for (theme in wanted!!.split(',')) for (appearance in listOf(Appearance.Dark, Appearance.Light)) {
            look.value = look.value.copy(appearance = appearance, accent = themeChoices().first { it.first == theme }.second)
            fun shot(name: String) {
                compose.waitForIdle()
                Thread.sleep(700)
                val whole = instrumentation.uiAutomation.takeScreenshot()
                File(folder, "$theme-$appearance-$name.png").outputStream().use { whole.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            fun open(screen: Screen?) {
                compose.runOnUiThread { model.home(); screen?.let(model::navigate) }
                compose.waitForIdle()
            }
            open(null); shot("1list")
            compose.onNodeWithContentDescription("New contact or group").performClick(); shot("2plus")
            compose.onNodeWithContentDescription("Close menu").performClick()
            open(Screen.Chat(sam.conversation, sam.id)); shot("3chat")
            compose.onAllNodes(hasScrollAction()).onFirst().performScrollToNode(hasText("Yes, I'll bring the map.")); shot("3top")
            compose.onAllNodes(hasScrollAction()).onFirst().performScrollToNode(hasText("holiday.dng") or hasContentDescription("Received photo, RAW"))
            compose.waitUntil(20_000) { compose.onAllNodesWithContentDescription("Received photo, RAW", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            shot("Fraw")
            compose.onNodeWithContentDescription("Received photo, RAW").performClick(); shot("Fviewer")
            compose.onNodeWithContentDescription("Close").performClick()
            val item = PendingAttachment(UUID.randomUUID(), true, "old.tif", "image/tiff", 9_000_000, ByteArray(10), location = LocationLeft.Certain)
            compose.runOnUiThread { model.attach(sam.conversation, item) }; shot("Flocation")
            compose.runOnUiThread { model.removeAttachment(sam.conversation, item.id) }
            open(Screen.Group(trip)); shot("4group")
            open(Screen.Pairing(session)); shot("5pairing")
            open(Screen.NewChat); shot("6new")
            open(Screen.Contact(sam.id)); shot("7contact")
            compose.onNode(hasScrollAction()).performScrollToNode(hasText("Remove contact")); shot("7end")
            compose.onAllNodesWithText("Remove contact").onFirst().performClick(); shot("8dialog")
            compose.onAllNodesWithText("Cancel").onFirst().performClick()
            open(Screen.FixLink(sam.id)); shot("Bfix")
            for ((name, screen) in listOf(
                "chat" to Screen.ChatSettings(sam.id), "chatbroken" to Screen.ChatSettings(kim.id), "connection" to Screen.ChatConnection(sam.id),
                "downloads" to Screen.Downloads(null, false), "ownlimits" to Screen.Downloads(sam.conversation, false),
                "group" to Screen.GroupDetails(trip), "groupsettings" to Screen.GroupSettings(trip), "0main" to Screen.Settings,
            ) + Section.entries.map { it.name.lowercase() to Screen.SettingsOf(it) }) {
                open(screen); shot("S$name")
                // The rest of a page that is longer than the screen.
                if (screen !is Screen.SettingsOf || screen.section != Section.License && screen.section != Section.Notices) {
                    compose.onNode(hasScrollAction()).performTouchInput { swipeUp() }; shot("S$name-end")
                }
            }
            open(Screen.SettingsOf(Section.Profile))
            compose.runOnUiThread { model.pictures.pick(compose.activity, android.net.Uri.fromFile(face), "own") }
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("sample").fetchSemanticsNodes().isNotEmpty() }
            shot("Eeditor")
            compose.onNodeWithTag("frame").performTouchInput {
                pinch(center - Offset(60f, 0f), center - Offset(200f, 0f), center + Offset(60f, 0f), center + Offset(200f, 0f))
            }
            compose.onNodeWithTag("frame").performTouchInput { swipe(center, center + Offset(90f, 60f), 200) }
            shot("Ezoomed")
            compose.runOnUiThread { model.pictures.cancel(compose.activity) }
            setup.value = setup.value.copy(displayName = null); open(null); shot("Dsetup")
            setup.value = scenario.installation.value
        }
    }
}
