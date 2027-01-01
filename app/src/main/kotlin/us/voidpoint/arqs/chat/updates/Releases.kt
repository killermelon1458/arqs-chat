package us.voidpoint.arqs.chat.updates

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** What a release changes. [key] is its name in the release's `update.json`; see `docs/implementation/RELEASING.md`. */
enum class UpdateKind(val key: String) { Security("security"), Fixes("fixes"), Features("features"), Major("major") }

/** Compared by number, so 0.10.0 is newer than 0.9.0. */
data class AppVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<AppVersion> {
    override fun compareTo(other: AppVersion) = compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })
    override fun toString() = "$major.$minor.$patch"

    companion object {
        private val FORM = Regex("v?(\\d{1,6})\\.(\\d{1,6})\\.(\\d{1,6})")

        /** Null for anything but three plain numbers, with or without a leading v. */
        fun parse(text: String): AppVersion? = FORM.matchEntire(text)?.let { match ->
            val (major, minor, patch) = match.destructured
            AppVersion(major.toInt(), minor.toInt(), patch.toInt())
        }
    }
}

data class Release(val version: AppVersion, val kinds: Set<UpdateKind>)

/** The one repository that is asked, and the only place that is ever opened. No address comes from an answer. */
object Repository {
    const val NAME = "killermelon1458/arqs-chat"
    const val HOME = "https://github.com/$NAME"
    const val PAGE_SIZE = 30
    const val KINDS_FILE = "update.json"

    fun list(page: Int) = "https://api.github.com/repos/$NAME/releases?per_page=$PAGE_SIZE&page=$page"
    fun kinds(tag: String) = "https://github.com/$NAME/releases/download/$tag/$KINDS_FILE"
    fun page(version: AppVersion) = "https://github.com/$NAME/releases/tag/v$version"
}

/** One published release in GitHub's list. */
internal data class Listed(val tag: String, val version: AppVersion, val hasKinds: Boolean)

/** [count] is the number of entries of any sort, to tell whether another page may follow. */
internal data class ListPage(val releases: List<Listed>, val count: Int)

/** Null when it is not a list of releases. Drafts, pre-releases and tags that are not versions are left out. */
internal fun parseList(bytes: ByteArray): ListPage? = strictJson(bytes) { value ->
    val entries = value as? JSONArray ?: return@strictJson null
    val found = (0 until entries.length()).mapNotNull { index ->
        val entry = entries.opt(index) as? JSONObject ?: return@strictJson null
        val tag = entry.opt("tag_name") as? String ?: return@strictJson null
        // Published only when it says so.
        if (entry.opt("draft") != false || entry.opt("prerelease") != false) return@mapNotNull null
        val version = AppVersion.parse(tag) ?: return@mapNotNull null
        val files = entry.opt("assets") as? JSONArray
        val hasKinds = files != null && (0 until files.length()).any {
            (files.opt(it) as? JSONObject)?.opt("name") == Repository.KINDS_FILE
        }
        Listed(tag, version, hasKinds)
    }
    ListPage(found, entries.length())
}

/** Every kind when the file says nothing this version understands completely, so that nothing is hidden by mistake. */
internal fun parseKinds(bytes: ByteArray?): Set<UpdateKind> {
    val kinds = bytes?.let {
        strictJson(it) { value ->
            val names = (value as? JSONObject)?.opt("kinds") as? JSONArray
            names?.let { (0 until names.length()).map { index -> names.opt(index) } }
        }
    }.orEmpty()
    val known = kinds.map { name -> UpdateKind.entries.find { it.key == name } }
    return if (known.isEmpty() || null in known) ALL_KINDS else known.filterNotNull().toSet()
}

internal val ALL_KINDS: Set<UpdateKind> = UpdateKind.entries.toSet()

private fun <T> strictJson(bytes: ByteArray, read: (Any?) -> T?): T? = try {
    read(JSONTokener(bytes.toString(Charsets.UTF_8)).nextValue())
} catch (_: JSONException) {
    null
} catch (_: StackOverflowError) {
    // Deeply nested nonsense.
    null
}
