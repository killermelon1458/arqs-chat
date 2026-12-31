package us.voidpoint.arqs.chat

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import us.voidpoint.arqs.chat.runtime.platform.AndroidNotificationSink

/** Takes the conversation of a tapped notification and brings the app forward to show it. */
class NotificationOpen : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requested = intent?.getStringExtra(AndroidNotificationSink.EXTRA_CONVERSATION_ID)
        packageManager.getLaunchIntentForPackage(packageName)
            ?.let { startActivity(it.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
        finish()
    }

    companion object {
        private var requested: String? = null

        /** The conversation asked for and not yet taken. */
        fun take(): String? = requested.also { requested = null }
    }
}
