package us.voidpoint.arqs.chat.runtime.platform

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.job.JobScheduler
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.w3c.dom.Element
import us.voidpoint.arqs.chat.runtime.platform.harness.Network
import us.voidpoint.arqs.chat.runtime.platform.harness.Node
import us.voidpoint.arqs.chat.runtime.platform.harness.connect

private const val ANDROID = "http://schemas.android.com/apk/res/android"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class PlatformPrivacyTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val network = Network()
    private val nodes = mutableListOf<Node>()

    private fun connected(): Pair<Node, Node> {
        val alice = Node(network).also { nodes += it }
        val bob = Node(network).also { nodes += it }
        connect(alice, bob)
        return alice to bob
    }

    private suspend fun deliver(from: Node, to: Node, text: String) {
        from.send(to, text)
        from.runtime.drain()
        to.runtime.receive(0)
    }

    @After fun tearDown() {
        nodes.forEach { it.close() }
        AndroidWorkScheduler.running.clear()
    }

    @Test
    fun aMessageIsAnnouncedOnceAcrossRestarts() = runBlocking {
        val (alice, bob) = connected()
        deliver(alice, bob, "once")
        bob.runtime.sync()
        bob.restart()
        bob.runtime.sync()
        assertEquals(listOf("once"), bob.sink.posted.map { it.text })
        assertEquals("Peer name", bob.sink.posted.single().title)
    }

    @Test
    fun previewsOffHidesNameAndText() = runBlocking {
        val (alice, bob) = connected()
        val installation = bob.chat.installation()!!
        bob.chat.installationDao().updateInstallation(installation.copy(notificationPreviews = false))
        deliver(alice, bob, "secret")
        val notice = bob.sink.posted.single()
        assertNull(notice.title)
        assertNull(notice.text)
    }

    @Test
    fun mutedAndVisibleConversationsStayQuietAndBlockingCancels() = runBlocking {
        val (alice, bob) = connected()
        val conversation = bob.conversationId(alice).toString()
        bob.runtime.lifecycle.setMuted(bob.contactId(alice), true)
        deliver(alice, bob, "muted")
        bob.runtime.lifecycle.setMuted(bob.contactId(alice), false)
        bob.runtime.maintain()
        assertTrue("unmuting announces nothing old", bob.sink.posted.isEmpty())

        bob.runtime.notifications.visibleConversationId = conversation
        deliver(alice, bob, "on screen")
        assertTrue(bob.sink.posted.isEmpty())

        bob.runtime.notifications.visibleConversationId = null
        deliver(alice, bob, "away")
        assertEquals(setOf(conversation), bob.sink.shown())
        bob.runtime.lifecycle.setBlocked(bob.contactId(alice), true)
        bob.runtime.maintain()
        assertTrue(bob.sink.shown().isEmpty())
    }

    @Test
    fun thePublicVersionCarriesNoContentAndDisabledNotificationsPostNothing() {
        val manager = context.getSystemService(NotificationManager::class.java)
        val sink = AndroidNotificationSink(context)
        sink.post(ConversationNotice("conversation", "Alice", "secret text", 2))
        val posted = shadowOf(manager).allNotifications.single()
        assertEquals(Notification.VISIBILITY_PRIVATE, posted.visibility)
        assertEquals("New message", posted.publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertNull(posted.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertEquals(setOf("conversation"), sink.shown())
        sink.cancel("conversation")
        assertTrue(sink.shown().isEmpty())

        shadowOf(manager).setNotificationsEnabled(false)
        sink.post(ConversationNotice("conversation", "Alice", "secret text", 2))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    @Test
    fun jobsNeedANetworkPersistAndNeverReplaceTheRunningOne() {
        val jobs = context.getSystemService(JobScheduler::class.java)
        val scheduler = AndroidWorkScheduler(context)
        scheduler.ensurePeriodic()
        scheduler.ensurePeriodic()
        scheduler.scheduleIn(60_000)
        scheduler.scheduleIn(90_000)
        val pending = jobs.allPendingJobs.associateBy { it.id }
        assertEquals(setOf(AndroidWorkScheduler.PERIODIC, AndroidWorkScheduler.DUE), pending.keys)
        assertEquals(90_000, pending.getValue(AndroidWorkScheduler.DUE).minLatencyMillis)
        assertTrue(pending.values.all { it.isPersisted && it.networkType != 0 })

        AndroidWorkScheduler.running += AndroidWorkScheduler.DUE
        scheduler.scheduleIn(30_000)
        assertEquals(
            setOf(AndroidWorkScheduler.PERIODIC, AndroidWorkScheduler.DUE, AndroidWorkScheduler.DUE_ALTERNATE),
            jobs.allPendingJobs.map { it.id }.toSet(),
        )
        scheduler.cancel()
        assertTrue(jobs.allPendingJobs.isEmpty())
    }

    @Test
    fun aJobRunsOneSyncOfTheProcessRuntime() {
        val (alice, bob) = connected()
        alice.send(bob, "from a job")
        val service = Robolectric.buildService(ChatSyncJobService::class.java).create().get()
        val done = CountDownLatch(1)
        var retry = true
        service.run(AndroidWorkScheduler.DUE, object : ChatRuntimeOwner {
            override fun chatRuntime() = alice.runtime
        }) {
            retry = it
            done.countDown()
        }
        assertTrue(done.await(30, TimeUnit.SECONDS))
        assertFalse(retry)
        assertEquals(1, alice.submitted.size)
        assertTrue(AndroidWorkScheduler.running.isEmpty())
    }

    @Test
    fun manifestDeclaresOnlyTheNeededPermissionsAndAProtectedJobService() {
        val manifest = parse("src/main/AndroidManifest.xml")
        assertEquals(
            setOf("INTERNET", "ACCESS_NETWORK_STATE", "RECEIVE_BOOT_COMPLETED", "POST_NOTIFICATIONS"),
            elements(manifest, "uses-permission")
                .map { it.getAttributeNS(ANDROID, "name").removePrefix("android.permission.") }.toSet(),
        )
        val service = elements(manifest, "service").single()
        assertEquals(ChatSyncJobService::class.java.name, service.getAttributeNS(ANDROID, "name"))
        assertEquals("false", service.getAttributeNS(ANDROID, "exported"))
        assertEquals("android.permission.BIND_JOB_SERVICE", service.getAttributeNS(ANDROID, "permission"))
        val application = elements(manifest, "application").single()
        assertEquals("@xml/arqs_chat_data_extraction_rules", application.getAttributeNS(ANDROID, "dataExtractionRules"))
        assertEquals("@xml/arqs_chat_full_backup_content", application.getAttributeNS(ANDROID, "fullBackupContent"))
    }

    @Test
    fun backupAndDeviceTransferExcludeEveryAppDomain() {
        val domains = setOf(
            "root", "file", "database", "sharedpref", "external",
            "device_root", "device_file", "device_database", "device_sharedpref",
        )
        val modern = parse("src/main/res/xml/arqs_chat_data_extraction_rules.xml")
        val legacy = parse("src/main/res/xml/arqs_chat_full_backup_content.xml")
        val sections = listOf("cloud-backup", "device-transfer").map { elements(modern, it).single() } + legacy
        for (section in sections) {
            val excluded = elements(section, "exclude")
            assertEquals(domains, excluded.map { it.getAttribute("domain") }.toSet())
            assertTrue(excluded.all { it.getAttribute("path") == "." })
            assertTrue(elements(section, "include").isEmpty())
        }
    }

    private fun parse(path: String): Element = DocumentBuilderFactory.newInstance()
        .apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(File(path)).documentElement

    private fun elements(root: Element, name: String): List<Element> =
        root.getElementsByTagName(name).let { list -> (0 until list.length).map { list.item(it) as Element } }
}
