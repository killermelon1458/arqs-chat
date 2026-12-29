package us.voidpoint.arqs.chat

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import us.voidpoint.arqs.chat.runtime.platform.AndroidNotificationSink
import us.voidpoint.arqs.chat.ui.AppViewModel
import us.voidpoint.arqs.chat.ui.ChatApp
import us.voidpoint.arqs.chat.ui.logic.Screen

class MainActivity : ComponentActivity() {
    /**
     * Selected text goes to other apps' text actions as read-only: no result is read back, so
     * nothing here can be replaced by one. The selection menu starts them without saying so.
     */
    override fun startActivity(intent: Intent, options: Bundle?) {
        if (intent.action == Intent.ACTION_PROCESS_TEXT) intent.putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
        super.startActivity(intent, options)
    }

    /** The conversation of a tapped notification, until it has been opened. */
    private var requested by mutableStateOf<String?>(null)

    private val engine get() = (application as ChatApplication).engine

    override fun onCreate(savedInstanceState: Bundle?) {
        // Before anything else reads them: an activity's launch extras become the saved state's
        // defaults, and any app can start this one.
        val opened = takeExtras(intent)
        super.onCreate(savedInstanceState)
        // Screenshots and recents thumbnails are intentionally not blocked, pairing screens
        // included (owner decision): receiving pairing data never establishes trust.
        enableEdgeToEdge()
        if (savedInstanceState == null) requested = opened
        val engine = engine
        val model = ViewModelProvider(this, viewModelFactory {
            initializer { AppViewModel(engine, createSavedStateHandle()) }
        })[AppViewModel::class.java]
        setContent {
            val loaded by engine.loaded.collectAsStateWithLifecycle()
            if (!loaded) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                return@setContent
            }
            val screen = model.screen
            LifecycleResumeEffect(screen) {
                engine.setVisibleConversation((screen as? Screen.Chat)?.id ?: (screen as? Screen.Group)?.id)
                onPauseOrDispose { engine.setVisibleConversation(null) }
            }
            LaunchedEffect(requested) {
                val target = requested ?: return@LaunchedEffect
                // The contacts and the groups load separately.
                val found = combine(engine.conversations, engine.groups) { rows, groups ->
                    rows.find { it.id.value.toString() == target }?.let { Screen.Chat(it.id, it.contact) }
                        ?: groups.find { it.conversation.value.toString() == target }
                            ?.let { Screen.Group(it.conversation) }
                }.filterNotNull().first()
                model.home()
                model.navigate(found)
                requested = null
            }
            ChatApp(model)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        requested = takeExtras(intent)
    }

    override fun onStart() {
        super.onStart()
        engine.setForeground(true)
        // Restarts it after the system or a force stop ended the service.
        if (InstantDelivery.enabled(this)) InstantDelivery.start(this)
    }

    override fun onStop() {
        engine.setForeground(false)
        super.onStop()
        if (!isChangingConfigurations) Playback.of(this).appHidden()
    }

    /** The conversation a notification named, or null. Everything else passed in is dropped. */
    private fun takeExtras(intent: Intent?): String? {
        // Reading unparcels all extras, which throws for classes this app does not have.
        val id = runCatching { intent?.getStringExtra(AndroidNotificationSink.EXTRA_CONVERSATION_ID) }.getOrNull()
        intent?.replaceExtras(null as Bundle?)
        return id
    }
}
