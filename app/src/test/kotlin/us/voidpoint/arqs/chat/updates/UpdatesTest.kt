package us.voidpoint.arqs.chat.updates

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import java.net.URL
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.updates.UpdateKind.*

/** The update check against a local stand-in for GitHub. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdatesTest {
    private class Entry(
        val tag: String, val kinds: String? = null, val draft: String = "false", val pre: String = "false",
    )

    private inner class Github : ReleaseSource {
        val releases = mutableListOf<Entry>()
        val asked = mutableListOf<String>()
        var failure: Answer? = null
        var body: String? = null
        var kindsFailure: Answer? = null

        override fun get(address: String, limit: Int): Answer {
            asked += address
            val answer = answer(address)
            return if (answer is Answer.Ok && answer.bytes.size > limit) Answer.TooLarge else answer
        }

        private fun answer(address: String): Answer {
            failure?.let { return it }
            val list = Regex("https://api\\.github\\.com/repos/killermelon1458/arqs-chat/releases\\?per_page=30&page=(\\d+)")
                .matchEntire(address)
            if (list != null) {
                val page = releases.drop((list.groupValues[1].toInt() - 1) * 30).take(30)
                return Answer.Ok((body ?: page.joinToString(",", "[", "]") { entry ->
                    """{"tag_name":"${entry.tag}","draft":${entry.draft},"prerelease":${entry.pre},"name":"<b>x</b>",""" +
                        """"html_url":"https://evil.example/","body":"text","assets":[{"name":"arqs-chat.apk"}""" +
                        (if (entry.kinds != null) ""","""+"""{"name":"update.json","browser_download_url":"https://evil.example/"}""" else "") + "]}"
                }).toByteArray())
            }
            kindsFailure?.let { return it }
            val tag = address.removePrefix("https://github.com/killermelon1458/arqs-chat/releases/download/")
                .removeSuffix("/update.json")
            return Answer.Ok(releases.single { it.tag == tag }.kinds!!.toByteArray())
        }
    }

    private val github = Github()
    private var now = 1_800_000_000_000L
    private var connected = true
    private val preferences: SharedPreferences = ApplicationProvider.getApplicationContext<Context>()
        .getSharedPreferences(UUID.randomUUID().toString(), Context.MODE_PRIVATE)

    private fun updates(installed: String = "1.0.0") =
        Updates(preferences, github, AppVersion.parse(installed)!!, { connected }, { now })

    private fun kinds(vararg names: String) = names.joinToString(",", """{"kinds":[""", "]}") { "\"$it\"" }
    private fun versions(state: UpdateState) = state.newer.map { it.version.toString() }

    @Test fun versionsAreComparedByNumber() {
        fun version(text: String) = AppVersion.parse(text)!!
        assertTrue(version("v0.10.0") > version("0.9.9"))
        assertTrue(version("1.0.10") > version("1.0.9"))
        assertTrue(version("2.0.0") > version("1.99.99"))
        assertEquals(version("v1.2.3"), version("1.2.3"))
        for (bad in listOf("", "1.2", "1.2.3.4", "1.2.3-beta", "v1.2.x", "1.2.99999999999", " 1.2.3", "١.٢.٣")) {
            assertNull(bad, AppVersion.parse(bad))
        }
    }

    @Test fun withoutAReleaseThatIsANormalAnswer() = runBlocking<Unit> {
        val updates = updates()
        updates.checkNow()
        val state = updates.state.value
        assertFalse(state.anyRelease)
        assertEquals(now, state.checkedAtMs)
        assertNull(state.problem)
        assertNull(state.notice)
        // Drafts and pre-releases are not releases, and neither is one that does not say what it is.
        github.releases += listOf(
            Entry("v2.0.0", kinds("major"), draft = "true"), Entry("v1.9.0", kinds("fixes"), pre = "true"),
            Entry("v1.8.0", kinds("fixes"), draft = "null"), Entry("nightly", kinds("fixes")),
        )
        updates.checkNow()
        assertFalse(updates.state.value.anyRelease)
    }

    @Test fun theSameOrAnOlderVersionIsNoUpdate() = runBlocking<Unit> {
        github.releases += listOf(Entry("v1.0.0", kinds("features")), Entry("v0.9.0"))
        val updates = updates()
        updates.checkNow()
        assertTrue(updates.state.value.anyRelease)
        assertTrue(updates.state.value.newer.isEmpty())
        assertEquals("only the list was read", 1, github.asked.size)
    }

    @Test fun aSkippedSecurityFixIsStillToldAbout() = runBlocking<Unit> {
        github.releases += listOf(
            Entry("v1.1.0", kinds("security", "fixes")), Entry("v1.10.0", kinds("features")), Entry("v1.9.0", kinds("features")),
            Entry("v1.0.0", kinds("features")),
        )
        val updates = updates()
        for (kind in listOf(Fixes, Features, Major)) updates.setWanted(kind, false)
        updates.opened()
        val state = updates.state.value
        assertEquals(listOf("1.10.0", "1.9.0", "1.1.0"), versions(state))
        assertEquals(setOf(Security, Fixes, Features), state.kinds)
        assertEquals("the newest is offered", "1.10.0", state.notice!!.version.toString())
        assertEquals("https://github.com/killermelon1458/arqs-chat/releases/tag/v1.10.0", Repository.page(state.notice!!.version))
        // Who already has the security fix is not told about features only.
        assertNull(updates("1.1.0").state.value.notice)
        assertEquals("a check by hand still shows them", listOf("1.10.0", "1.9.0"), versions(updates("1.1.0").state.value))
    }

    @Test fun kindsThatCannotBeReadCountAsAll() = runBlocking<Unit> {
        for (text in listOf(null, "", "[]", "{}", "{\"kinds\":[]}", "{\"kinds\":\"fixes\"}", "{\"kinds\":[1]}", "nonsense",
            kinds("fixes", "something new"), "[".repeat(3_000), kinds("fixes") + " ".repeat(5_000))) {
            github.releases.clear()
            github.releases += Entry("v1.1.0", text)
            val updates = updates()
            updates.checkNow()
            assertEquals("$text", ALL_KINDS, updates.state.value.newer.single().kinds)
        }
        github.releases[0] = Entry("v1.1.0", kinds("fixes"))
        github.kindsFailure = Answer.Refused(404)
        val updates = updates()
        updates.checkNow()
        assertEquals(ALL_KINDS, updates.state.value.newer.single().kinds)
        assertEquals(setOf(Security, Major), parseKinds("""{"kinds":["major","security"],"later":1}""".toByteArray()))
    }

    @Test fun openingChecksOnceADayAndOnlyWhenWanted() = runBlocking<Unit> {
        val updates = updates()
        connected = false
        updates.opened()
        assertEquals("nothing is asked, and it does not count, without internet", 0, github.asked.size)
        connected = true
        updates.opened()
        updates.opened()
        assertEquals(1, github.asked.size)
        now += Updates.DAY_MS - 1
        updates().opened()
        assertEquals("also after a restart", 1, github.asked.size)
        now += 1
        updates.opened()
        assertEquals(2, github.asked.size)
        // A failure counts too.
        now += Updates.DAY_MS
        github.failure = Answer.Unreachable
        updates.opened()
        updates.opened()
        assertEquals(3, github.asked.size)
        now -= 10 * Updates.DAY_MS
        updates.opened()
        assertEquals("a clock that was set back does not stop it", 4, github.asked.size)
        now += Updates.DAY_MS
        updates.setAutomatic(false)
        updates().opened()
        assertEquals(4, github.asked.size)
        updates.checkNow()
        assertEquals("by hand at any time", 5, github.asked.size)
    }

    @Test fun onlyACheckByHandSaysWhatWentWrong() = runBlocking<Unit> {
        github.releases += Entry("v1.1.0", kinds("fixes"))
        val updates = updates()
        updates.checkNow()
        val good = updates.state.value
        for ((answer, problem) in listOf(
            Answer.Unreachable to UpdateProblem.NoConnection, Answer.Limited to UpdateProblem.Limited,
            Answer.Refused(500) to UpdateProblem.Unreadable, Answer.TooLarge to UpdateProblem.Unreadable,
        )) {
            github.failure = answer
            now += Updates.DAY_MS
            updates.opened()
            assertEquals("silent, and what was known stays", good, updates.state.value)
            updates.checkNow()
            assertEquals(problem, updates.state.value.problem)
            assertEquals(now, updates.state.value.problemAtMs)
            assertEquals(good.newer, updates.state.value.newer)
            github.failure = null
            updates.checkNow()
            assertNull(updates.state.value.problem)
            now = good.checkedAtMs
            updates.checkNow()
        }
        for (strange in listOf("", "null", "{}", "\"text\"", "[1]", "[{}]", "[{\"tag_name\":7}]", "<html>", "[".repeat(200_000),
            "[" + " ".repeat(5_000_000) + "]")) {
            github.body = strange
            updates.checkNow()
            assertEquals(strange.take(20), UpdateProblem.Unreadable, updates.state.value.problem)
            assertEquals(good.newer, updates.state.value.newer)
        }
    }

    @Test fun aTapDuringAnAutomaticCheckIsAnswered() = runBlocking<Unit> {
        github.releases += Entry("v1.1.0", kinds("fixes"))
        for (failure in listOf(null, Answer.Unreachable)) {
            now += Updates.DAY_MS
            val arrived = java.util.concurrent.CountDownLatch(1)
            val goOn = java.util.concurrent.CountDownLatch(1)
            val slow = ReleaseSource { address, limit ->
                arrived.countDown()
                goOn.await()
                failure ?: github.get(address, limit)
            }
            val updates = Updates(preferences, slow, AppVersion.parse("1.0.0")!!, { connected }, { now })
            val automatic = launch(Dispatchers.IO) { updates.opened() }
            arrived.await()
            val asked = launch(Dispatchers.IO) { updates.checkNow() }
            withTimeout(5_000) { while (!updates.state.value.checking) delay(5) }
            goOn.countDown()
            automatic.join()
            asked.join()
            assertEquals(failure?.let { UpdateProblem.NoConnection }, updates.state.value.problem)
            assertEquals(false, updates.state.value.checking)
        }
    }

    @Test fun notNowHidesItUntilThereIsANewerVersion() = runBlocking<Unit> {
        github.releases += Entry("v1.1.0", kinds("fixes"))
        val updates = updates()
        updates.opened()
        assertEquals("1.1.0", updates.state.value.notice!!.version.toString())
        updates.notNow()
        assertNull(updates.state.value.notice)
        now += Updates.DAY_MS
        val later = updates()
        later.opened()
        assertNull("also after a restart and another check", later.state.value.notice)
        assertEquals("Settings still shows it", listOf("1.1.0"), versions(later.state.value))
        github.releases.add(0, Entry("v1.1.1", kinds("fixes")))
        now += Updates.DAY_MS
        later.opened()
        assertEquals("1.1.1", later.state.value.notice!!.version.toString())
        assertNull("gone once it is installed", updates("1.1.1").state.value.notice)
        later.setAutomatic(false)
        assertNull(later.state.value.notice)
    }

    @Test fun allPagesAreReadAndTheChoicesAreKept() = runBlocking<Unit> {
        repeat(65) { github.releases += Entry("v1.0.${65 - it}", kinds("fixes")) }
        github.releases[64] = Entry("v1.0.1", kinds("security"))
        val updates = updates()
        updates.setWanted(Major, false)
        updates.checkNow()
        assertEquals(65, updates.state.value.newer.size)
        assertEquals(3, github.asked.count { "api.github.com" in it })
        assertEquals("a bounded number of small files", 30, github.asked.count { "update.json" in it })
        assertEquals("what was not looked at counts as everything", ALL_KINDS, updates.state.value.kinds)
        assertEquals(updates.state.value, updates().state.value)
        assertEquals(setOf(Security, Fixes, Features), updates().state.value.wanted)
    }

    @Test fun onlyGithubIsEverAsked() {
        for (good in listOf(Repository.list(1), Repository.kinds("v1.0.0"), "https://release-assets.githubusercontent.com/a?b=c")) {
            assertTrue(good, GithubSource.allowed(URL(good)))
        }
        for (bad in listOf("http://github.com/x", "https://github.com.evil.example/", "https://evilgithubusercontent.com/",
            "https://user@github.com/", "https://github.com:8443/", "https://example.org/")) {
            assertFalse(bad, GithubSource.allowed(URL(bad)))
        }
        assertEquals(Answer.Unreachable, GithubSource().get("https://example.org/", 10))
    }
}
