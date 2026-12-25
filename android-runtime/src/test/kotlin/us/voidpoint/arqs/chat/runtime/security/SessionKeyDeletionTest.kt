package us.voidpoint.arqs.chat.runtime.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** KEY-R1: application code cannot delete Keystore keys. Only the library deletes its own. */
class SessionKeyDeletionTest {
    @Test
    fun noApplicationSourceDeletesAKeystoreEntry() {
        // The test runs in the android-runtime module directory.
        val sources = listOf(File("src/main"), File("../app/src/main")).flatMap { root ->
            val found = root.walkTopDown().filter { it.extension == "kt" || it.extension == "java" }.toList()
            assertTrue("no sources under $root", found.isNotEmpty())
            found
        }
        assertEquals(emptyList<File>(), sources.filter { "deleteEntry" in it.readText() })
    }
}
