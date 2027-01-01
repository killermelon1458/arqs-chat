package us.voidpoint.arqs.chat.ui

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import us.voidpoint.arqs.chat.MainActivity
import us.voidpoint.arqs.chat.ShareInto
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.Screen
import us.voidpoint.arqs.chat.ui.logic.Shared
import us.voidpoint.arqs.chat.ui.logic.decode
import us.voidpoint.arqs.chat.ui.logic.encode

/** Files of another app, by name. */
class OtherApp : ContentProvider() {
    override fun onCreate() = true
    private fun file(uri: Uri) = File(context!!.cacheDir, "other-" + uri.lastPathSegment)
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(file(uri).takeIf { it.isFile } ?: throw FileNotFoundException(), ParcelFileDescriptor.MODE_READ_ONLY)
    override fun getType(uri: Uri) = types[uri.lastPathSegment]
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor =
        MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf<Any?>(uri.lastPathSegment, null)) }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0

    companion object {
        val types = mutableMapOf<String?, String>()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h900dp-xhdpi")
class ShareTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun person(name: String, trust: Trust = Trust.Verified) = ContactView(
        ContactId(UUID.nameUUIDFromBytes(name.toByteArray())), ConversationId(UUID.nameUUIDFromBytes("c$name".toByteArray())),
        name, null, null, name.first().lowercase().repeat(64), trust, Route.Active, null, false, false,
    )

    private val group = GroupView(
        ConversationId(UUID(0, 9)), "Trip", null, GroupState.Active, false, emptyList(), null, false, false, 0,
        canSend = true, updatedAt = Instant.EPOCH,
    )

    private inner class Engine(
        base: ScenarioEngine = ScenarioEngine(
            contacts = listOf(person("Sam"), person("Kim"), person("Old", Trust.Revoked)), groups = listOf(group), groupsAvailable = true,
        ),
    ) : ChatEngine by base {
        val sent = mutableListOf<SendFile>()
        val contents = mutableListOf<ByteArray>()
        var refuseAfter = Int.MAX_VALUE
        override val conversations = MutableStateFlow(base.conversations.value.map { it.copy(acceptsFiles = it.title != "Kim") })
        override suspend fun fileAllowance(conversation: ConversationId, name: String, mediaType: String): Admission<FileAllowance> =
            Admission.Accepted(FileAllowance(1_000_000, FileLimitCause.Storage))
        override suspend fun sendFile(action: SendFile): Admission<MessageId> {
            if (sent.size >= refuseAfter) return Admission.Rejected(ChatError(ErrorCode.RateLimited, true, NextAction.Retry))
            sent += action
            contents += action.source?.readBytes() ?: action.bytes
            return Admission.Accepted(MessageId(action.requestId))
        }
    }

    private val engine = Engine()
    private val model = AppViewModel(engine)

    @Before fun provider() {
        Robolectric.buildContentProvider(OtherApp::class.java).create("other.app.files")
    }

    private fun shared(name: String, content: ByteArray, type: String?): Uri {
        File(context.cacheDir, "other-$name").writeBytes(content)
        if (type != null) OtherApp.types[name] = type else OtherApp.types.remove(name)
        return Uri.parse("content://other.app.files/$name")
    }

    private fun jpeg(side: Int = 40): ByteArray = ByteArrayOutputStream().also {
        Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 90, it)
    }.toByteArray()

    /** The same JPEG with a comment, which stands for everything that is not the picture. */
    private fun ByteArray.withComment() = copyOf(2) + byteArrayOf(-1, 0xFE.toByte(), 0, 8) + "SECRET".toByteArray() + copyOfRange(2, size)

    private fun show() = compose.setContent {
        when (val screen = model.screen) {
            Screen.ShareTo -> ShareScreen(model)
            is Screen.Chat -> ChatScreen(model, screen)
            is Screen.Group -> GroupScreen(model, screen)
            else -> Unit
        }
    }

    /** The view model works on the main looper, which the test has to run. */
    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(10_000) {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        condition()
    }

    private fun waitReady(count: Int) = waitFor {
        model.attachments.values.flatten().let { items -> items.size == count && items.all { it.ready || it.error != null } }
    }

    @Test fun severalFilesWaitInTheChosenChatUntilSendIsTapped() {
        val photo = jpeg().withComment()
        val big = ByteArray(300_000) { it.toByte() }
        model.share(
            Shared(
                "Look",
                listOf(shared("a.jpg", photo, null), shared("b.zip", big, "application/zip"), shared("c.svg", "<svg/>".toByteArray(), "image/svg+xml")),
            ),
        )
        show()
        compose.onNodeWithText("Choose a chat for 3 files and text.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("This group cannot receive files now").assertIsDisplayed()
        compose.onNodeWithText("Trip").performClick()
        compose.onNodeWithText("Kim").performClick()
        compose.onNodeWithText("Old").performClick()
        assertEquals("those say why not and do nothing", Screen.ShareTo, model.screen)
        compose.onNodeWithText("Sam").performClick()
        waitReady(3)
        assertTrue(model.screen is Screen.Chat)
        assertNull(model.shared)
        assertTrue("nothing is sent yet", engine.sent.isEmpty())
        // Another app that ends or tidies up changes nothing now.
        context.cacheDir.listFiles()!!.filter { it.name.startsWith("other-") }.forEach { it.delete() }
        compose.onNodeWithText("3 files, ", substring = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("Send").performClick()
        waitFor { engine.sent.size == 3 }
        assertEquals(listOf("a.jpg", "b.zip", "c.svg"), engine.sent.map { it.name })
        assertEquals("the text goes first, once", listOf("Look", null, null), engine.sent.map { it.caption?.text })
        assertFalse("told from its content to be a photo", String(engine.contents[0], Charsets.ISO_8859_1).contains("SECRET"))
        assertTrue(engine.contents[1].contentEquals(big))
        waitFor { model.attachments.isEmpty() }
        assertTrue("no copy stays behind", File(context.cacheDir, "outgoing").listFiles().isNullOrEmpty())
        assertEquals("", model.composer(engine.conversations.value.first { it.title == "Sam" }.id).text)
    }

    @Test fun aRawPhotoIsOneWhateverTheOtherAppCallsIt() {
        // Two fields: where it was taken, and that it is a DNG.
        fun n(value: Int, size: Int) = ByteArray(size) { (value shr 8 * it).toByte() }
        val raw = "II*\u0000".toByteArray() + n(8, 4) + n(2, 2) +
            n(34853, 2) + n(4, 2) + n(1, 4) + n(38, 4) + n(50706, 2) + n(1, 2) + n(4, 4) + n(1, 4) + n(0, 4) +
            n(1, 2) + n(1, 2) + n(2, 2) + n(2, 4) + "N\u0000\u0000\u0000".toByteArray() + n(0, 4)
        model.share(Shared(null, listOf(
            shared("a.dng", raw, "application/octet-stream"), shared("b", raw, null),
            shared("c.CR3", ByteArray(50), "application/octet-stream"), shared("d.bin", ByteArray(50), "application/octet-stream"),
        )))
        show()
        compose.onNodeWithText("Sam").performClick()
        waitFor { model.attachments.values.flatten().let { items -> items.size == 4 && items.all { it.prepared || it.error != null } } }
        val (cleaned, unnamed, unknown, file) = model.attachments.values.flatten()
        for (item in listOf(cleaned, unnamed)) {
            assertTrue(item.photo && item.ready)
            assertEquals(raw.size, item.bytes!!.size)
            assertFalse("N" in String(item.bytes!!, Charsets.ISO_8859_1))
        }
        assertEquals("one that cannot be read is asked about", LocationLeft.Possible, unknown.location)
        assertFalse(unknown.ready)
        assertTrue(!file.photo && file.ready)
    }

    @Test fun whatCouldNotBeQueuedStays() {
        engine.refuseAfter = 1
        model.share(Shared(null, (1..3).map { shared("$it.txt", "$it".toByteArray(), "text/plain") }))
        show()
        compose.onNodeWithText("Sam").performClick()
        waitReady(3)
        compose.onAllNodesWithContentDescription("Remove attachment")[1].performClick()
        compose.onNodeWithContentDescription("Send").performClick()
        waitFor { model.message != null }
        assertEquals(listOf("1.txt"), engine.sent.map { it.name })
        assertEquals(listOf("3.txt"), model.attachments.values.single().map { it.name })
    }

    @Test fun aFileThatIsGoneOrTooLargeSaysSoAndHoldsSendingBack() {
        val gone = shared("gone.txt", ByteArray(1), "text/plain")
        File(context.cacheDir, "other-gone.txt").delete()
        model.share(Shared(null, listOf(gone, shared("large.bin", ByteArray(1_000_001), "a/b"))))
        show()
        compose.onNodeWithText("Sam").performClick()
        waitReady(2)
        assertEquals(listOf(true, true), model.attachments.values.single().map { it.error != null && !it.ready })
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        assertTrue(File(context.cacheDir, "outgoing").listFiles().isNullOrEmpty())
    }

    @Test fun textDoesNotReplaceAnUnsentMessageWithoutAsking() {
        val sam = engine.conversations.value.first { it.title == "Sam" }.id
        model.edit(sam, "half a thought", null)
        model.share(Shared("https://example.org/", emptyList()))
        show()
        compose.onNodeWithText("Sam").performClick()
        compose.onNodeWithText("An unsent message is waiting").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(Screen.ShareTo, model.screen)
        assertEquals("half a thought", model.composer(sam).text)
        compose.onNodeWithText("Sam").performClick()
        compose.onNodeWithText("Add below it").performClick()
        compose.waitForIdle()
        assertEquals("half a thought\nhttps://example.org/", model.composer(sam).text)
        model.share(Shared("new", emptyList()))
        compose.onNodeWithText("Sam").performClick()
        compose.onNodeWithText("Replace it").performClick()
        compose.waitForIdle()
        assertEquals("new", model.composer(sam).text)
    }

    @Test fun aGroupTakesText() {
        model.share(Shared("hello all", emptyList()))
        show()
        compose.onNodeWithText("Trip").performClick()
        compose.waitForIdle()
        assertEquals(Screen.Group(group.conversation), model.screen)
        assertEquals("hello all", model.composer(group.conversation).text)
    }

    @Test fun goingBackForgetsIt() {
        model.share(Shared("hello", emptyList()))
        show()
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(Screen.Conversations, model.screen)
        assertNull(model.shared)
        assertNull("nor is it there after the process ended", decode(encode(Screen.ShareTo)))
    }

    // What comes from other apps.

    private fun send(build: Intent.() -> Unit) = Intent(Intent.ACTION_SEND).apply(build)

    @Test fun theUsualFormsAreRead() {
        val a = Uri.parse("content://other.app.files/a")
        val b = Uri.parse("content://other.app.files/b")
        val one = ShareInto.read(context, send { putExtra(Intent.EXTRA_STREAM, a); putExtra(Intent.EXTRA_TEXT, "t") })!!
        assertEquals("t" to listOf(a), one.text to one.files)
        val several = ShareInto.read(
            context, Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(a, b, a)),
        )!!
        assertEquals(listOf(a, b), several.files)
        fun withText(add: Intent.() -> Unit) = ShareInto.read(
            context, Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(a, b)).apply(add),
        )!!.text
        assertEquals("one text", withText { putExtra(Intent.EXTRA_TEXT, "one text") })
        assertEquals("x\ny", withText { putCharSequenceArrayListExtra(Intent.EXTRA_TEXT, arrayListOf<CharSequence>("x", "y")) })
        val clip = ShareInto.read(context, send { clipData = ClipData.newRawUri("", a) })!!
        assertEquals(listOf(a), clip.files)
        val page = ShareInto.read(context, send { putExtra(Intent.EXTRA_SUBJECT, "Title"); putExtra(Intent.EXTRA_TEXT, "https://x.org") })!!
        assertEquals("https://x.org", page.text)
        assertEquals("Title", ShareInto.read(context, send { putExtra(Intent.EXTRA_SUBJECT, "Title") })!!.text)
        assertNull(ShareInto.read(context, send { putExtra(Intent.EXTRA_TEXT, "  ") }))
        assertNull(ShareInto.read(context, Intent(Intent.ACTION_VIEW, a)))
    }

    @Test fun addressesOfThisAppsOwnFilesAreRefused() {
        val own = context.packageName
        for (bad in listOf(
            "file:///data/data/$own/databases/chat.db", "content://$own.open/f-" + UUID.randomUUID(),
            "content://0@$own.open/f-" + UUID.randomUUID(), "content:///nothing", "https://example.org/a", "android.resource://$own/1",
        )) {
            val read = ShareInto.read(context, send { putExtra(Intent.EXTRA_STREAM, Uri.parse(bad)) })!!
            assertTrue(bad, read.files.isEmpty())
            assertNotNull(read.problem)
        }
    }

    /** Such as the test app beside the release app. */
    @Test fun anAppWithASimilarNameMayShare() {
        val uri = Uri.parse("content://${context.packageName}.debug.open/a")
        assertEquals(listOf(uri), ShareInto.read(context, send { putExtra(Intent.EXTRA_STREAM, uri) })!!.files)
    }

    @Test fun tooMuchIsRefused() {
        val many = ArrayList((0..ShareInto.MAX_FILES).map { Uri.parse("content://other.app.files/$it") })
        val read = ShareInto.read(context, Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, many))!!
        assertTrue(read.empty)
        assertNotNull(read.problem)
        assertTrue(ShareInto.read(context, send { putExtra(Intent.EXTRA_TEXT, "x".repeat(ShareInto.MAX_TEXT + 1)) })!!.empty)
        assertNull("something else than an address", ShareInto.read(context, send { putExtra(Intent.EXTRA_STREAM, Intent()) }))
    }

    @Test fun theAccessMovesOnToTheAppsOwnScreen() {
        ShareInto.take()
        val file = Uri.parse("content://other.app.files/a")
        val activity = Robolectric.buildActivity(
            ShareInto::class.java, send { putExtra(Intent.EXTRA_STREAM, file); putExtra("us.voidpoint.x", "y") },
        ).create().get()
        assertTrue(activity.isFinishing)
        val next = shadowOf(activity).nextStartedActivity
        assertEquals(MainActivity::class.java.name, next.component!!.className)
        assertEquals(file, next.clipData!!.getItemAt(0).uri)
        assertTrue(next.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertNull("nothing else goes along", next.extras)
        assertEquals(listOf(file), ShareInto.take()!!.files)
        assertNull("once", ShareInto.take())
    }
}
