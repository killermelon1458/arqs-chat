package us.voidpoint.arqs.chat.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
class PictureEditorTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val commands = mutableListOf<Command<*>>()
    private val setup = MutableStateFlow(
        Installation(IdentityStatus.Available, EnrollmentStatus.Active, "Alex", "a".repeat(64), AvatarRef("own"), "https://arqs.voidpoint.us"),
    )
    private val sam = ContactId(UUID(1, 1))
    private val person = MutableStateFlow(
        ContactView(sam, ConversationId(UUID(1, 2)), "Samuel", "Sam", AvatarRef("sam"), "b".repeat(64), Trust.Verified, Route.Active, null, false, false, ownChoice = true),
    )
    private var source: AvatarSource? = null
    private var answer: Admission<Unit> = Admission.Accepted(Unit)

    private val engine = object : ChatEngine by ScenarioEngine() {
        override val installation = setup
        override fun contact(id: ContactId) = person.map { Load.Data(it) }
        override suspend fun avatarSource(ref: AvatarRef) = source
        @Suppress("UNCHECKED_CAST")
        override suspend fun <T> submit(command: Command<T>): Admission<T> {
            commands += command
            return (if (command is Command.Initialize || command is Command.SetServer) Admission.Accepted(OperationId(UUID(0, 1))) else answer) as Admission<T>
        }
    }
    private var saved = SavedStateHandle()
    private var model by mutableStateOf(AppViewModel(engine, saved))
    private var font by mutableFloatStateOf(1f)
    private var look by mutableStateOf(Appearance.Dark)
    private var theme by mutableStateOf<Int?>(DEFAULT_THEME)
    private var page by mutableStateOf<@Composable () -> Unit>({})

    /** Red to the left, green to the right. */
    private fun picture(width: Int = 1200, height: Int = 800) = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
        Canvas(it).drawColor(Color.GREEN)
        Canvas(it).drawRect(0f, 0f, width / 2f, height.toFloat(), Paint().apply { color = Color.RED })
    }.let { made -> ByteArrayOutputStream().also { made.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray() }

    private fun uri(bytes: ByteArray) = Uri.fromFile(File.createTempFile("pick", ".jpg").apply { writeBytes(bytes) })

    @Composable private fun Shown() {
        val density = LocalDensity.current.density
        CompositionLocalProvider(LocalDensity provides Density(density, font)) { ChatTheme(look, theme) { Surface { key(model) { page() } } } }
    }

    private fun show(content: @Composable () -> Unit) { page = content; compose.setContent { Shown() } }
    private fun ready() {
        compose.waitUntil(10_000) { org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); model.pictures.busy == null }
        compose.waitForIdle()
    }
    private fun editing() = compose.waitUntil(10_000) { compose.onAllNodesWithTag("sample").fetchSemanticsNodes().isNotEmpty() }
    private fun press(label: String) = compose.onNodeWithContentDescription(label).performScrollTo().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
    private fun tap(text: String) = compose.onNode(hasText(text) and hasClickAction()).performClick()
    private fun folder() = File(compose.activity.cacheDir, "pictures").list().orEmpty().toList()
    private fun average(bytes: ByteArray) = BitmapFactory.decodeByteArray(bytes, 0, bytes.size).let { it.getPixel(it.width / 2, it.height / 2) }

    private fun openOwn() {
        source = AvatarSource(picture(), PicturePart(.6f, .5f, 1.5f))
        show { SettingsSection(model, Section.Profile) }
        compose.onNode(hasText("Adjust picture")).performScrollTo().performClick()
        ready(); editing()
    }

    @Test fun adjustingOpensWhereItWasLeftAndSavesTheNewPart() {
        openOwn()
        assertEquals(PicturePart(.6f, .5f, 1.5f), model.pictures.open!!.part)
        repeat(12) { if (compose.onNodeWithContentDescription("Move picture right").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Disabled) == null) press("Move picture right") }
        compose.onNodeWithContentDescription("Move picture right").assertIsNotEnabled()
        tap("Use"); ready()
        val command = commands.last() as Command.SetOwnAvatar
        assertTrue(command.adjusted)
        assertEquals(1.5f, command.avatar!!.part!!.zoom, 0f)
        assertEquals(800 / 1.5f / 2 / 1200, command.avatar!!.part!!.x, 1e-3f)
        assertTrue("the left is red", Color.red(average(command.avatar!!.copyBytes())) > 200)
        assertArrayEquals("not compressed again", source!!.picture, command.avatar!!.copyWhole())
        assertEquals("Picture saved.", model.message)
        compose.onNodeWithText("Save name").assertExists()
        compose.waitForIdle(); assertEquals(emptyList<String>(), folder())
    }

    @Test fun fingersMoveAndZoom() {
        openOwn()
        val before = model.pictures.open!!.part
        compose.onNodeWithTag("frame").performTouchInput { swipe(center, center + Offset(80f, 0f), 200) }
        compose.waitForIdle()
        val moved = model.pictures.open!!.part
        assertTrue("$moved", moved.x < before.x); assertEquals(before.zoom, moved.zoom, 0f)
        compose.onNodeWithTag("frame").performTouchInput {
            pinch(center - Offset(40f, 0f), center - Offset(120f, 0f), center + Offset(40f, 0f), center + Offset(120f, 0f))
        }
        compose.waitForIdle()
        model.pictures.open!!.part.let { assertTrue("$it", it.zoom > 2f) }
    }

    @Test fun theSliderAndTheSpokenWords() {
        openOwn()
        val slider = compose.onNode(hasContentDescription("Zoom") and hasProgressBarRangeInfoPart())
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(3f) }
        compose.waitForIdle()
        assertEquals(3f, model.pictures.open!!.part.zoom, 1e-3f)
        slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "3.0 times"))
        val frame = compose.onNodeWithTag("frame").fetchSemanticsNode().config
        assertTrue(frame[SemanticsProperties.ContentDescription].single().startsWith("Your picture in a round frame"))
        assertEquals("Zoom 3.0. The frame is 60 percent from the left and 50 percent from the top.", frame[SemanticsProperties.StateDescription])
    }

    private fun hasProgressBarRangeInfoPart() = SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)

    @Test fun cancelBackAndNoChangeSendNothing() {
        openOwn(); press("Move picture left"); tap("Cancel"); compose.waitForIdle()
        assertNull(model.pictures.open)
        for (end in listOf<() -> Unit>({ compose.onNodeWithContentDescription("Back").performClick() }, { compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() } }, { tap("Use") })) {
            compose.onNode(hasText("Adjust picture")).performScrollTo().performClick(); ready(); editing()
            end(); ready()
            assertNull(model.pictures.open)
            compose.onNodeWithText("Save name").assertExists()
        }
        assertEquals(emptyList<Command<*>>(), commands)
        assertEquals(emptyList<String>(), folder())
    }

    @Test fun aRefusedPictureStaysInTheEditor() {
        openOwn(); press("Move picture left")
        answer = Admission.Rejected(ChatError(ErrorCode.Oversize, false, NextAction.None))
        tap("Use"); ready()
        assertNotNull(model.message); assertNotNull(model.pictures.open)
        compose.onNodeWithTag("sample").assertExists()
    }

    @Test fun aPictureOfAnOlderVersionStartsInTheMiddle() {
        source = AvatarSource(picture(3000, 2000), null)
        show { SettingsSection(model, Section.Profile) }
        compose.onNode(hasText("Adjust picture")).performScrollTo().performClick(); ready(); editing()
        assertEquals(PicturePart.Middle, model.pictures.open!!.part)
        press("Move picture left"); tap("Use"); ready()
        val whole = (commands.last() as Command.SetOwnAvatar).avatar!!.copyWhole()!!
        assertEquals(2048, BitmapFactory.decodeByteArray(whole, 0, whole.size).width)
    }

    @Test fun aNewPictureOfAContactIsForThatContactOnly() {
        show { ContactScreen(model, sam) }
        compose.runOnUiThread { model.pictures.pick(compose.activity, uri(picture()), sam.value.toString()) }
        ready(); editing()
        compose.onNodeWithText("Sam").assertExists()
        tap("Use"); ready()
        val command = commands.single() as Command.SetContactAvatar
        assertEquals(sam, command.contact)
        assertEquals(PicturePart.Middle, command.avatar!!.part)
    }

    @Test fun onlyAPictureSetHereCanBeAdjustedOrCleared() {
        person.value = person.value.copy(ownChoice = false)
        show { ContactScreen(model, sam) }
        compose.onNodeWithText("Set local picture").assertExists()
        compose.onNodeWithText("Adjust picture").assertDoesNotExist(); compose.onNodeWithText("Clear picture").assertDoesNotExist()
        person.value = person.value.copy(ownChoice = true)
        compose.waitForIdle()
        compose.onNodeWithText("Change local picture").assertExists(); compose.onNodeWithText("Clear picture").assertExists()
    }

    @Test fun rotationAndTheEndOfTheAppKeepThePlaceAndWhatWasTyped() {
        source = AvatarSource(picture(), PicturePart(.6f, .5f, 1.5f))
        val restored = StateRestorationTester(compose)
        page = { SettingsSection(model, Section.Profile) }
        restored.setContent { Shown() }
        compose.onNode(hasSetTextAction()).performTextReplacement("Robin")
        compose.onNode(hasText("Adjust picture")).performScrollTo().performClick(); ready(); editing()
        press("Move picture down"); press("Move picture left")
        val part = model.pictures.open!!.part
        restored.emulateSavedInstanceStateRestore(); editing()
        assertEquals(part, model.pictures.open!!.part)
        // The process is gone; only what was saved comes back.
        compose.runOnUiThread { model = AppViewModel(engine, SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })) }
        compose.runOnUiThread { model.pictures.tidy(compose.activity) }
        compose.waitForIdle(); editing()
        assertEquals(part, model.pictures.open!!.part)
        tap("Cancel"); compose.waitForIdle()
        assertEquals(emptyList<Command<*>>(), commands)
    }

    @Test fun setupKeepsThePictureUntilTheNameIsConfirmed() {
        val fresh = Installation(IdentityStatus.entries.first { it != IdentityStatus.Available && it != IdentityStatus.Lost }, EnrollmentStatus.entries.first { it != EnrollmentStatus.Active && it != EnrollmentStatus.Pending }, null, null, null, null)
        show { OnboardingScreen(model, fresh) }
        compose.onAllNodes(hasSetTextAction()).onFirst().performScrollTo().performTextReplacement("Robin")
        compose.runOnUiThread { model.pictures.pick(compose.activity, uri(picture()), PictureDraft.SETUP) }
        ready(); editing()
        compose.onNodeWithText("Robin").assertExists()
        repeat(3) { press("Move picture right") }
        tap("Use"); ready()
        assertEquals(emptyList<Command<*>>(), commands)
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("Your chosen picture").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, folder().size)
        val part = model.pictures.chosen!!.part
        // Another one is opened and given up: the first stays.
        compose.runOnUiThread { model.pictures.pick(compose.activity, uri(picture(50, 50)), PictureDraft.SETUP) }
        ready(); editing(); tap("Cancel"); ready()
        assertEquals(part, model.pictures.chosen!!.part); assertEquals(1, folder().size)
        compose.onNode(hasText("Robin") and hasSetTextAction()).assertExists()
        compose.onNode(hasText("Confirm setup") and hasClickAction()).performScrollTo().performClick()
        compose.waitUntil(5_000) { org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); commands.any { it is Command.SetOwnAvatar } && model.pictures.chosen == null }
        val sent = commands.filterIsInstance<Command.SetOwnAvatar>().single()
        assertEquals(part, sent.avatar!!.part); assertFalse(sent.adjusted)
        assertTrue(Color.red(average(sent.avatar!!.copyBytes())) > 200)
    }

    @Test fun whatCannotBeOpenedIsSaidAndThePageStays() {
        show { SettingsSection(model, Section.Profile) }
        compose.runOnUiThread { model.pictures.pick(compose.activity, uri(byteArrayOf(1, 2, 3)), PictureDraft.OWN) }
        ready()
        assertEquals("That picture format is not supported.", model.message)
        assertNull(model.pictures.open); assertEquals(emptyList<String>(), folder())
        compose.onNodeWithText("Save name").assertExists()
    }

    private fun looks(size: String, themes: List<Int?> = listOf(DEFAULT_THEME)) {
        val out = System.getenv("ARQS_PICTURES")?.let { File(it).apply { mkdirs() } }
        openOwn()
        val density = compose.activity.resources.displayMetrics.density
        for (chosen in themes) for (kind in listOf(Appearance.Dark, Appearance.Light)) for (large in listOf(1f, 2f)) {
            compose.runOnUiThread { look = kind; font = large; theme = chosen }
            compose.waitForIdle()
            // Always there without scrolling, and the picture has room.
            compose.onNodeWithText("Use").assertIsDisplayed(); compose.onNodeWithText("Cancel").assertIsDisplayed()
            compose.onNodeWithTag("frame").fetchSemanticsNode().size.let { assertTrue("$size $large $it", minOf(it.width, it.height) / density >= 100) }
            for (label in listOf("left", "right", "up", "down")) compose.onNodeWithContentDescription("Move picture $label").performScrollTo().assertIsDisplayed()
            val view = compose.activity.window.decorView
            if (out != null && chosen == DEFAULT_THEME) Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).let { bitmap ->
                compose.runOnUiThread { view.draw(Canvas(bitmap)) }
                File(out, "editor-$size-$kind-$large.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        }
    }

    @Test fun everyTheme() = looks("phone", themeChoices().map { it.second })
    @Test @Config(qualifiers = "w320dp-h480dp-xhdpi") fun aSmallPhone() = looks("small")
    @Test @Config(qualifiers = "w640dp-h320dp-land-xhdpi") fun aPhoneOnItsSide() = looks("phoneside")
    @Test @Config(qualifiers = "w800dp-h1280dp-hdpi") fun aTablet() = looks("tablet")
    @Test @Config(qualifiers = "w1280dp-h800dp-land-hdpi") fun aTabletOnItsSide() = looks("side")
}
