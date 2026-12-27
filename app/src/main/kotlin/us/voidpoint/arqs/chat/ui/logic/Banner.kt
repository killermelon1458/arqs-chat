package us.voidpoint.arqs.chat.ui.logic

enum class Banner(val text: String) {
    Offline("You're offline. Check your Wi-Fi or mobile data."),
    NoServer("Can't reach the server. Trying again."),
    Back("You're back online."),
}

/**
 * The one network banner. A problem is shown only once it has lasted [SHOW_AFTER_MS], and "back
 * online" only after a shown problem and once the server has actually answered.
 */
class BannerState {
    private var badSince: Long? = null
    private var shown = false
    private var backUntil = 0L
    /** When the server had last answered as the trouble began. */
    private var reachedThen: Long? = null

    /** [reached] is when the server last answered; [now] is from a steady clock. */
    fun tick(now: Long, network: Boolean, unreachable: Boolean, reached: Long?): Banner? {
        val bad = !network || unreachable
        // A banner already up also waits for an answer, not just for a network.
        val waiting = shown && reached == reachedThen
        if (bad || waiting) {
            backUntil = 0
            val since = badSince ?: now.also { badSince = it; reachedThen = reached }
            if (!shown && now - since < SHOW_AFTER_MS) return null
            shown = true
            return if (network) Banner.NoServer else Banner.Offline
        }
        badSince = null
        if (shown) {
            shown = false
            backUntil = now + BACK_FOR_MS
        }
        return Banner.Back.takeIf { now < backUntil }
    }

    companion object {
        const val SHOW_AFTER_MS = 3_000L
        const val BACK_FOR_MS = 3_000L
    }
}

/** A failure the server or the app reports, in plain words. The details are in Settings. */
fun plainProblem(what: String, reason: String): String = when {
    "RateLimited" in reason -> "The server asked the app to slow down. It will try again."
    "Unauthorized" in reason || "Forbidden" in reason -> "$what: the server refused the request."
    else -> "$what."
} + " Details are in Settings."
