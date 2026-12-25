package us.voidpoint.arqs.chat.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import us.voidpoint.arqs.chat.contract.IdentityStatus
import us.voidpoint.arqs.chat.ui.logic.Screen
import us.voidpoint.arqs.chat.ui.logic.encode

@Composable
fun ChatApp(model: AppViewModel) {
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
            val avatars = remember(model) { avatarCache { model.engine.avatar(it) } }
            CompositionLocalProvider(LocalAvatars provides avatars) {
              Box(Modifier.fillMaxSize()) {
                when {
                    installation.identity == IdentityStatus.Lost -> IdentityLostScreen(model)
                    installation.identity != IdentityStatus.Available || installation.displayName == null ->
                        OnboardingScreen(model, installation)
                    else -> Screens(model)
                }
                SnackbarHost(snackbar, Modifier.align(androidx.compose.ui.Alignment.BottomCenter).navigationBarsPadding().imePadding())
              }
            }
        }
    }
}

@Composable
private fun Screens(model: AppViewModel) {
    val holder = rememberSaveableStateHolder()
    val confirmed by model.engine.confirmedPairings.collectAsStateWithLifecycle()
    LaunchedEffect(confirmed) { model.pairingSucceeded(confirmed) }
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
