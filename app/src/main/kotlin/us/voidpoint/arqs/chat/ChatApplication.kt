package us.voidpoint.arqs.chat

import android.app.Application
import us.voidpoint.arqs.chat.contract.ChatEngine
import us.voidpoint.arqs.chat.fake.DemoEngine

/** WIREUP replaces [engine] with the production engine and sets [isFake] to false. */
class ChatApplication : Application() {
    val isFake: Boolean = true
    val engine: ChatEngine by lazy { DemoEngine() }
}
