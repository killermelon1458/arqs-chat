package us.voidpoint.arqs.chat.ui

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import us.voidpoint.arqs.chat.contract.Command
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import us.voidpoint.arqs.chat.Playback
import us.voidpoint.arqs.chat.contract.IdentityStatus
import us.voidpoint.arqs.chat.ui.logic.Screen
import us.voidpoint.arqs.chat.ui.logic.encode

@Composable
fun ChatApp(model: AppViewModel) {
    val preferences by model.engine.preferences.collectAsStateWithLifecycle()
    val installation by model.engine.installation.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val playback = remember(context) { Playback.of(context) }
    LaunchedEffect(model) { model.pictures.tidy(context) }
    SideEffect {
        playback.showNames = preferences.notificationPreviews
        model.onDeleted = {
            playback.forget(it)
            VoiceFiles(context).forget(it)
        }
    }
    ChatTheme(preferences.appearance, preferences.accent) {
        Surface(Modifier.fillMaxSize()) {
            val avatars = remember(model) { avatarCache { model.engine.avatar(it) } }
            CompositionLocalProvider(LocalAvatars provides avatars) {
              Box(Modifier.fillMaxSize()) {
                Selectable(Modifier.fillMaxSize()) {
                  when {
                    installation.identity == IdentityStatus.Lost -> IdentityLostScreen(model)
                    installation.identity != IdentityStatus.Available || installation.displayName == null ->
                        OnboardingScreen(model, installation)
                    else -> Screens(model)
                  }
                }
                if (model.askClock) {
                    Confirm(
                        "Is the date and time right?",
                        "The phone's clock went backwards since it was last used, so invitations are turned off. " +
                            "If the date and time are correct now, confirm them. Invitations still waiting are cancelled.",
                        "The time is right",
                        { model.submit(Command.ConfirmClock) { model.message = "Thank you. Try again." } },
                        { model.askClock = false },
                        dismiss = "Not now",
                    )
                }
                model.message?.let {
                    NoticeBar(
                        it, { model.message = null; model.opens = null },
                        Modifier.align(androidx.compose.ui.Alignment.BottomCenter).navigationBarsPadding().imePadding()
                            // Above the buttons of the chat list.
                            .padding(bottom = if (model.screen == Screen.Conversations) 80.dp else 0.dp),
                        open = model.opens?.takeIf { (text, _) -> text == it }?.second,
                    )
                }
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
    val fixes by model.engine.linkFixes.collectAsStateWithLifecycle()
    LaunchedEffect(fixes) { model.linksFixed(fixes) }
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
                is Screen.SettingsOf -> SettingsSection(model, screen.section)
                is Screen.Downloads -> DownloadsScreen(model, screen)
                Screen.ShareTo -> ShareScreen(model)
                is Screen.Chat -> ChatScreen(model, screen)
                is Screen.Contact -> ContactScreen(model, screen.id)
                is Screen.ChatSettings -> ChatSettingsScreen(model, screen.contact)
                is Screen.ChatConnection -> ChatConnectionScreen(model, screen.contact)
                is Screen.Group -> GroupScreen(model, screen)
                is Screen.GroupDetails -> GroupDetailsScreen(model, screen.id)
                is Screen.GroupSettings -> GroupSettingsScreen(model, screen.id)
                is Screen.NewGroup -> NewGroupScreen(model, screen.preselected)
                is Screen.FixLink -> FixLinkScreen(model, screen.contact)
                is Screen.Pairing -> PairingScreen(model, screen.session)
            }
        }
    }
}
