package us.voidpoint.arqs.chat.ui

import android.os.Bundle
import android.os.Debug
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import us.voidpoint.arqs.chat.ui.logic.Part

/** With real very large pictures in the cache folder "lab": times, memory and what is kept. Prints no content. */
class LargePictureDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val cache = instrumentation.targetContext.cacheDir

    private fun tell(line: String) = instrumentation.sendStatus(0, Bundle().apply { putString("lab", line) })

    private fun used(): Long = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPss / 1024L

    @Test fun veryLargePictures() {
        val files = File(cache, "lab").listFiles().orEmpty().filter { it.name.startsWith("huge") }.sorted()
        assumeTrue(files.isNotEmpty())
        for (file in files) {
            val kept = File(cache, "large-test").apply { deleteRecursively() }
            val looked = System.nanoTime()
            val offer = LargePicture.offer(file)
            tell("${file.name}: looked at in ${(System.nanoTime() - looked) / 1_000_000} ms, " + (offer?.let { "${it.width}x${it.height}, about ${it.estimate / 1_000_000} MB" } ?: "stays a file"))
            if (offer == null) continue
            val before = used()
            var most = before
            val running = AtomicBoolean(true)
            val watch = thread { while (running.get()) { most = maxOf(most, used()); Thread.sleep(200) } }
            var steps = 0
            val start = System.nanoTime()
            LargePicture.prepare(file, kept, { true }) { steps++ }
            val took = (System.nanoTime() - start) / 1_000_000
            running.set(false); watch.join()
            tell("${file.name}: ready after $took ms, $steps steps, takes ${File(kept, "large").length() / 1_000_000} MB, at most ${most - before} MB more memory")
            val opening = System.nanoTime()
            LargePicture.open(file, kept)!!.use { picture ->
                val whole = picture.whole(4096)!!
                tell("${file.name}: opened in ${(System.nanoTime() - opening) / 1_000_000} ms as ${whole.width}x${whole.height}")
                val side = instrumentation.targetContext.resources.displayMetrics.heightPixels
                val shape = picture.size.height.toFloat() / picture.size.width
                for (enlarged in listOf(2, 4, 8, 16, 40)) for (at in listOf(0f, .5f, 1f)) {
                    val wide = 1f / enlarged
                    val left = at * (1 - wide)
                    val again = System.nanoTime()
                    val part = picture.part(Part(left, left, left + wide, left + wide), side, (side * shape).toInt())
                    assertNotNull("$enlarged", part)
                    tell("${file.name}: $enlarged times at $at in ${(System.nanoTime() - again) / 1_000_000} ms, ${part!!.width}x${part.height}")
                    // Nothing is left empty.
                    for (x in 0..9) for (y in 0..9) assertEquals("$enlarged $at $x $y", 255, part.getPixel(x * (part.width - 1) / 9, y * (part.height - 1) / 9) ushr 24)
                }
            }
            // Canceled in the middle, nothing stays.
            val other = File(cache, "large-stopped").apply { deleteRecursively() }
            var asked = 0
            val stopping = System.nanoTime()
            val stopped = runCatching { LargePicture.prepare(file, other, { ++asked < 500 }) {} }
            assertTrue(stopped.isFailure && other.list().isNullOrEmpty())
            tell("${file.name}: canceled after ${(System.nanoTime() - stopping) / 1_000_000} ms")
            kept.deleteRecursively(); other.deleteRecursively()
        }
    }
}
