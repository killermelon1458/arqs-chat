package us.voidpoint.arqs.chat.svg

import android.app.Application
import android.content.ComponentName
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import us.voidpoint.arqs.chat.contract.*
import us.voidpoint.arqs.chat.ui.AppViewModel
import us.voidpoint.arqs.chat.ui.PhotoKey

/** Reproductions of findings of the third pass of the review before release 1. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class ReviewSvgTest {
    private val before = Svg.drawer
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val name = ComponentName(app, SvgService::class.java)

    @After fun tearDown() {
        Svg.drawer = before
        scope.cancel()
    }

    private fun picture(side: Int = 8) = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)

    /** Stands in for the service's process, and answers each request with [answer]. */
    private fun service(answer: () -> android.os.Parcelable?) = shadowOf(app).setComponentNameAndServiceForBindService(
        name,
        Messenger(Handler(Looper.getMainLooper()) { request ->
            @Suppress("DEPRECATION")
            request.data.getParcelable<ParcelFileDescriptor>("file")?.close()
            request.replyTo.send(Message.obtain().apply { data = Bundle().apply { putParcelable("picture", answer()) } })
            true
        }).binder,
    )

    private fun SvgDrawer.drawn(bytes: ByteArray): Bitmap? {
        val result = scope.async { draw(bytes, SvgAsk(100)) }
        val end = System.nanoTime() + 20_000_000_000
        while (!result.isCompleted) {
            check(System.nanoTime() < end) { "no answer" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        return runBlocking { result.await() }
    }

    /** A drawing takes up to 5 seconds, or 12 with a process that hangs. Photos of any chat wait behind it. */
    @Test fun aSlowDrawingDoesNotHoldUpOrdinaryPhotos() = photoBeside(slow = true)

    /** The same with a drawing that is refused at once, to show that nothing else in the test holds the photo up. */
    @Test fun aQuickDrawingHoldsUpNothing() = photoBeside(slow = false)

    private fun photoBeside(slow: Boolean) = runBlocking<Unit> {
        val drawing = PhotoKey(ConversationId(UUID.randomUUID()), MessageId(UUID.randomUUID()), Direction.Incoming)
        val photo = drawing.copy(message = MessageId(UUID.randomUUID()))
        val png = java.io.ByteArrayOutputStream().also { picture().compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val engine = object : ChatEngine by ScenarioEngine() {
            override suspend fun fileBytes(conversation: ConversationId, message: MessageId, direction: Direction) =
                if (message == drawing.message) SvgSamples.plain else png
        }
        val begun = CompletableDeferred<Unit>()
        Svg.drawer = { _, _ -> begun.complete(Unit); if (slow) delay(60_000); null }
        val model = AppViewModel(engine)
        scope.launch { model.photos.get(drawing) }
        begun.await()
        assertNotNull("the photo is shown meanwhile", withTimeoutOrNull(5_000) { scope.async { model.photos.get(photo) }.await() })
    }

    /** Android may end the idle process at any time, above all while the app is in the background. */
    @Test fun aGoodDrawingIsShownAlthoughTheIdleProcessEnded() {
        service { picture() }
        val drawer = SvgDrawer(app)
        assertNotNull(drawer.drawn(SvgSamples.plain))
        val link = shadowOf(app).boundServiceConnections.single()
        link.onServiceDisconnected(name)
        val icon = drawer.drawn(SvgSamples.icon)
        val again = drawer.drawn(SvgSamples.icon)
        assertNotNull("at the latest the second time (first try: $icon)", again)
    }

    /** What a process that a file has taken over may answer: something else than a picture. */
    @Test fun anAnswerThatIsNoPictureIsNotShownAndThrowsNothing() {
        service { android.graphics.Rect(0, 0, 8, 8) }
        assertNull(SvgDrawer(app).drawn(SvgSamples.plain))
    }

    /** The library keeps collecting the text of a style element after an element inside it. */
    @Test fun aReferenceBehindAnElementInsideAStyleIsRefusedToo() {
        fun draw(inside: String) = SvgDrawing.draw(SvgSamples.svg(inside), SvgAsk(50))
        val import = "@import url(https://example.org/a.css);"
        assertNull(draw("<style>$import</style>"))
        assertNull("behind an element", draw("<style>a{}<b/>$import</style>"))
        assertNull("in two pieces", draw("<style>@im<![CDATA[port url(https://example.org/a.css);]]></style>"))
    }
}
