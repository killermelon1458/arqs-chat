package us.voidpoint.arqs.chat.svg

import android.app.ActivityManager
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.voidpoint.arqs.chat.BuildConfig

/** The isolated process on a real Android, with drawings that are made here. */
@RunWith(AndroidJUnit4::class)
class SvgDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val drawer = SvgDrawer(context)

    private fun note(text: String) =
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\n$text") })

    private fun draw(what: String, file: ByteArray, ask: SvgAsk = SvgAsk(1024)) = runBlocking {
        val start = SystemClock.elapsedRealtime()
        drawer.draw(file, ask).also {
            val took = SystemClock.elapsedRealtime() - start
            note("$what: ${it?.let { drawn -> "${drawn.width}x${drawn.height}" } ?: "not drawn"}, $took ms")
            assertTrue("$what took $took ms", took < 13_000)
        }
    }

    @Test fun drawsAndSurvivesHarmfulFiles() {
        assumeTrue(BuildConfig.SVG)
        val plain = draw("plain", SvgSamples.plain)!!
        assertEquals(1024 to 512, plain.width to plain.height)
        assertEquals(android.graphics.Color.RED, plain.getPixel(200, 200))
        assertNotNull(draw("rich", SvgSamples.rich))
        assertNotNull(draw("icon", SvgSamples.icon))
        assertNotNull(draw("part", SvgSamples.rich, SvgAsk(0, SvgPart(.2f, .2f, .3f, .4f, 1080, 2000))))
        assertNotNull(draw("huge canvas", SvgSamples.hugeCanvas, SvgAsk(2048)))
        assertNotNull(draw("20000 elements", SvgSamples.many(20_000)))
        assertNull(draw("deep nesting", SvgSamples.nested(200_000)))
        assertNull(draw("entities", SvgSamples.entities))
        assertNull(draw("outside entity", SvgSamples.outsideEntity))
        SvgSamples.outside.forEach { (what, file) -> assertNull(what, draw("outside $what", file)) }
        SvgSamples.broken.forEach { (what, file) -> assertNull(what, draw("broken $what", file)) }
        assertNull(draw("huge picture", SvgSamples.hugePicture))
        assertNull(draw("many layers", SvgSamples.manyLayers))
        draw("refers to itself", SvgSamples.refersToItself)
        draw("pattern of itself", SvgSamples.patternOfItself)
        draw("clip of itself", SvgSamples.clipOfItself)

        assertNull(draw("many references", SvgSamples.manyReferences))
        val start = SystemClock.elapsedRealtime()
        assertNull(draw("the same again", SvgSamples.manyReferences))
        assertTrue("it is not tried again", SystemClock.elapsedRealtime() - start < 1_000)
        assertNull("another size is tried by itself", draw("smaller", SvgSamples.manyReferences, SvgAsk(256)))
        assertNotNull("a new process draws the next one", draw("after that", SvgSamples.plain))
        // One file right after the other, as in a chat with many drawings.
        repeat(12) { n -> assertNotNull("drawing $n of many", draw("one of many", SvgSamples.svg("<rect width=\"${n + 1}\" height=\"9\"/>"))) }
        val own = context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty().map { it.processName }
        note("processes seen: $own")
    }
}
