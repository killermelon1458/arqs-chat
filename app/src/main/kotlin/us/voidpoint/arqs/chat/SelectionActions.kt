package us.voidpoint.arqs.chat

import android.app.Activity
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle

/**
 * "Share" and "Web search" for selected text. Android's selection menu lists them like other apps'
 * text actions, which is how they get the selected words; they are not exported, so no other app
 * sees them. The text leaves ARQS Chat only when one of them is tapped.
 */
abstract class SelectionAction : Activity() {
    protected abstract fun intent(text: String): Intent

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
        if (!text.isNullOrEmpty()) {
            try {
                startActivity(intent(text))
            } catch (_: ActivityNotFoundException) {
                // The share sheet says when no app on the phone can do it.
                startActivity(Intent.createChooser(intent(text), null))
            }
        }
        finish()
    }
}

class ShareSelection : SelectionAction() {
    override fun intent(text: String): Intent = Intent.createChooser(
        Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null,
    )
}

class SearchSelection : SelectionAction() {
    override fun intent(text: String): Intent = Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, text)
}
