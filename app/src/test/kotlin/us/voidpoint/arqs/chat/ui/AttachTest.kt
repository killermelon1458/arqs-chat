package us.voidpoint.arqs.chat.ui

import org.junit.Assert.assertNull
import org.junit.Test

class AttachTest {
    /** Product rule: a photo is never compressed again, so a format that would need it is refused. */
    @Test fun aPhotoThatWouldNeedRecompressingIsRefused() {
        assertNull(cleanPhoto("GIF89a-pixels".toByteArray(), "a.gif", "image/gif"))
        assertNull(cleanPhoto(byteArrayOf(0, 0, 0, 24) + "ftypheic".toByteArray(), "a.heic", "image/heic"))
    }
}
