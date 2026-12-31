package us.voidpoint.arqs.chat.ui

import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlin.concurrent.thread
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.logic.Screen

/** A chat with twenty large photos: how long until they are there, and how much memory that takes. Needs one in the cache folder "lab". */
class ManyPhotosDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun aChatWithTwentyLargePhotos() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val photo = File(instrumentation.targetContext.cacheDir, "lab").listFiles().orEmpty().firstOrNull()
        assumeTrue(photo != null)
        val kept = File(instrumentation.targetContext.cacheDir, "kept-test").apply { deleteRecursively() }
        val sam = ContactView(
            ContactId(UUID.randomUUID()), ConversationId(UUID.randomUUID()), "Sam", null, null, "a".repeat(64),
            Trust.Verified, Route.Active, null, false, false,
        )
        val messages = (1..20L).map {
            Message(
                MessageId(UUID.randomUUID()), Direction.Incoming, "photo.jpg", it, Instant.now().minusSeconds(4000 - it), null, null, null,
                attachment = Attachment("photo.jpg", "image/jpeg", photo!!.length(), true),
            )
        }
        val engine = object : ChatEngine by ScenarioEngine(contacts = listOf(sam), initialMessages = mapOf(sam.conversation to messages)) {
            override suspend fun file(conversation: ConversationId, message: MessageId, direction: Direction) = photo
            override suspend fun fileBytes(conversation: ConversationId, message: MessageId, direction: Direction) = photo!!.readBytes()
            override suspend fun kept(conversation: ConversationId, message: MessageId, direction: Direction) = File(kept, "${message.value}")
        }
        var model = AppViewModel(engine)
        var shown by mutableIntStateOf(0)
        compose.runOnUiThread { compose.activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        compose.setContent {
            key(shown) { MaterialTheme { ChatScreen(model, Screen.Chat(sam.conversation, sam.id)) } }
        }
        for (round in listOf("first time", "opened again")) {
            if (round != "first time") compose.runOnUiThread { model = AppViewModel(engine); shown++ }
            System.gc()
            fun used() = Debug.getNativeHeapAllocatedSize() + Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
            val before = used()
            var most = before
            var going = true
            val watch = thread { while (going) { most = maxOf(most, used()); Thread.sleep(5) } }
            val start = SystemClock.elapsedRealtime()
            fun photos() = compose.onAllNodesWithContentDescription("Received photo", useUnmergedTree = true).fetchSemanticsNodes().size
            compose.waitUntil(60_000) { photos() > 0 }
            val first = SystemClock.elapsedRealtime() - start
            for (index in 2..19 step 2) {
                compose.onNode(hasScrollToIndexAction()).performScrollToIndex(index)
                compose.waitUntil(60_000) { photos() > 1 }
            }
            val all = SystemClock.elapsedRealtime() - start
            going = false; watch.join()
            instrumentation.sendStatus(0, Bundle().apply { putString("lab", "$round: first photo after $first ms, scrolled through after $all ms, at most ${(most - before) shr 20} MB more") })
        }
        kept.deleteRecursively()
    }
}
