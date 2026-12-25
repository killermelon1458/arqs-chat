package us.voidpoint.arqs.chat.runtime.lifecycle

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The parts of [prepareSharedAvatar] that need the device's own EXIF reader and writer. */
@RunWith(AndroidJUnit4::class)
class SharedAvatarDeviceTest {
    @Test fun rotatesByExifAndCarriesNoMetadataOver() {
        val directory = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("avatar", ".jpg", directory)
        val source = try {
            file.outputStream().use {
                Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 90, it)
            }
            ExifInterface(file.path).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                setAttribute(ExifInterface.TAG_GPS_LATITUDE, "41/1,52/1,0/1")
                setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
                setAttribute(ExifInterface.TAG_MAKE, "arqs-secret-camera")
                saveAttributes()
            }
            file.readBytes()
        } finally {
            file.delete()
        }
        assertTrue(source.toString(Charsets.ISO_8859_1).contains("arqs-secret-camera"))

        val result = prepareSharedAvatar(source, 100_000)

        assertNotNull(result)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(result!!, 0, result.size, bounds)
        assertEquals(100 to 200, bounds.outWidth to bounds.outHeight)
        val text = result.toString(Charsets.ISO_8859_1)
        assertFalse(text.contains("arqs-secret-camera"))
        assertFalse(text.contains("Exif"))
    }
}
