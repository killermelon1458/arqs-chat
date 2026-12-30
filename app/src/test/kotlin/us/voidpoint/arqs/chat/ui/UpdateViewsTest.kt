package us.voidpoint.arqs.chat.ui

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.updates.AppVersion
import us.voidpoint.arqs.chat.updates.Release
import us.voidpoint.arqs.chat.updates.UpdateKind
import us.voidpoint.arqs.chat.updates.UpdateProblem
import us.voidpoint.arqs.chat.updates.UpdateState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h900dp-xhdpi")
class UpdateViewsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val installed = AppVersion(1, 0, 0)
    private var state by mutableStateOf(UpdateState(installed))
    private val done = mutableListOf<String>()
    private fun release(minor: Int, vararg kinds: UpdateKind) = Release(AppVersion(1, minor, 0), kinds.toSet())

    private fun settings() = compose.setContent {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            UpdateSettings(
                state, { done += "check" }, { done += "update ${it.version}" }, { done += "automatic $it" },
                { kind, on -> done += "$kind $on" },
            )
        }
    }

    @Test fun settingsSayWhatIsKnown() {
        settings()
        compose.onNodeWithText("Not checked yet.").assertIsDisplayed()
        compose.onNodeWithText("Check for updates").performClick()
        state = state.copy(checking = true)
        compose.onNodeWithText("Check for updates").assertIsNotEnabled()
        state = state.copy(checking = false, checkedAtMs = 1_800_000_000_000)
        compose.onNodeWithText("No release has been published yet.").assertIsDisplayed()
        compose.onNodeWithText("Last check: ", substring = true).assertIsDisplayed()
        state = state.copy(anyRelease = true)
        compose.onNodeWithText("You have the newest version.").assertIsDisplayed()
        state = state.copy(problem = UpdateProblem.Limited, problemAtMs = 1_800_000_000_000)
        compose.onNodeWithText("Try again in an hour", substring = true).assertIsDisplayed()
        compose.onNodeWithText("asks GitHub", substring = true).assertExists()
        assertEquals(listOf("check"), done)
    }

    @Test fun settingsShowEveryNewerVersionWhateverTheSwitchesSay() {
        state = state.copy(
            checkedAtMs = 1, anyRelease = true, wanted = emptySet(),
            newer = listOf(release(2, UpdateKind.Features), release(1, UpdateKind.Fixes, UpdateKind.Security)),
        )
        settings()
        compose.onNodeWithText("Version 1.2.0 is available.").assertIsDisplayed()
        compose.onNodeWithText("1.2.0: New features").assertIsDisplayed()
        compose.onNodeWithText("1.1.0: Security fixes, Bug fixes").assertIsDisplayed()
        compose.onNodeWithText(MAJOR_TEXT).assertDoesNotExist()
        compose.onNodeWithText("Update").performClick()
        compose.onNode(hasText("Major changes") and isToggleable()).performScrollTo().performClick()
        compose.onNodeWithText("Check when the app opens").performScrollTo().performClick()
        assertEquals(listOf("update 1.2.0", "Major true", "automatic false"), done)
    }

    @Test fun theNoticeNamesAllKindsAndWarnsAboutAMajorChange() {
        state = state.copy(newer = listOf(release(2, UpdateKind.Major), release(1, UpdateKind.Security)))
        compose.setContent { UpdateNotice(state, { done += "update ${it.version}" }, { done += "not now" }) }
        compose.onNodeWithText("ARQS Chat 1.2.0 is available: Security fixes, Major changes.").assertIsDisplayed()
        compose.onNodeWithText("your contacts may have to update too", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Update").performClick()
        compose.onNodeWithText("Not now").performClick()
        assertEquals(listOf("update 1.2.0", "not now"), done)
        state = state.copy(dismissed = AppVersion(1, 2, 0))
        compose.onNodeWithText("Not now").assertDoesNotExist()
    }

    @Test fun updateOpensThatReleaseInTheBrowser() {
        val activity = compose.activity
        val problems = mutableListOf<String>()
        openRelease(activity, release(2, UpdateKind.Fixes)) { problems += it }
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals("https://github.com/killermelon1458/arqs-chat/releases/tag/v1.2.0", started.dataString)
        assertTrue(problems.isEmpty())
    }
}
