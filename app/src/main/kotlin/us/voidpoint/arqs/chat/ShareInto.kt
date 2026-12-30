package us.voidpoint.arqs.chat

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import us.voidpoint.arqs.chat.ui.logic.Shared

/**
 * Takes what another app shares and brings ARQS Chat forward to ask which chat it is for. The access to
 * the files moves on to that screen, so it lasts while the app is open, also when the other app closes.
 */
class ShareInto : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Any app can start this, with anything in it.
        val shared = runCatching { read(this, intent) }.getOrNull() ?: Shared(null, emptyList(), "This could not be read.")
        val open = Intent(this, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
        )
        pending = try {
            startActivity(if (shared.files.isEmpty()) open else Intent(open).passOn(shared.files))
            shared
        } catch (_: SecurityException) {
            // The other app gave no access to its files.
            startActivity(open)
            Shared(shared.text, emptyList(), "The other app did not give access to its files.")
        }
        finish()
    }

    private fun Intent.passOn(files: List<Uri>) = apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        clipData = ClipData("shared", arrayOf("*/*"), ClipData.Item(files.first())).apply {
            files.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
    }

    companion object {
        const val MAX_FILES = 50
        const val MAX_TEXT = 100_000
        private var pending: Shared? = null

        /** What was shared and not yet taken. */
        fun take(): Shared? = pending.also { pending = null }

        /** Null when there is nothing in it. */
        internal fun read(context: Context, intent: Intent): Shared? {
            val several = intent.action == Intent.ACTION_SEND_MULTIPLE
            if (!several && intent.action != Intent.ACTION_SEND) return null
            var files = if (several) intent.streams() else listOfNotNull(intent.stream())
            val clip = intent.clipData
            if (files.isEmpty() && clip != null) files = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
            files = files.distinct()
            // Beside several files some apps put a list of texts, and some a single one.
            val texts = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.let(::listOf)
                ?: intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT).orEmpty().filterNotNull()
            val text = texts.joinToString("\n").ifBlank { null }
                ?: intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString()?.takeIf { files.isEmpty() && it.isNotBlank() }
            val usable = files.filter { usable(context, it) }
            val problem = when {
                text != null && text.length > MAX_TEXT -> "That text is too long to send."
                files.size > MAX_FILES -> "At most $MAX_FILES files can be shared at a time."
                usable.size < files.size -> "Some of these files cannot be shared from that app."
                else -> null
            }
            if (text != null && text.length > MAX_TEXT || files.size > MAX_FILES) return Shared(null, emptyList(), problem)
            if (text == null && usable.isEmpty()) return problem?.let { Shared(null, emptyList(), it) }
            return Shared(text, usable, problem)
        }

        /**
         * Only what another app offers through its own provider. A path, or an address of this app's own
         * files, would be read with this app's rights and not with those of the app that shares.
         */
        private fun usable(context: Context, uri: Uri): Boolean {
            if (uri.scheme != "content") return false
            // A user number before the @ leads to the same provider.
            val authority = uri.authority?.substringAfterLast('@')?.takeIf { it.isNotEmpty() } ?: return false
            // Its own providers are always visible to an app. Unknown ones are other apps' that it may not see.
            return context.packageManager.resolveContentProvider(authority, 0)?.packageName != context.packageName
        }

        private fun Intent.stream(): Uri? =
            if (Build.VERSION.SDK_INT >= 34) getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else @Suppress("DEPRECATION") (getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri)

        private fun Intent.streams(): List<Uri> =
            (
                if (Build.VERSION.SDK_INT >= 34) getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") getParcelableArrayListExtra<Parcelable>(Intent.EXTRA_STREAM)
                ).orEmpty().filterIsInstance<Uri>()
    }
}
