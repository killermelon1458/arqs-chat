package us.voidpoint.arqs.chat.runtime.engine

import us.voidpoint.arqs.chat.files.FileLimits
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import us.voidpoint.arqs.chat.runtime.platform.AndroidChatRuntime
import us.voidpoint.arqs.chat.runtime.platform.ChatRuntime
import us.voidpoint.arqs.chat.runtime.transport.ArqsTransport
import us.voidpoint.arqs.chat.runtime.transport.ConnectionFault
import us.voidpoint.arqs.chat.runtime.transport.enroll

private const val CREDENTIALS = "arqs-chat-credentials"

/** Sent to the server at enrollment. It deliberately says nothing about the user or device. */
private const val NODE_NAME = "arqs-chat"

/** The device composition of the engine. */
object AndroidChatEngine {
    /** Call once per process. Returns at once; stored state is read in the background. */
    fun create(context: Context): RoomChatEngine {
        val app = context.applicationContext
        val vault = CredentialVault(
            app.getSharedPreferences(CREDENTIALS, Context.MODE_PRIVATE), AndroidCredentialKey::obtain,
        )
        val connection = MutableStateFlow<ConnectionFault?>(null)
        val dependencies = AndroidChatRuntime.dependencies(app, vault) { config ->
            ArqsTransport.fromConfig(config).also {
                it.onConnection = { fault -> connection.value = fault }
                it.responseCapBytes = FileLimits.responseCap(Runtime.getRuntime().maxMemory())
            }
        }
        return RoomChatEngine(
            dependencies,
            ChatRuntime(dependencies),
            vault,
            { origin -> enroll(origin, NODE_NAME) },
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
            connection,
        ).also { it.start() }
    }
}
