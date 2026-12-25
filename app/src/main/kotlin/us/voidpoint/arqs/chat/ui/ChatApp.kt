package us.voidpoint.arqs.chat.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import us.voidpoint.arqs.chat.contract.IdentityStatus
import us.voidpoint.arqs.chat.ui.logic.Screen
import us.voidpoint.arqs.chat.ui.logic.encode

@Composable
fun ChatApp(model: AppViewModel, fakeBuild: Boolean) {
    val preferences by model.engine.preferences.collectAsStateWithLifecycle()
    val installation by model.engine.installation.collectAsStateWithLifecycle()
    ChatTheme(preferences.appearance, preferences.accent) {
        Surface(Modifier.fillMaxSize()) {
            val snackbar = remember { SnackbarHostState() }
            LaunchedEffect(model.message) {
                model.message?.let {
                    snackbar.showSnackbar(it)
                    model.message = null
                }
            }
            Column {
                if (fakeBuild) FakeBanner()
                Box(Modifier.weight(1f).then(if (fakeBuild) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier)) {
                    when {
                        installation.identity == IdentityStatus.Lost -> IdentityLostScreen(model)
                        installation.identity != IdentityStatus.Available || installation.displayName == null ->
                            OnboardingScreen(model, installation)
                        else -> Screens(model)
                    }
                    SnackbarHost(snackbar, Modifier.align(androidx.compose.ui.Alignment.BottomCenter).imePadding())
                }
            }
        }
    }
}

/** Keeps anyone from mistaking a fake-engine build for working messaging. */
@Composable
fun FakeBanner() {
    Surface(color = MaterialTheme.colorScheme.errorContainer) {
        Text(
            "FAKE BUILD: not real messaging. Nothing is sent, received, encrypted or verified.",
            Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 4.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

@Composable
private fun Screens(model: AppViewModel) {
    val holder = rememberSaveableStateHolder()
    val screen = model.screen
    BackHandler(enabled = model.stack.size > 1) {
        if (screen is Screen.Pairing) model.closePairing(screen.session) else model.back()
    }
    holder.SaveableStateProvider(encode(screen)) {
        key(screen) {
            when (screen) {
                Screen.Conversations -> ConversationsScreen(model)
                Screen.Search -> SearchScreen(model)
                Screen.NewChat -> NewChatScreen(model)
                Screen.Settings -> SettingsScreen(model)
                is Screen.Chat -> ChatScreen(model, screen)
                is Screen.Contact -> ContactScreen(model, screen.id)
                is Screen.Pairing -> PairingScreen(model, screen.session)
            }
        }
    }
}
