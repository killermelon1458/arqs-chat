package us.voidpoint.arqs.chat.ui

import android.content.ClipboardManager
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import us.voidpoint.arqs.chat.BuildConfig
import us.voidpoint.arqs.chat.InstantDelivery
import us.voidpoint.arqs.chat.Playback
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.*

/** Every control of the settings at its place, against an engine that only notes what it is told. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
class SettingsScreensTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val at = Instant.parse("2026-12-31T18:00:00Z")
    private val print = "0123456789abcdef".repeat(4)
    private val commands = mutableListOf<Command<*>>()
    private val setup = MutableStateFlow(
        Installation(IdentityStatus.Available, EnrollmentStatus.Active, "Alex", print, AvatarRef("own"), "https://arqs.voidpoint.us"),
    )
    private val look = MutableStateFlow(Preferences(Appearance.Dark, DEFAULT_THEME, true, true))
    private val state = MutableStateFlow(Diagnostics(EnrollmentStatus.Active, null, null))
    private val engine = object : ChatEngine by ScenarioEngine() {
        override val installation = setup
        override val preferences = look
        override val diagnostics = state
        @Suppress("UNCHECKED_CAST")
        override suspend fun <T> submit(command: Command<T>): Admission<T> {
            commands += command
            if (command is Command.UpdatePreferences) look.value = command.preferences
            return Admission.Accepted(Unit) as Admission<T>
        }
    }
    private val model = AppViewModel(engine)
    private var font by mutableFloatStateOf(1f)

    private fun show(screen: Screen = Screen.Settings) {
        model.navigate(screen)
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, font)) {
                ChatTheme(look.collectAsState().value.appearance, look.collectAsState().value.accent) {
                    Surface { key(model.screen) { Current() } }
                }
            }
        }
    }

    @Composable private fun Current() = when (val screen = model.screen) {
        Screen.Settings -> SettingsScreen(model)
        is Screen.SettingsOf -> SettingsSection(model, screen.section)
        is Screen.Downloads -> DownloadsScreen(model, screen)
        else -> Text("elsewhere")
    }

    private fun tap(text: String) = compose.onNode(hasText(text) and hasClickAction()).performScrollTo().performClick()
    private fun see(text: String) = compose.onNode(hasText(text, substring = true)).performScrollTo().assertIsDisplayed()
    private fun last() = compose.waitForIdle().let { commands.last() }
    private fun copied() = compose.activity.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text.toString()

    @Test fun theFirstPageHasOnlyRowsAndEachOpensItsPage() {
        show()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        compose.onAllNodes(isToggleable()).assertCountEquals(0)
        see("Dark · Forest"); see("Names and messages shown"); see("Read receipts on"); see("Wi-Fi 1 GB · Mobile 25 MB")
        see("arqs.voidpoint.us · Connected"); see("No problems"); see("Version ${BuildConfig.VERSION_NAME}"); see("Not checked yet")
        val pages = mapOf(
            "Alex" to Section.Profile, "Appearance" to Section.Appearance, "Notifications" to Section.Notifications,
            "Privacy" to Section.Privacy, "Files and playback" to Section.Files, "Server and connection" to Section.Server,
            "Updates" to Section.Updates, "Diagnostics" to Section.Diagnostics, "About" to Section.About,
        )
        for ((row, section) in pages) {
            compose.onNode(hasText(row) and hasClickAction()).performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
            compose.waitForIdle()
            assertEquals(Screen.SettingsOf(section), model.screen)
            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitForIdle()
            assertEquals(Screen.Settings, model.screen)
        }
    }

    @Test fun whatNeedsTheUserStandsAtTheTop() {
        setup.value = setup.value.copy(serverKeyLost = true)
        state.value = state.value.copy(lostMessages = 2, held = listOf(HeldContact(ContactId(UUID(0, 1)), "Sam", print, true, false)))
        show()
        see("Read receipts on · 1 blocked"); see("Key lost"); see("1 problem")
        compose.onNodeWithText("Received data was lost").assertExists()
        tap("The saved server key is lost")
        compose.waitForIdle()
        assertEquals(Screen.SettingsOf(Section.Server), model.screen)
    }

    @Test fun profile() {
        setup.value = setup.value.copy(avatarAwaitingConsent = true)
        show(Screen.SettingsOf(Section.Profile))
        compose.onNodeWithText("Save name").performScrollTo().assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("Robin")
        tap("Save name"); assertEquals(Command.SetOwnName("Robin"), last())
        tap("Remove picture"); assertEquals(Command.SetOwnAvatar(null), last())
        tap("Share picture with contacts"); compose.onNodeWithText("Share").performClick(); assertEquals(Command.ShareAvatar, last())
        compose.onNodeWithText("Choose picture").assertHasClickAction()
        see(print); tap("Copy fingerprint"); assertEquals(print, copied())
    }

    @Test fun unsavedTextIsNotDroppedWithoutAWord() {
        show(Screen.SettingsOf(Section.Profile))
        compose.onNode(hasSetTextAction()).performTextReplacement("Robin")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Keep editing").performClick()
        compose.onNodeWithText("Robin").assertExists()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("Discard").performClick()
        compose.waitForIdle()
        assertNotEquals(Screen.SettingsOf(Section.Profile), model.screen)
        assertTrue(commands.isEmpty())
    }

    @Test fun appearance() {
        show(Screen.SettingsOf(Section.Appearance))
        for (choice in Appearance.entries) { tap(choice.name); compose.waitForIdle(); assertEquals(choice, look.value.appearance) }
        for ((label, saved) in themeChoices()) { tap(label); compose.waitForIdle(); assertEquals(saved, look.value.accent) }
    }

    @Test fun notificationsAndPrivacy() {
        state.value = state.value.copy(held = listOf(
            HeldContact(ContactId(UUID(0, 1)), "Sam", print, true, false), HeldContact(ContactId(UUID(0, 2)), "Kim", print, false, true),
        ))
        show(Screen.SettingsOf(Section.Notifications))
        tap("Show sender and message in notifications"); compose.waitForIdle(); assertFalse(look.value.notificationPreviews)
        val before = InstantDelivery.enabled(compose.activity)
        tap("Instant delivery"); compose.waitForIdle(); assertEquals(!before, InstantDelivery.enabled(compose.activity))
        compose.onNodeWithText("Notification settings").assertExists()
        compose.runOnUiThread { model.replace(Screen.SettingsOf(Section.Privacy)) }
        tap("Send read receipts"); compose.waitForIdle(); assertFalse(look.value.sendReadReceipts)
        tap("Unblock"); assertEquals(Command.SetBlocked(ContactId(UUID(0, 1)), false), last())
        tap("Retry cleanup"); assertEquals(Command.RetryCleanup(ContactId(UUID(0, 2))), last())
    }

    @Test fun downloadsAndPlayback() {
        show(Screen.SettingsOf(Section.Files))
        val playback = Playback.of(compose.activity)
        val before = playback.background
        tap("Keep playing in the background"); compose.waitForIdle(); assertEquals(!before, playback.background)
        if (BuildConfig.GROUP_FILES) compose.onNodeWithText("In groups").assertExists()
        tap("In chats"); compose.waitForIdle()
        assertEquals(Screen.Downloads(null, false), model.screen)
        fun set(wifi: Long = DownloadLimits.DEFAULT_WIFI, mobile: Long = DownloadLimits.DEFAULT_MOBILE) =
            assertEquals(Command.SetDownloadLimits(null, DownloadLimits(wifi, mobile), groups = false), last())
        tap("Never"); set(wifi = DownloadLimits.NEVER)
        tap("Don't download files"); set(mobile = DownloadLimits.NEVER)
        compose.onAllNodesWithText("No limit")[1].performScrollTo().performClick(); set(mobile = DownloadLimits.NO_LIMIT)
        compose.onAllNodes(hasSetTextAction())[0].performScrollTo().performTextReplacement("3"); set(wifi = 3L shl 30)
        // Not a size: nothing is saved, and leaving says so.
        val count = commands.size
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("")
        see("Enter a size")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Discard").assertExists()
        assertEquals(count, commands.size)
    }

    @Test fun oneChatFollowsAllChatsOrHasItsOwn() {
        val id = ConversationId(UUID(0, 9))
        show(Screen.Downloads(id, false))
        compose.onNodeWithText("Never").assertDoesNotExist()
        tap("Choose for this chat"); assertEquals(Command.SetDownloadLimits(id, DownloadLimits()), last())
        state.value = state.value.copy(chatDownloads = mapOf(id to DownloadLimits()))
        tap("Never"); assertEquals(Command.SetDownloadLimits(id, DownloadLimits(wifi = 0)), last())
        tap("Same as all chats"); assertEquals(Command.SetDownloadLimits(id, null), last())
    }

    @Test fun serverAndLimits() {
        setup.value = setup.value.copy(enrollment = EnrollmentStatus.Uncertain, serverKeyLost = true)
        show(Screen.SettingsOf(Section.Server))
        see("Status: Unconfirmed")
        tap("Connect again"); assertEquals(Command.ConnectAgain, last())
        tap("Retry enrollment"); assertEquals(Command.RetryEnrollment, last())
        compose.onNodeWithText("Test connection").assertExists()
        compose.onNodeWithText("Change server").performScrollTo().assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("https://example.org")
        tap("Change server"); compose.onNodeWithText("Change").performClick()
        assertEquals(Command.ConfirmServerSwitch("https://example.org"), last())
        tap("Advanced limits"); compose.waitForIdle()
        assertEquals(Screen.SettingsOf(Section.Limits), model.screen)
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("512")
        compose.onAllNodes(hasSetTextAction())[1].performTextReplacement("5")
        compose.onNodeWithText("Save limits").performScrollTo().assertIsNotEnabled()
        compose.onAllNodes(hasSetTextAction())[1].performScrollTo().performTextReplacement("600")
        tap("Save limits"); assertEquals(Command.SetLimits(512, 600), last())
        state.value = state.value.copy(limits = LimitSettings(512, 600, 512))
        see("The server refused packets of 512 KiB")
        tap("Reset to default"); assertEquals(Command.SetLimits(null, null), last())
    }

    @Test fun diagnosticsKeepsEverything() {
        val problem = DeliveryProblem("Sending", "no answer", at)
        state.value = state.value.copy(
            lostMessages = 2, lossMark = 7, waitingMessages = 3, linksLeftBehind = 1, setAsidePairings = 4, problem = problem, lastProblem = problem,
            error = ChatError(ErrorCode.Oversize, true, NextAction.None), connection = ConnectionProblem.entries.first(), connectionDetails = "IOException",
            unreadablePairings = listOf(UnreadablePairing("r", true, true)), lastSentAt = at,
        )
        show(Screen.SettingsOf(Section.Diagnostics))
        for (text in listOf(
            "Server connection: Enrolled", connectionText(ConnectionProblem.entries.first()), "Last successful send: " + timeText(at),
            "Last successful receive: ", "Last error: ", "(Oversize)", "waiting for a pairing to finish: 3", "may remain (1)", "set aside: 4",
            "because its key is lost", "A reachable server does not mean",
        )) compose.onAllNodes(hasText(text, substring = true)).onFirst().performScrollTo().assertIsDisplayed()
        tap("Copy connection details"); assertTrue(copied().endsWith("IOException"))
        tap("Copy diagnostics"); assertTrue(copied().startsWith("ARQS Chat"))
        tap("Dismiss loss record"); assertEquals(Command.AcknowledgeLostMessages(7), last())
    }

    @Test fun aboutShowsTheVersionAndTheLicenses() {
        show(Screen.SettingsOf(Section.About))
        see("ARQS Chat version ${BuildConfig.VERSION_NAME}"); see("Commit ${BuildConfig.COMMIT}")
        compose.onNodeWithText("Source code").assertHasClickAction()
        tap("License")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("GNU GENERAL PUBLIC LICENSE", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnUiThread { model.replace(Screen.SettingsOf(Section.Notices)) }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("THIRD-PARTY NOTICES", substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun placesSurviveAndUnknownOnesDoNotCrash() {
        val id = ConversationId(UUID(0, 9))
        val screens = Section.entries.map(Screen::SettingsOf) +
            listOf(Screen.Settings, Screen.Downloads(null, true), Screen.Downloads(null, false), Screen.Downloads(id, true), Screen.Downloads(id, false))
        for (screen in screens) assertEquals(screen, decode(encode(screen)))
        assertEquals(Screen.Settings, decode("settings/SomethingLater"))
        assertNull(decode("downloads"))
    }

    @Test fun paragraphsLoseOnlyTheirFixedBreaks() {
        assertEquals(listOf("One two", "List\na\nb"), paragraphs("One\ntwo\n\n----------\n\n----------\nList\n  a\n  b\n"))
    }

    /** Large text, narrow: every page can be drawn and scrolled to its end. Pictures only when asked for. */
    @Test fun everyPageFitsAndCanBeDrawn() {
        val folder = System.getenv("ARQS_PICTURES")?.let { File(it).apply { mkdirs() } }
        show()
        for (dark in listOf(true, false)) for (large in listOf(1f, 2f)) for (screen in listOf(Screen.Settings, Screen.Downloads(null, false)) + Section.entries.map(Screen::SettingsOf)) {
            compose.runOnUiThread {
                look.value = look.value.copy(appearance = if (dark) Appearance.Dark else Appearance.Light)
                font = large
                model.home(); model.navigate(screen)
            }
            compose.waitForIdle()
            val view = compose.activity.window.decorView
            if (folder != null) {
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                compose.runOnUiThread { view.draw(android.graphics.Canvas(bitmap)) }
                File(folder, "${if (dark) "dark" else "light"}-$large-${encode(screen).replace('/', '-')}.png").outputStream()
                    .use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            compose.onAllNodes(hasScrollAction()).onFirst().performTouchInput { swipeUp(durationMillis = 50) }
            compose.waitForIdle()
        }
    }
}
