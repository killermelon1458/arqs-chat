package us.voidpoint.arqs.chat.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.routeOptions

class ChatUiTest {
    @get:Rule val compose = createComposeRule()

    private companion object {
        const val TIMEOUT_MILLIS = 10_000L
    }

    private fun message(text: String, status: SendStatus, evidence: Evidence, retryable: Boolean = false) = Message(
        MessageId(UUID(0, 1)), Direction.Outgoing, text, 1, Instant.EPOCH, null, evidence, status, retryable,
    )

    private fun view(
        source: PairingSource,
        role: PairingRole = PairingRole.Responder,
        stage: PairingStage = PairingStage.Review,
        route: Route = Route.Missing,
    ) = PairingView(
        SessionId(UUID(0, 2)), PairingMode.Combined, role, stage, null, "AAAA BBBB CCCC", source,
        ReviewHandle(UUID(0, 3)), route, false, "Sam",
    )

    private fun bubble(message: Message, onRetry: () -> Unit = {}, sendAllowed: Boolean = true) {
        compose.setContent {
            ChatTheme(Appearance.Light, null) {
                MessageBubble(message, false, sendAllowed, {}, {}, onRetry, {}, {})
            }
        }
    }

    private fun review(view: PairingView, onApprove: () -> Unit = {}, onDecline: () -> Unit = {}) {
        compose.setContent {
            var method by remember { mutableStateOf<Verification?>(null) }
            var typed by remember { mutableStateOf("") }
            ChatTheme(Appearance.Light, null) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    PairingReview(view, method, typed, false, { method = it }, { typed = it }, onApprove, onDecline)
                }
            }
        }
    }

    /** Compose offers Copy through its text context menu provider, which the platform toolbar normally backs. */
    @Test fun messageTextSupportsPartialSelection() {
        val body = "select part of this\nsecond line with Unicode \uD83D\uDE00"
        var menu: TextContextMenuDataProvider? = null
        val provider = object : TextContextMenuProvider {
            override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
                menu = dataProvider
                awaitCancellation()
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides provider) {
                ChatTheme(Appearance.Light, null) {
                    MessageBubble(message(body, SendStatus.Settled, Evidence.Read), false, true, {}, {}, {}, {}, {})
                }
            }
        }
        // Android 8 creates a Handler inside this service, so it must be looked up on the main thread.
        val clipboard = compose.runOnUiThread {
            InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(ClipboardManager::class.java)
        }
        fun copied() = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
        compose.runOnUiThread { clipboard.setPrimaryClip(ClipData.newPlainText("test", "")) }
        compose.onNodeWithText(body).performTouchInput { longClick(Offset(8f, 8f)) }
        compose.waitUntil(TIMEOUT_MILLIS) { menu != null }
        compose.runOnUiThread {
            val copy = menu!!.data().components.filterIsInstance<TextContextMenuItem>()
                .single { it.key == TextContextMenuKeys.CopyKey }
            copy.onClick(object : TextContextMenuSession {
                override fun close() = Unit
            })
        }
        compose.waitUntil(TIMEOUT_MILLIS) { !copied().isNullOrEmpty() }
        val selected = compose.runOnUiThread { copied()!! }
        assertTrue(body.contains(selected))
        assertTrue(selected.length < body.length)
        // Selecting must not open the message menu; selection and actions stay separate.
        compose.onNodeWithText("Delete from this device").assertDoesNotExist()
    }

    @Test fun messageActionsAreOnALabelledButton() {
        bubble(message("hi", SendStatus.Settled, Evidence.PeerAccepted))
        compose.onNodeWithContentDescription("Actions for your message", substring = true).assertHasClickAction()
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithText("Reply").assertExists()
        compose.onNodeWithText("Copy message").assertExists()
        compose.onNodeWithText("Delete from this device").assertExists()
        compose.onNodeWithContentDescription("Delivered").assertExists()
    }

    @Test fun composerButtonsAreLargeEnough() {
        compose.setContent { ComposerBar("draft", "quoted", true, {}, {}, {}) }
        listOf("Send", "Cancel reply").forEach {
            compose.onNodeWithContentDescription(it).assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        }
    }

    @Test fun backButtonIsLargeEnough() {
        compose.setContent { BackButton {} }
        compose.onNodeWithContentDescription("Back").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
    }

    @Test fun failedMessageExplainsAndRetries() {
        var retried = false
        bubble(message("x", SendStatus.Failed, Evidence.Queued, retryable = true), { retried = true })
        compose.onNodeWithText("Failed").performClick()
        compose.onNodeWithText("The message could not be sent.").assertExists()
        compose.onNodeWithText("Retry").performClick()
        assertTrue(retried)
    }

    @Test fun unconfirmedIsNotCalledFailed() {
        bubble(message("x", SendStatus.ConfirmationUnknown, Evidence.ServerAccepted, retryable = true))
        compose.onNodeWithText("Failed").assertDoesNotExist()
        compose.onNodeWithText("Delivery unconfirmed").performClick()
        compose.onNodeWithText("may or may not have been delivered", substring = true).assertExists()
    }

    @Test fun reviewPreselectsNothingAndShowsTheFingerprint() {
        var approved = 0
        review(view(PairingSource.Camera), { approved++ })
        compose.onNodeWithContentDescription("Fingerprint AAAA BBBB CCCC").assertExists()
        compose.onNodeWithText("Approve this identity").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("method-InPerson").performScrollTo().assertIsNotSelected().performClick().assertIsSelected()
        compose.onNodeWithText("Approve this identity").performScrollTo().assertIsEnabled().performClick()
        assertEquals(1, approved)
    }

    @Test fun pastedDataOffersNoDirectDeviceMethod() {
        review(view(PairingSource.Paste))
        compose.onNodeWithTag("method-InPerson").assertDoesNotExist()
        compose.onNodeWithTag("method-IndependentFingerprint").performScrollTo().performClick()
        compose.onNodeWithText("Approve this identity").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("typed-fingerprint").performScrollTo().performTextInput("aaaabbbbcccc")
        compose.onNodeWithText("Approve this identity").performScrollTo().assertIsEnabled()
    }

    @Test fun inviterDismissKeepsTheInvitation() {
        var dismissed = false
        review(view(PairingSource.Camera, PairingRole.Initiator, PairingStage.Response), onDecline = { dismissed = true })
        compose.onNodeWithText("Decline").assertDoesNotExist()
        compose.onNodeWithText("Dismiss (keep my invitation)").performScrollTo().performClick()
        assertTrue(dismissed)
    }

    @Test fun pendingRouteIsNeverShownAsConnectedOrDiscardable() {
        compose.setContent {
            ChatTheme(Appearance.Dark, null) {
                RouteStatus(
                    routeOptions(view(PairingSource.Camera, stage = PairingStage.Paired, route = Route.Pending)),
                    {}, {}, {}, {},
                )
            }
        }
        compose.onNodeWithText("Identity approved, link not confirmed").assertExists()
        compose.onNodeWithText("Discard pending pairing").assertDoesNotExist()
        compose.onNodeWithText("Keep contact without link").assertExists()
        compose.onNodeWithText("Remove contact").assertExists()
    }

    @Test fun replacementWithoutAKnownTargetOffersNoReplacement() {
        compose.setContent { ReplacementDialog(null, "AAAA", {}, {}) }
        compose.onNodeWithText("Replace pairing").assertDoesNotExist()
        compose.onNodeWithText("Keep existing").assertExists()
    }

    @Test fun composerSendIsDisabledWithoutPermissionToSend() {
        compose.setContent { ComposerBar("draft", null, false, {}, {}, {}) }
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.onNodeWithText("draft").assertExists()
    }
}
