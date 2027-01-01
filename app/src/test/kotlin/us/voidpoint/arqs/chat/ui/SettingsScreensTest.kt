package us.voidpoint.arqs.chat.ui

import android.content.ClipboardManager
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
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
    private val sam = ContactId(UUID(1, 1))
    private val chat = ConversationId(UUID(1, 2))
    private val trip = ConversationId(UUID(1, 3))
    private val person = MutableStateFlow(
        ContactView(sam, chat, "Samuel", "Sam", AvatarRef("sam"), print, Trust.Verified, Route.Active, "https://arqs.voidpoint.us", false, false, ownChoice = true),
    )
    private val teams = MutableStateFlow(listOf(group(GroupState.Active)))

    private fun member(name: String, contact: ContactId?, self: Boolean = false, requirement: GroupRequirement = GroupRequirement.Ready, sending: Boolean = false) =
        GroupMemberView(name.first().lowercase().repeat(64), contact, name, null, self, name == "Sam", GroupAnswer.Accepted, requirement, sending)

    private fun group(
        state: GroupState, localName: String? = null, canAccept: Boolean = false,
        members: List<GroupMemberView> = listOf(member("Me", null, true), member("Sam", sam), member("Kim", ContactId(UUID(1, 4)))),
    ) = GroupView(trip, localName ?: "Trip", localName, state, false, members, null, canAccept, false, 0, canSend = true, updatedAt = at)

    private val engine = object : ChatEngine by ScenarioEngine() {
        override val groups = teams
        override fun contact(id: ContactId) =
            person.map { if (id == it.id) Load.Data(it) else Load.Failed(ChatError(ErrorCode.Invalid, false, NextAction.None)) }
        override val installation = setup
        override val preferences = look
        override val diagnostics = state
        @Suppress("UNCHECKED_CAST")
        override suspend fun <T> submit(command: Command<T>): Admission<T> {
            commands += command
            if (command is Command.UpdatePreferences) look.value = command.preferences
            return Admission.Accepted(if (command is Command.ConfirmRemove) OperationId(UUID(0, 1)) else Unit) as Admission<T>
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
        is Screen.Chat -> ChatScreen(model, screen)
        is Screen.Contact -> ContactScreen(model, screen.id)
        is Screen.ChatSettings -> ChatSettingsScreen(model, screen.contact)
        is Screen.ChatConnection -> ChatConnectionScreen(model, screen.contact)
        is Screen.Group -> GroupScreen(model, screen)
        is Screen.GroupDetails -> GroupDetailsScreen(model, screen.id)
        is Screen.GroupSettings -> GroupSettingsScreen(model, screen.id)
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
        compose.onNodeWithText("Choose another picture").assertHasClickAction(); compose.onNodeWithText("Adjust picture").assertHasClickAction()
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

    private fun at(screen: Screen) { compose.waitForIdle(); assertEquals(screen, model.screen) }
    private fun back() = compose.onNodeWithContentDescription("Back").performClick()

    @Test fun theChatOpensItsSettingsAndTheContact() {
        val here = Screen.Chat(chat, sam)
        show(here)
        compose.onNodeWithContentDescription("Chat settings").assertHeightIsAtLeast(48.dp).performClick(); at(Screen.ChatSettings(sam))
        back(); at(here)
        compose.onNodeWithText("Sam").performClick(); at(Screen.Contact(sam))
        back(); at(here)
        // Every way out of a chat that cannot be written to leads to where it is solved.
        for ((contact, button, screen) in listOf(
            Triple(person.value.copy(blocked = true), "Unblock", Screen.Contact(sam)),
            Triple(person.value.copy(route = Route.Missing), "Fix link", Screen.FixLink(sam)),
            Triple(person.value.copy(trust = Trust.Revoked), "Details", Screen.ChatConnection(sam)),
        )) {
            person.value = contact
            compose.waitForIdle()
            compose.onNodeWithText(button).performClick(); at(screen)
            compose.runOnUiThread { model.back() }; at(here)
        }
    }

    @Test fun chatSettings() {
        show(Screen.ChatSettings(sam))
        see("Verified by you"); see("Linked"); see("Same as all chats")
        compose.onNodeWithText("Fix link").assertDoesNotExist()
        tap("Mute notifications"); assertEquals(Command.SetMute(sam, true), last())
        tap("Delete local history")
        assertEquals(1, commands.size)
        compose.onNodeWithText("Delete").performClick(); assertEquals(Command.ConfirmDelete(chat, null), last())
        tap("Automatic downloads"); at(Screen.Downloads(chat, false)); back()
        tap("Sam"); at(Screen.Contact(sam)); back()
        compose.onNode(hasText("Linked") and hasClickAction()).performScrollTo().performClick(); at(Screen.ChatConnection(sam)); back()
        state.value = state.value.copy(chatDownloads = mapOf(chat to DownloadLimits(0, DownloadLimits.NO_LIMIT)))
        see("Wi-Fi never · Mobile no limit")
        person.value = person.value.copy(route = Route.Unavailable)
        compose.onAllNodes(hasClickAction() and hasText("Fix link")).assertCountEquals(1)
        tap("Fix link"); at(Screen.FixLink(sam))
    }

    @Test fun connection() {
        show(Screen.ChatConnection(sam))
        see("Status: Linked"); see("Server: https://arqs.voidpoint.us")
        tap("Disconnect"); compose.onAllNodesWithText("Disconnect").onLast().performClick(); assertEquals(Command.Disconnect(sam), last())
        person.value = person.value.copy(route = Route.CleanupPending)
        tap("Retry server cleanup"); assertEquals(Command.RetryCleanup(sam), last())
        compose.onNodeWithText("Disconnect").assertDoesNotExist()
        tap("Fix link"); at(Screen.FixLink(sam)); compose.runOnUiThread { model.back() }
        person.value = person.value.copy(trust = Trust.Revoked)
        see("pair with them again with New contact")
        compose.onNodeWithText("Fix link").assertDoesNotExist()
    }

    @Test fun contact() {
        show(Screen.Contact(sam))
        see("Name they share: Samuel"); see("Trust: Verified by you"); see(print)
        tap("Copy fingerprint"); assertEquals(print, copied())
        compose.onNode(hasSetTextAction()).performScrollTo().performTextReplacement("Sammy")
        back(); compose.onNodeWithText("Keep editing").performClick()
        tap("Save nickname"); assertEquals(Command.SetNickname(sam, "Sammy"), last())
        tap("Clear nickname"); assertEquals(Command.SetNickname(sam, null), last())
        tap("Clear picture"); assertEquals(Command.SetContactAvatar(sam, null), last())
        compose.onNodeWithText("Change local picture").assertHasClickAction()
        tap("Block"); compose.onNodeWithText("You will also leave: Trip.", substring = true).assertExists()
        compose.onAllNodesWithText("Block").onLast().performClick(); assertEquals(Command.SetBlocked(sam, true), last())
        person.value = person.value.copy(blocked = true)
        tap("Unblock"); assertEquals(Command.SetBlocked(sam, false), last())
        tap("Remove contact"); tap2("Also delete local history"); compose.onNodeWithText("Remove and delete history").performClick()
        assertEquals(Command.ConfirmRemove(sam, true), last()); at(Screen.Conversations)
    }

    /** In a dialog, where nothing scrolls. */
    private fun tap2(text: String) = compose.onNode(hasText(text) and hasClickAction()).performClick()

    @Test fun groupPageAndSettings() {
        show(Screen.Group(trip))
        compose.onNodeWithContentDescription("Group settings").performClick(); at(Screen.GroupSettings(trip))
        see("3 people")
        tap("Mute notifications"); assertEquals(Command.SetGroupMute(trip, true), last())
        if (BuildConfig.GROUP_FILES) { see("Same as all groups"); tap("Automatic downloads"); at(Screen.Downloads(trip, true)); back() }
        tap("Delete local history"); compose.onNodeWithText("Delete").performClick(); assertEquals(Command.ConfirmDelete(trip, null), last())
        compose.onNodeWithText("Delete group").assertDoesNotExist()
        tap("Trip"); at(Screen.GroupDetails(trip))
        compose.onNodeWithContentDescription("Group settings").assertDoesNotExist()
        tap("Sam · creator"); at(Screen.Contact(sam)); back()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextReplacement("Hike")
        tap("Save name"); assertEquals(Command.RenameGroup(trip, "Hike"), last())
        teams.value = listOf(group(GroupState.Active, localName = "Hike"))
        tap("Use the original name"); assertEquals(Command.RenameGroup(trip, null), last())
        tap("New group with these people"); compose.waitForIdle(); assertTrue(model.screen is Screen.NewGroup); compose.runOnUiThread { model.back() }
        tap("Leave group"); compose.onNodeWithText("Leave").performClick(); assertEquals(Command.LeaveGroup(trip), last())
        teams.value = listOf(group(GroupState.Left))
        compose.onNodeWithText("Leave group").assertDoesNotExist()
        back(); tap("Delete group"); compose.onNodeWithText("Delete").performClick(); assertEquals(Command.DeleteGroup(trip), last())
        at(Screen.Conversations)
    }

    @Test fun aGroupBeingSetUp() {
        val people = listOf(
            member("Me", null, true), member("Sam", sam, sending = true), member("Kim", null, requirement = GroupRequirement.NotPaired),
        )
        teams.value = listOf(group(GroupState.Waiting, members = people))
        show(Screen.Group(trip))
        tap("Send again"); assertEquals(Command.RetryGroup(trip), last())
        tap("Cancel this group"); compose.onNodeWithText("Cancel group").performClick(); assertEquals(Command.CancelGroup(trip), last())
        see("Fingerprint: " + "k".repeat(64)); tap("Pair with them"); at(Screen.NewChat); compose.runOnUiThread { model.back() }
        compose.onNodeWithContentDescription("Group settings").performClick()
        tap("Mute notifications"); assertEquals(Command.SetGroupMute(trip, true), last())
        back()
        teams.value = listOf(group(GroupState.Invited, canAccept = true))
        tap("Accept"); assertEquals(Command.AcceptGroup(trip), last())
        tap("Decline"); compose.onAllNodesWithText("Decline").onLast().performClick(); assertEquals(Command.DeclineGroup(trip), last())
        teams.value = listOf(group(GroupState.Expired))
        see("Invitation expired")
        tap("Delete group"); compose.onNodeWithText("Delete").performClick(); assertEquals(Command.DeleteGroup(trip), last())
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
            listOf(Screen.Settings, Screen.Downloads(null, true), Screen.Downloads(null, false), Screen.Downloads(id, true), Screen.Downloads(id, false),
                Screen.ChatSettings(sam), Screen.ChatConnection(sam), Screen.GroupSettings(trip))
        for (screen in screens) assertEquals(screen, decode(encode(screen)))
        assertEquals(Screen.Settings, decode("settings/SomethingLater"))
        assertNull(decode("downloads"))
    }

    @Test fun paragraphsLoseOnlyTheirFixedBreaks() {
        assertEquals(listOf("One two", "List\na\nb"), paragraphs("One\ntwo\n\n----------\n\n----------\nList\n  a\n  b\n"))
    }

    /** In the app's own frame: Back, then what a rotation or the end of the process leaves. */
    @Test fun backAndRotationReturnToTheSamePlace() {
        val restored = StateRestorationTester(compose)
        restored.setContent { ChatApp(model) }
        compose.runOnUiThread { model.navigate(Screen.Settings) }
        for (row in listOf("About", "Diagnostics")) {
            tap(row); compose.waitForIdle(); back(); at(Screen.Settings)
            compose.onNode(hasText(row) and hasClickAction()).assertIsDisplayed()
        }
        restored.emulateSavedInstanceStateRestore()
        compose.onNode(hasText("About") and hasClickAction()).assertIsDisplayed()
        // The contact loads anew each time.
        compose.runOnUiThread { model.navigate(Screen.ChatSettings(sam)) }
        tap("Sam"); at(Screen.Contact(sam))
        compose.onNode(hasSetTextAction()).performScrollTo().performTextReplacement("Sammy")
        tap("Remove contact"); compose.onNodeWithText("Cancel").performClick()
        restored.emulateSavedInstanceStateRestore()
        compose.onNode(hasText("Remove contact") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("Sammy").assertExists()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("Discard what you typed?").assertExists()
        restored.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Discard").performClick(); at(Screen.ChatSettings(sam))
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }; at(Screen.Settings)
    }

    private val pages = listOf(
        Screen.Settings, Screen.Downloads(null, false), Screen.Downloads(chat, false), Screen.ChatSettings(sam), Screen.ChatConnection(sam),
        Screen.Contact(sam), Screen.GroupDetails(trip), Screen.GroupSettings(trip), Screen.Chat(chat, sam), Screen.Group(trip),
    ) + Section.entries.map(Screen::SettingsOf)

    /**
     * Every page can be drawn and scrolled to its end, what can be tapped is large enough, and rows are never wider
     * than is comfortable to read. Pictures only when asked for.
     */
    private fun everyPage(size: String, themes: List<Int?>, fonts: List<Float>) {
        val folder = System.getenv("ARQS_PICTURES")?.let { File(it).apply { mkdirs() } }
        val density = compose.activity.resources.displayMetrics.density
        val wrong = mutableSetOf<String>()
        show()
        for (theme in themes) for (dark in listOf(true, false)) for (large in fonts) for (screen in pages) {
            compose.runOnUiThread {
                look.value = look.value.copy(appearance = if (dark) Appearance.Dark else Appearance.Light, accent = theme)
                font = large
                model.home(); model.navigate(screen)
            }
            compose.waitForIdle()
            val view = compose.activity.window.decorView
            if (folder != null && theme == DEFAULT_THEME) {
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                compose.runOnUiThread { view.draw(android.graphics.Canvas(bitmap)) }
                File(folder, "$size-${if (dark) "dark" else "light"}-$large-${encode(screen).replace('/', '-')}.png").outputStream()
                    .use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            if (screen is Screen.Chat || screen is Screen.Group) continue
            repeat(2) {
                for (node in compose.onAllNodes(hasClickAction()).fetchSemanticsNodes()) {
                    val name = node.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text ?: node.config.getOrNull(SemanticsProperties.ContentDescription)
                    // Half of a row can be below the screen; its own size still counts.
                    val height = maxOf(node.size.height.toFloat(), node.touchBoundsInRoot.height) / density
                    if (height < 47.5f && node.touchBoundsInRoot.height > 0) wrong += "$size $large ${encode(screen)}: $name is $height dp high"
                    if (node.size.width / density > 640) wrong += "$size $large ${encode(screen)}: $name is ${node.size.width / density} dp wide"
                }
                compose.onAllNodes(hasScrollAction()).onFirst().performTouchInput { swipeUp(durationMillis = 50) }
                compose.waitForIdle()
            }
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    @Test @Config(qualifiers = "w320dp-h480dp-xhdpi") fun onASmallPhone() = everyPage("small", listOf(DEFAULT_THEME), listOf(1f, 2f))
    @Test @Config(qualifiers = "w800dp-h1280dp-hdpi") fun onATabletUpright() = everyPage("tablet", listOf(DEFAULT_THEME), listOf(1f))
    @Test @Config(qualifiers = "w1280dp-h800dp-land-hdpi") fun onATabletOnItsSide() = everyPage("side", listOf(DEFAULT_THEME), listOf(1f, 2f))
    @Test fun inEveryTheme() = everyPage("phone", themeChoices().map { it.second }, listOf(1f))

    @Test fun preparedPicturesAreFreedInOneTap() {
        var bytes by androidx.compose.runtime.mutableStateOf(1_300_000_000L)
        compose.setContent { androidx.compose.material3.MaterialTheme { PreparedPictures(bytes) { bytes = 0 } } }
        compose.onNodeWithText("Free up 1.2 GB").performClick()
        compose.onNodeWithText("None").assertExists()
        compose.onNodeWithText("Free up 1.2 GB").assertDoesNotExist()
    }
}
