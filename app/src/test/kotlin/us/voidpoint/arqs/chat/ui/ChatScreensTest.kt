package us.voidpoint.arqs.chat.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.Icons
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntRect
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.PictureSlot

/** The real chat composables, rendered without a device. Content is generated. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class ChatScreensTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun message(
        text: String,
        outgoing: Boolean,
        attachment: Attachment? = null,
        status: SendStatus? = if (outgoing) SendStatus.Settled else null,
        evidence: Evidence? = if (outgoing) Evidence.PeerAccepted else null,
        retryable: Boolean = false,
    ) = Message(
        MessageId(UUID.randomUUID()), if (outgoing) Direction.Outgoing else Direction.Incoming, text, 1,
        Instant.parse("2026-12-25T18:00:00Z"), null, evidence, status, retryable, attachment = attachment,
    )

    private val image = Attachment("hills.png", "image/png", 48_000, true)
    private val file = Attachment("notes-from-tuesday.pdf", "application/pdf", 91_000, true)

    private fun picture(width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(120, 180, 230))
        val paint = Paint().apply { color = Color.rgb(60, 140, 80) }
        canvas.drawCircle(width * .25f, height * 1.1f, width * .5f, paint)
        canvas.drawCircle(width * .85f, height * 1.2f, width * .55f, paint)
        paint.color = Color.rgb(250, 210, 80)
        canvas.drawCircle(width * .75f, height * .25f, minOf(width, height) * .12f, paint)
        return bitmap
    }

    @Composable
    private fun Chat() {
        val photo = ChatPhoto(picture(800, 600).asImageBitmap())
        Column {
            @Composable
            fun bubble(message: Message, picture: PictureSlot = PictureSlot.Picture, shown: Boolean = false) =
                MessageBubble(
                    message, false, true, {}, {}, {}, {}, picture, null, if (message.direction == Direction.Outgoing) "Me" else "Sam",
                    if (shown) photo else null,
                )
            bubble(message("One line.", false))
            bubble(message("A longer message that runs over several lines so that the picture beside it can be checked against the bottom of the bubble.", false))
            bubble(message("hills.png", false, image), shown = true)
            bubble(message("Here is the view.", true))
            bubble(message("hills.png", true, image), shown = true)
            bubble(message(file.name, true, file), PictureSlot.None)
        }
    }

    /** Written only when the build asks for screenshots. */
    private fun shot(name: String, view: View = compose.activity.window.decorView) {
        val directory = System.getProperty("screenshots") ?: System.getenv("SCREENSHOTS") ?: return
        compose.waitForIdle()
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(Canvas(bitmap)) }
        File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun show(dark: Boolean, fontScale: Float = 1f, content: @Composable () -> Unit) = compose.setContent {
        val density = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
            ChatTheme(if (dark) Appearance.Dark else Appearance.Light, null) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { content() }
            }
        }
    }

    @Test fun chatLight() {
        show(false) { Chat() }
        // Photos and files show no name in the chat unless they are not pictures.
        compose.onNodeWithText("hills.png").assertDoesNotExist()
        compose.onNodeWithText(file.name).assertExists()
        compose.onNodeWithContentDescription("Received photo").assertExists()
        shot("chat-light")
    }

    @Test fun chatDarkWithLargeText() {
        show(true, 1.8f) { Chat() }
        shot("chat-dark-large-text")
    }

    @Test fun aTapOpensAPhotoAndAHoldOpensItsMenu() {
        var opened = 0
        var menus = 0
        show(false) {
            MessageBubble(
                message("hills.png", false, image), false, true, {}, {}, {}, { menus++ },
                photo = ChatPhoto(picture(400, 300).asImageBitmap()), onOpenPhoto = { opened++ },
            )
        }
        val photo = compose.onNodeWithContentDescription("Received photo")
        photo.performClick()
        assertEquals(1 to 0, opened to menus)
        photo.performTouchInput { longClick() }
        assertEquals(1 to 1, opened to menus)
    }

    // Below API 28: the offline renderer cannot run the selection magnifier.
    @Config(sdk = [27])
    @Test fun aTapOnTextOpensTheMenuAndAHoldOnlySelects() {
        var menus = 0
        show(false) { MessageBubble(message("Select part of this sentence", false), false, true, {}, {}, {}, { menus++ }) }
        val text = compose.onNodeWithText("Select part of this sentence", useUnmergedTree = true)
        text.performTouchInput { longClick() }
        compose.waitForIdle()
        assertEquals(0, menus)
        // The first tap only drops the selection.
        text.performTouchInput { click() }
        compose.waitForIdle()
        assertEquals(0, menus)
        text.performTouchInput { advanceEventTime(1_000); click() }
        compose.waitForIdle()
        assertEquals(1, menus)
    }

    @Test fun theMenuIsReachableWithoutTouch() {
        var menus = 0
        show(false) { MessageBubble(message("hi", false), false, true, {}, {}, {}, { menus++ }) }
        compose.onNode(hasClickAction() and hasAnyDescendantOrSelf("Received: hi"), useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1, menus)
    }

    private fun hasAnyDescendantOrSelf(description: String) =
        hasContentDescription(description) or hasAnyDescendant(hasContentDescription(description))

    // The selection magnifier of later versions does not run under Robolectric.
    @org.robolectric.annotation.Config(sdk = [27])
    @Test fun aLinkOpensAndDoesNotOpenTheMenu() {
        var menus = 0
        val opened = mutableListOf<String>()
        val handler = object : UriHandler {
            override fun openUri(uri: String) { opened += uri }
        }
        show(false) {
            CompositionLocalProvider(LocalUriHandler provides handler) {
                MessageBubble(message("https://example.org/page", false), false, true, {}, {}, {}, { menus++ })
            }
        }
        compose.onNodeWithText("https://example.org/page", useUnmergedTree = true)
            .performTouchInput { click(centerLeft + Offset(20f, 0f)) }
        compose.waitForIdle()
        assertEquals(listOf("https://example.org/page"), opened)
        assertEquals(0, menus)
        // Holding it selects text instead.
        compose.onNodeWithText("https://example.org/page", useUnmergedTree = true)
            .performTouchInput { longClick(centerLeft + Offset(20f, 0f)) }
        compose.waitForIdle()
        assertEquals(1, opened.size)
    }

    @Test fun aSingleTapOnAFullScreenPhotoHidesTheControlsWithoutMovingIt() {
        val photo = ChatPhoto(picture(400, 300).asImageBitmap())
        show(false) {
            var controls by remember { mutableStateOf(true) }
            PhotoViewerContent(photo.image, "hills.png", 100, controls, { controls = !controls }, PhotoActions({}, {}, {}, {}), {})
        }
        val image = compose.onNodeWithContentDescription("Picture: hills.png")
        val before = image.getBoundsInRoot()
        listOf("Reply", "Save", "Info", "Delete from this device").forEach { compose.onNodeWithText(it).assertExists() }
        shot("viewer")
        val area = compose.onNodeWithTag("photo")
        // Neither a double tap nor a drag counts as a tap.
        area.performTouchInput { doubleClick() }
        compose.mainClock.advanceTimeBy(1_000)
        area.performTouchInput { swipeLeft() }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithContentDescription("Close").assertExists()
        area.performTouchInput { doubleClick() }
        compose.mainClock.advanceTimeBy(1_000)
        area.performTouchInput { click() }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithContentDescription("Close").assertDoesNotExist()
        compose.onNodeWithText("Reply").assertDoesNotExist()
        assertEquals(before, image.getBoundsInRoot())
        area.performTouchInput { click() }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithContentDescription("Close").assertExists()
    }

    private fun labels(message: Message, allowed: Boolean = true) =
        messageActions(message, allowed, {}, {}, {}, {}, {}, {}, {}).map { it.label }

    @Test fun menuActionsDependOnTheMessage() {
        assertEquals(listOf("Reply", "Copy", "Info", "Delete from this device"), labels(message("hi", false)))
        assertEquals(listOf("Reply", "Save", "Copy file name", "Info", "Delete from this device"), labels(message("a", false, image)))
        assertEquals(
            listOf("Reply", "Save", "Copy file name", "Info", "Cancel sending", "Delete from this device"),
            labels(message("a", true, file, SendStatus.Sending, null)),
        )
        assertEquals(
            listOf("Reply", "Copy", "Info", "Retry", "Delete from this device"),
            labels(message("hi", true, status = SendStatus.Failed, evidence = null, retryable = true)),
        )
        assertEquals(3, messageInfo(message("a", false, image)).count { it.startsWith("Name") || it.startsWith("Size") || it.startsWith("Type") })
    }

    @Test fun menu() {
        val held = message("Hold a message to get this menu.", true)
        show(false) {
            MessageMenuContent(IntRect(300, 300, 780, 390), true, messageActions(held, true, {}, {}, {}, {}, {}, {}, {}), {}) {
                BubbleBody(held, false, null, null, {}, null, {})
            }
        }
        compose.onNodeWithText("Delete from this device").assertExists()
        shot("menu-light")
    }

    @Test fun aVeryLargePictureIsPreparedStoppedAndFreedBelowItsMessage() {
        val told = mutableListOf<String>()
        val offer = LargeState.Offered(45_680, 28_406, 49_000_000)
        var state by mutableStateOf<LargeState>(offer)
        val nebula = message("nebula.jpg", false, Attachment("nebula.jpg", "image/jpeg", 1_297_636_842, true))
        fun slot() = LargeSlot(state, { told += "view" }, { told += "cancel" }, { told += "free" })
        show(true) { MessageBubble(nebula, false, true, {}, {}, {}, {}, large = slot()) }
        fun menu() = messageActions(nebula, true, {}, {}, {}, {}, {}, {}, {}, large = slot()).map { it.label }

        compose.onNodeWithText("45,680 × 28,406 pixels. Viewing it takes about 46.7 MB of storage.").assertExists()
        compose.onNodeWithText("View picture").performClick()
        assertTrue("View picture" in menu())
        shot("large-offered")

        state = LargeState.Waiting(offer)
        compose.onNodeWithText("Waiting for another picture").assertExists()
        state = LargeState.Preparing(offer, .43f)
        compose.onNodeWithText("Preparing the picture, 43%").assertExists()
        compose.onNodeWithText("View picture").assertDoesNotExist()
        compose.onNodeWithText("Cancel").performClick()
        assertTrue("Stop preparing the picture" in menu())
        shot("large-preparing")

        state = LargeState.Ready(34_000_000)
        compose.onNodeWithText("Free up 32.4 MB").performClick()
        assertTrue("Free up 32.4 MB" in menu())
        assertEquals(listOf("view", "cancel", "free"), told)
    }

    @Test fun enlargingAVeryLargePictureShowsSomethingBeforeItIsSharp() {
        val order = mutableListOf<String>()
        val picture = picture(400, 300).asImageBitmap()
        show(false) {
            PhotoViewerContent(
                picture, "nebula.jpg", 100, true, {}, PhotoActions({}, {}, {}, {}), {},
                { order += "sharp"; picture }, androidx.compose.ui.unit.IntSize(45_680, 28_406),
                large = Triple("Free up 32.4 MB", Icons.Default.Info) { order += "free" }, first = { order += "first"; picture },
            )
        }
        compose.onNodeWithText("Free up 32.4 MB").assertExists()
        assertTrue(order.isEmpty())
        compose.onNodeWithTag("photo").performTouchInput { doubleClick() }
        repeat(3) { compose.waitForIdle(); compose.mainClock.advanceTimeBy(500) }
        assertEquals(listOf("first", "sharp"), order.take(2))
        compose.onNodeWithText("Free up 32.4 MB").performClick()
        assertEquals("free", order.last())
    }

    @Test fun aPhotoWhoseLocationCannotBeRemovedWaitsForAnAnswer() {
        val answers = mutableListOf<String>()
        val certain = PendingAttachment(UUID.randomUUID(), true, "old.tif", "image/tiff", 9_000, ByteArray(5), location = LocationLeft.Certain)
        val possible = PendingAttachment(UUID.randomUUID(), true, "camera.cr3", "image/x-canon-cr3", 9_000, ByteArray(5), location = LocationLeft.Possible)
        show(false) {
            ComposerBar(
                "", null, false, {}, {}, {}, waiting = listOf(certain, possible),
                onRemove = { answers += "remove" }, onSendLocation = { answers += "send" },
            )
        }
        compose.onNodeWithText("This photo holds its location, which cannot be removed.").assertExists()
        compose.onNodeWithText("The location cannot be removed from this photo, if it holds one.").assertExists()
        // Both can be read whole, which they cannot side by side.
        for (label in listOf("Send it with its location", "Do not send")) {
            val size = compose.onAllNodesWithText(label).onFirst().fetchSemanticsNode().size
            assertTrue("$label $size", size.width > 3 * size.height)
        }
        compose.onAllNodesWithText("Send it with its location").onFirst().performClick()
        compose.onAllNodesWithText("Do not send").onFirst().performClick()
        assertEquals(listOf("send", "remove"), answers)
        shot("composer-location")
    }

    @Test fun composerWithAPhotoAndWithAnError() {
        val png = ByteArrayOutputStream().also { picture(320, 240).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        show(true) {
            Column {
                ComposerBar(
                    "Look at this", null, true, {}, {}, {},
                    waiting = listOf(PendingAttachment(UUID.randomUUID(), true, "hills.png", "image/png", png.size.toLong(), png)),
                )
                ComposerBar(
                    "", null, false, {}, {}, {},
                    waiting = listOf(PendingAttachment(
                        UUID.randomUUID(), false, "holiday.zip", "application/zip", 4_000_000, error = "That file is too large.",
                    )),
                )
            }
        }
        compose.onNodeWithText("That file is too large.").assertExists()
        compose.onAllNodesWithContentDescription("Remove attachment").assertCountEquals(2)
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("Photo to send").fetchSemanticsNodes().isNotEmpty() }
        shot("composer-dark")
    }

    @Test
    fun anAudioMessageHasItsPlayerInTheBubble() {
        var position by mutableStateOf(0L)
        var pressed = 0
        var restarted = 0
        compose.setContent {
            MaterialTheme {
                MessageBubble(
                    message("song.mp3", false, Attachment("song.mp3", "audio/mpeg", 2048, true)),
                    highlighted = false, sendAllowed = true, onRetry = {}, onRepair = {}, onJump = {}, onMenu = {},
                    audio = {
                        AudioControls(
                            playing = false, position = position, duration = 95_000, failed = false,
                            onPlayPause = { pressed++ }, onSeek = {}, onStartOver = { restarted++ },
                        )
                    },
                )
            }
        }
        compose.onNodeWithText("0:00 / 1:35").assertIsDisplayed()
        compose.onNodeWithText("Start over").assertDoesNotExist()
        compose.onNodeWithContentDescription("Position in audio").assertIsDisplayed()
        compose.onNodeWithContentDescription("Play").performClick()
        position = 42_000
        compose.onNodeWithText("0:42 / 1:35").assertIsDisplayed()
        compose.onNodeWithText("Start over").performClick()
        assertEquals(1 to 1, pressed to restarted)
    }
}
