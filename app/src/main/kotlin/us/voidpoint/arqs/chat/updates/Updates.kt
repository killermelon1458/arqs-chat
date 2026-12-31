package us.voidpoint.arqs.chat.updates

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import us.voidpoint.arqs.chat.BuildConfig

enum class UpdateProblem { NoConnection, Limited, Unreadable }

data class UpdateState(
    val installed: AppVersion,
    /** Check when the app opens. */
    val automatic: Boolean = true,
    val wanted: Set<UpdateKind> = ALL_KINDS,
    val checking: Boolean = false,
    /** The last check that got an answer, or 0. */
    val checkedAtMs: Long = 0,
    /** Whether that answer held any release at all. */
    val anyRelease: Boolean = false,
    /** Every release newer than the installed one, the newest first. */
    val newer: List<Release> = emptyList(),
    /** Why the last check the user asked for failed. */
    val problem: UpdateProblem? = null,
    val problemAtMs: Long = 0,
    /** The newest version when the user chose Not now. */
    val dismissed: AppVersion? = null,
) {
    /** Of all newer releases together, so that a skipped security fix is not hidden by a later release. */
    val kinds: Set<UpdateKind> get() = newer.flatMapTo(mutableSetOf()) { it.kinds }

    /** For the notice on the chat list. */
    val notice: Release?
        get() = newer.firstOrNull()?.takeIf {
            automatic && (dismissed == null || it.version > dismissed) && kinds.any(wanted::contains)
        }
}

