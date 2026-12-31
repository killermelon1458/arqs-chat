package us.voidpoint.arqs.chat.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import us.voidpoint.arqs.chat.contract.ConversationId
import us.voidpoint.arqs.chat.contract.Direction
import us.voidpoint.arqs.chat.contract.MessageId
import us.voidpoint.arqs.chat.ui.logic.Part

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class LargePicturesTest {
    @get:Rule val folder = TemporaryFolder()
    private val root by lazy { folder.newFolder("kept") }

    /** Soft colours that tell every place apart. */
    private fun picture(width: Int = 2300, height: Int = 1700): ByteArray {
        val pixels = IntArray(width * height) { Color.rgb(it % width * 255 / width, it / width * 255 / height, 90) }
        return ByteArrayOutputStream().also {
            Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 92, it)
        }.toByteArray()
    }

    private inner class Stored(bytes: ByteArray = picture()) {
        val key = PhotoKey(ConversationId(UUID.randomUUID()), MessageId(UUID.randomUUID()), Direction.Incoming)
        val file = folder.newFile().apply { writeBytes(bytes) }
        val kept = File(root, file.name)
        val photo get() = if (file.exists()) StoredPhoto(file, null, kept) else null
    }

    private fun pictures(vararg all: Stored, free: Long = Long.MAX_VALUE, most: Long = Long.MAX_VALUE, onDone: (PhotoKey) -> Unit = {}, onWork: () -> Unit = {}) =
        LargePictures(root, { key -> all.find { it.key == key }?.photo }, onWork, onDone, { free }, most) { file ->
            if (file.length() < 1000) null else LargePicture.Offer(2300, 1700, 50_000)
        }

    private suspend inline fun <reified T : LargeState> LargePictures.wait(key: PhotoKey): T =
        withTimeout(30_000) { states.first { it[key] is T }[key] as T }

    @Test fun anyPartIsShownAsItIs() {
        val one = Stored()
        LargePicture.prepare(one.file, one.kept, { true }, {})
        assertEquals(listOf("large"), one.kept.list()!!.toList())
        LargePicture.open(one.file, one.kept)!!.use { picture ->
            assertEquals(2300 to 1700, picture.size.width to picture.size.height)
            val whole = picture.whole(1024)!!
            assertEquals(575 to 425, whole.width to whole.height)
            fun check(bitmap: Bitmap, x: Int, y: Int, across: Float, down: Float) {
                val color = bitmap.getPixel(x, y)
                assertTrue("$x $y ${Color.red(color)} for ${across * 255}", abs(Color.red(color) - across * 255) < 6)
                assertTrue("$x $y ${Color.green(color)} for ${down * 255}", abs(Color.green(color) - down * 255) < 6)
            }
            for (at in listOf(0f, .3f, .5f, .99f)) check(whole, (at * 575).toInt(), (at * 425).toInt(), at, at)
            // Full detail, half of it, and the kept copy, across the edges of tiles.
            for ((part, side) in listOf(Part(.2f, .3f, .4f, .5f) to 460, Part(.1f, .1f, .9f, .9f) to 900, Part(0f, 0f, 1f, 1f) to 500)) {
                val seen = picture.part(part, side, side)!!
                assertTrue("${seen.width}", seen.width <= side && seen.height <= side && maxOf(seen.width, seen.height) > side * .7)
                for (at in listOf(0.01f, .37f, .5f, .98f)) check(
                    seen, (at * seen.width).toInt(), (at * seen.height).toInt(),
                    part.left + at * (part.right - part.left), part.top + at * (part.bottom - part.top),
                )
            }
        }
        // Of no use with another file, or when it is damaged.
        val other = Stored(picture(1200, 1100))
        assertNull(LargePicture.open(other.file, one.kept))
        assertTrue(one.kept.list()!!.isEmpty())
        File(one.kept, "large").writeBytes(ByteArray(500) { 7 })
        assertNull(LargePicture.open(one.file, one.kept))
    }

    @Test fun itIsPreparedOnlyWhenAskedForAndFreedAgain() = runBlocking {
        val one = Stored()
        val done = mutableListOf<PhotoKey>()
        var started = 0
        val all = pictures(one, onDone = { done += it }, onWork = { started++ })
        all.look(one.key)
        assertEquals(LargeState.Offered(2300, 1700, 50_000), all.states.value[one.key])
        assertFalse(one.kept.exists())

        all.prepare(one.key)
        all.prepare(one.key)
        assertEquals("one tap is one work", 1, started)
        val ready = all.wait<LargeState.Ready>(one.key)
        assertEquals(File(one.kept, "large").length(), ready.bytes)
        withTimeout(5_000) { all.total.first { it == ready.bytes } }
        assertTrue(File(one.kept, "preview").isFile)
        assertNotNull(preview(one.photo!!))

        // Another start of the app finds it at once.
        val again = pictures(one)
        again.look(one.key)
        assertEquals(ready, again.states.value[one.key])

        again.free(one.key)
        again.wait<LargeState.Offered>(one.key)
        assertEquals("the small one stays", listOf("preview"), one.kept.list()!!.toList())
        assertTrue(one.file.exists())
        assertEquals(listOf(one.key), done)
    }

    @Test fun cancelingFailingAndDeletingLeaveNothing() = runBlocking {
        val one = Stored(); val broken = Stored(picture().let { it.copyOf(it.size / 2) }); val gone = Stored()
        val all = pictures(one, broken, gone)
        for (each in listOf(one, broken, gone)) all.look(each.key)
        all.prepare(broken.key)
        all.prepare(one.key)
        all.prepare(gone.key)
        all.cancel(one.key)
        gone.file.delete()
        withTimeout(30_000) { all.states.first { it[broken.key] == null && it[gone.key] == null && it[one.key] is LargeState.Offered } }
        for (each in listOf(one, broken, gone)) assertTrue("${each.kept.list()?.toList()}", each.kept.list().isNullOrEmpty())
        all.look(broken.key)
        assertNull("stays a file", all.states.value[broken.key])
        // Canceled ones can be asked for again.
        all.prepare(one.key)
        all.wait<LargeState.Ready>(one.key)
        Unit
    }

    @Test fun anAppThatEndedInTheMiddleLeavesNothing() = runBlocking {
        val one = Stored()
        one.kept.mkdirs()
        val half = File(one.kept, "large.part").apply { writeBytes(ByteArray(5000)) }
        val all = pictures(one)
        withTimeout(5_000) { while (half.exists()) kotlinx.coroutines.delay(10) }
        all.look(one.key)
        assertTrue(all.states.value[one.key] is LargeState.Offered)
    }

    @Test fun withoutStorageItDoesNotStartAndOldOnesMakeRoom() = runBlocking {
        val one = Stored(); val two = Stored()
        val full = pictures(one, free = 10_000_000)
        full.look(one.key)
        full.prepare(one.key)
        assertTrue(full.states.value[one.key] is LargeState.Offered)

        val all = pictures(one, two, most = 60_000)
        all.look(one.key); all.look(two.key)
        all.prepare(one.key)
        all.wait<LargeState.Ready>(one.key)
        all.prepare(two.key)
        all.wait<LargeState.Ready>(two.key)
        all.wait<LargeState.Offered>(one.key)
        assertEquals(listOf("preview"), one.kept.list()!!.toList())

        all.freeAll()
        all.wait<LargeState.Offered>(two.key)
        withTimeout(5_000) { all.total.first { it == 0L } }
        Unit
    }

    @Test fun theNextOneInTheQueueNeedsItsOwnRoom() = runBlocking {
        val one = Stored(); val two = Stored()
        val estimate = 50_000L
        var free = 200L * 1024 * 1024 + estimate
        val all = LargePictures(root, { key -> listOf(one, two).first { it.key == key }.photo }, onDone = { free -= 1 }, free = { free }) {
            LargePicture.Offer(2300, 1700, estimate)
        }
        val notices = mutableListOf<String>()
        val listening = launch(Dispatchers.Unconfined) { all.notices.collect { text: String -> notices.add(text) } }
        all.look(one.key); all.look(two.key)
        all.prepare(one.key); all.prepare(two.key)
        all.wait<LargeState.Ready>(one.key)
        all.wait<LargeState.Offered>(two.key)
        withTimeout(5_000) { while (notices.isEmpty()) delay(10) }
        listening.cancel()
        assertTrue(notices.single(), notices.single().startsWith("There is not enough free storage"))
        assertFalse(File(two.kept, "large").exists())
    }

    @Test fun aFileIsLookedAtOnceAndNeverByWhoeverShowsTheChat() = runBlocking {
        val other = Stored()
        val threads = mutableListOf<Thread>()
        val all = LargePictures(root, { _ -> other.photo }) { _ -> threads += Thread.currentThread(); null }
        repeat(3) { all.look(other.key) }
        assertEquals(1, threads.size)
        assertTrue(threads.single() !== Thread.currentThread())
    }

    @Test fun aPreviewThatDoesNotFitIsNotKept() {
        val made = Bitmap.createBitmap(1024, 700, Bitmap.Config.ARGB_8888)
        val to = File(folder.root, "preview")
        val part = File(folder.root, "preview.part")
        // Stands for a storage that is full.
        java.nio.file.Files.createSymbolicLink(part.toPath(), java.nio.file.Paths.get("/dev/full"))
        runCatching { write(made, Bitmap.CompressFormat.PNG, part, to) }
        assertFalse(to.exists())
        assertFalse(part.exists())
        write(made, Bitmap.CompressFormat.JPEG, part, to)
        assertTrue(to.length() > 0)
    }
}
