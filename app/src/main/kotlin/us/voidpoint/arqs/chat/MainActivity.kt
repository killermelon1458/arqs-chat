package us.voidpoint.arqs.chat

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import us.voidpoint.arqs.chat.ui.AppViewModel
import us.voidpoint.arqs.chat.ui.ChatApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // FLAG_SECURE is intentionally not set; screenshot blocking is an open owner decision.
        enableEdgeToEdge()
        val application = application as ChatApplication
        val model = ViewModelProvider(this, viewModelFactory {
            initializer { AppViewModel(application.engine, createSavedStateHandle()) }
        })[AppViewModel::class.java]
        setContent { ChatApp(model, fakeBuild = application.isFake) }
    }
}