/** Looks for newer releases: once a day at most when the app opens, or when the user asks. */
class Updates(
    private val preferences: SharedPreferences,
    private val source: ReleaseSource,
    private val installed: AppVersion,
    private val online: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val one = Mutex()
    private val mutable = MutableStateFlow(load())
    val state: StateFlow<UpdateState> = mutable.asStateFlow()

    fun setAutomatic(on: Boolean) {
        preferences.edit().putBoolean(AUTOMATIC, on).apply()
        mutable.update { it.copy(automatic = on) }
    }

    fun setWanted(kind: UpdateKind, on: Boolean) {
        preferences.edit().putBoolean(WANTED + kind.key, on).apply()
        mutable.update { it.copy(wanted = if (on) it.wanted + kind else it.wanted - kind) }
    }

    fun notNow() {
        val newest = mutable.value.newer.firstOrNull()?.version ?: return
        preferences.edit().putString(DISMISSED, newest.toString()).apply()
        mutable.update { it.copy(dismissed = newest) }
    }

    /** The app was opened. Says nothing when it fails. */
    suspend fun opened() {
        if (!mutable.value.automatic || !due() || !online()) return
        check(asked = false)
    }

    /** The user asked. */
    suspend fun checkNow() = check(asked = true)

    /** A clock that was set back does not put the next check off. */
    private fun due(): Boolean = clock() - preferences.getLong(ATTEMPTED, 0) !in 0 until DAY_MS

    private suspend fun check(asked: Boolean) {
        val began = clock()
        if (!one.tryLock()) {
            if (!asked) return
            // One that nobody asked for is running: its result will do, if it brings one.
            mutable.update { it.copy(checking = true, problem = null, problemAtMs = 0) }
            one.lock()
            if (mutable.value.let { it.checkedAtMs >= began && it.problem == null }) return one.unlock()
        }
        try {
            mutable.update { it.copy(checking = asked, problem = null, problemAtMs = 0) }
            // Written first, so that a check that crashes or hangs is not repeated at every start.
            preferences.edit().putLong(ATTEMPTED, clock()).apply()
            val result = withContext(Dispatchers.IO) { ask() }
            val now = clock()
            when (result) {
                is Found -> {
                    preferences.edit().putLong(CHECKED, now).putBoolean(ANY, result.any)
                        .putString(NEWER, encode(result.newer)).apply()
                    mutable.update { it.copy(checkedAtMs = now, anyRelease = result.any, newer = result.newer) }
                }
                is Failed -> if (asked) mutable.update { it.copy(problem = result.problem, problemAtMs = now) }
            }
        } finally {
            mutable.update { it.copy(checking = false) }
            one.unlock()
        }
    }

    private sealed interface Result
    private class Found(val any: Boolean, val newer: List<Release>) : Result
    private class Failed(val problem: UpdateProblem) : Result

    private fun ask(): Result {
        val listed = mutableListOf<Listed>()
        for (page in 1..PAGES) {
            val bytes = when (val answer = source.get(Repository.list(page), LIST_BYTES)) {
                is Answer.Ok -> answer.bytes
                Answer.Limited -> return Failed(UpdateProblem.Limited)
                Answer.Unreachable -> return Failed(UpdateProblem.NoConnection)
                is Answer.Refused, Answer.TooLarge -> return Failed(UpdateProblem.Unreadable)
            }
            val found = parseList(bytes) ?: return Failed(UpdateProblem.Unreadable)
            listed += found.releases
            if (found.count < Repository.PAGE_SIZE) break
        }
        val newer = listed.filter { it.version > installed }.distinctBy { it.version }.sortedByDescending { it.version }
        return Found(listed.isNotEmpty(), newer.mapIndexed { index, it -> Release(it.version, kinds(it, index)) })
    }

    private fun kinds(release: Listed, index: Int): Set<UpdateKind> {
        if (!release.hasKinds || index >= KINDS_READ) return ALL_KINDS
        val answer = source.get(Repository.kinds(release.tag), KINDS_BYTES)
        return parseKinds((answer as? Answer.Ok)?.bytes)
    }

    private fun load() = UpdateState(
        installed,
        automatic = preferences.getBoolean(AUTOMATIC, true),
        wanted = UpdateKind.entries.filterTo(mutableSetOf()) { preferences.getBoolean(WANTED + it.key, true) },
        checkedAtMs = preferences.getLong(CHECKED, 0),
        anyRelease = preferences.getBoolean(ANY, false),
        // Some of them may have been installed since.
        newer = decode(preferences.getString(NEWER, null)).filter { it.version > installed },
        dismissed = preferences.getString(DISMISSED, null)?.let(AppVersion::parse),
    )

    private fun encode(releases: List<Release>) =
        releases.joinToString(";") { release -> "${release.version}:" + release.kinds.joinToString(",") { it.key } }

    private fun decode(text: String?): List<Release> = text.orEmpty().split(';').mapNotNull { entry ->
        val version = AppVersion.parse(entry.substringBefore(':')) ?: return@mapNotNull null
        val keys = entry.substringAfter(':', "").split(',')
        Release(version, UpdateKind.entries.filterTo(mutableSetOf()) { it.key in keys }.ifEmpty { ALL_KINDS })
    }

    companion object {
        private const val AUTOMATIC = "automatic"
        private const val WANTED = "wanted."
        private const val ATTEMPTED = "attempted"
        private const val CHECKED = "checked"
        private const val ANY = "any"
        private const val NEWER = "newer"
        private const val DISMISSED = "dismissed"
        internal const val DAY_MS = 24 * 60 * 60 * 1000L
        /** Release notes come with the list. */
        private const val LIST_BYTES = 4 * 1024 * 1024
        private const val KINDS_BYTES = 4 * 1024
        private const val PAGES = 10
        private const val KINDS_READ = 30

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        @Volatile private var instance: Updates? = null

        fun of(context: Context): Updates = instance ?: synchronized(this) {
            instance ?: context.applicationContext.let { app ->
                Updates(
                    app.getSharedPreferences("arqs-chat-updates", Context.MODE_PRIVATE), GithubSource(),
                    AppVersion.parse(BuildConfig.VERSION_NAME) ?: AppVersion(0, 0, 0),
                    {
                        val system = app.getSystemService(ConnectivityManager::class.java)
                        system.getNetworkCapabilities(system.activeNetwork)
                            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
                    },
                ).also { instance = it }
            }
        }

        fun opened(context: Context) {
            scope.launch { of(context).opened() }
        }

        /** Goes on when the screen that asked is left. */
        fun checkNow(updates: Updates) {
            scope.launch { updates.checkNow() }
        }
    }
}
