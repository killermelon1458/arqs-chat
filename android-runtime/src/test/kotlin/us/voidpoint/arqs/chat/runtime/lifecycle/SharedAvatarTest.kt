package us.voidpoint.arqs.chat.runtime.lifecycle

import android.graphics.Bitmap
import android.graphics.Bitmap.CompressFormat.JPEG
import android.graphics.Bitmap.CompressFormat.PNG
import android.graphics.Bitmap.Config.ARGB_8888
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedAvatarTest {

    private val GENEROUS_BYTES = 100_000

    private fun png(width: Int, height: Int): ByteArray =
        ByteArrayOutputStream().use { out ->
            Bitmap.createBitmap(width, height, ARGB_8888).compress(PNG, 100, out)
            out.toByteArray()
        }

    private fun jpeg(width: Int, height: Int): ByteArray =
        ByteArrayOutputStream().use { out ->
            Bitmap.createBitmap(width, height, ARGB_8888).compress(JPEG, 90, out)
            out.toByteArray()
        }

    private fun prepare(source: ByteArray, maxBytes: Int = GENEROUS_BYTES): ByteArray? =
        prepareSharedAvatar(source, maxBytes)

    private fun sizeOf(bytes: ByteArray): Pair<Int, Int> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        return options.outWidth to options.outHeight
    }

    @Test fun largeImageIsBoundedTo512() {
        val result = prepare(png(1024, 1024)) ?: throw AssertionError("expected an avatar")
        val (width, height) = sizeOf(result)
        assertTrue(maxOf(width, height) <= 512)
        assertTrue(result.size <= GENEROUS_BYTES)
    }

    @Test fun smallImageIsNotUpscaled() {
        val result = prepare(png(64, 32)) ?: throw AssertionError("expected an avatar")
        val (width, height) = sizeOf(result)
        assertEquals(64, width)
        assertEquals(32, height)
    }

    @Test fun nonImageBytesAreRejected() {
        assertNull(prepare(byteArrayOf(1, 2, 3)))
    }

    @Test fun sourceSideOver4096IsRejected() {
        assertNull(prepare(png(4097, 1)))
    }

    @Test fun tightMaxBytesIsRespectedOrNull() {
        val result = prepare(png(64, 32), 10)
        assertTrue(result == null || result.size <= 10)
    }

    // EXIF orientation and removal need a real ExifInterface; see SharedAvatarDeviceTest.
}
