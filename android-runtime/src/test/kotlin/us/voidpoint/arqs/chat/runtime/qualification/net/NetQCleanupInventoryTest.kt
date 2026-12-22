package us.voidpoint.arqs.chat.runtime.qualification.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

class NetQCleanupInventoryTest {
    @Test
    fun roundTripReloadAfterReplacement() {
        val dir = Files.createTempDirectory("netq-inv")
        val file = dir.resolve("inventory.json")
        val inv = NetQCleanupInventory.forFile(file)
        inv.addEntry("node-1", "secret-api-key", "label1")
        inv.addEndpoint("node-1", "ep-1")
        inv.addLink("node-1", "link-1")
        inv.addPacket("node-1", "pkt-1")
        inv.addDelivery("node-1", "del-1")

        val inv2 = NetQCleanupInventory.forFile(file)
        val e = inv2.entries().single()
        assertEquals("node-1", e.nodeId)
        assertEquals(listOf("ep-1"), e.endpointIds)
        assertEquals(listOf("link-1"), e.linkIds)
        assertEquals(listOf("pkt-1"), e.packetIds)
        assertEquals(listOf("del-1"), e.deliveryIds)

        inv2.removeDelivery("node-1", "del-1")
        val reloaded = NetQCleanupInventory.forFile(file).entries().single()
        assertTrue(reloaded.deliveryIds.isEmpty())
    }

    @Test
    fun permissionsAreRestricted() {
        val dir = Files.createTempDirectory("netq-inv")
        val file = dir.resolve("inventory.json")
        val inv = NetQCleanupInventory.forFile(file)
        inv.addEntry("node-1", "secret-api-key")

        val dirPerms = Files.getPosixFilePermissions(dir.resolve(".").normalize().parent ?: dir)
        // parent of file is dir
        val parentPerms = Files.getPosixFilePermissions(file.parent)
        assertEquals(PosixFilePermissions.fromString("rwx------"), parentPerms)

        val filePerms = Files.getPosixFilePermissions(file)
        assertEquals(PosixFilePermissions.fromString("rw-------"), filePerms)
    }

    @Test
    fun redactsApiKey() {
        val entry = NetQCleanupInventoryEntry("node-1", "secret-api-key")
        val s = entry.toString()
        assertFalse(s.contains("secret-api-key"))
        assertTrue(s.contains("***"))    }

    @Test
    fun invalidOperationsFail() {
        val dir = Files.createTempDirectory("netq-inv")
        val file = dir.resolve("inventory.json")
        val inv = NetQCleanupInventory.forFile(file)
        assertThrows(IllegalArgumentException::class.java) { inv.addEntry("", "k") }
        assertThrows(IllegalArgumentException::class.java) { inv.addEntry("n", " ") }
        inv.addEntry("n", "k")
        assertThrows(IllegalArgumentException::class.java) { inv.addEntry("n", "k2") }
        assertThrows(IllegalArgumentException::class.java) { inv.addEndpoint("n", " ") }
        assertThrows(IllegalArgumentException::class.java) { inv.addEndpoint("missing", "ep") }
        assertThrows(IllegalArgumentException::class.java) { inv.removeEndpoint("n", "nope") }
        assertThrows(IllegalArgumentException::class.java) { inv.addPacket("n", "p"); inv.addPacket("n", "p") }
    }

    @Test
    fun failedAtomicWriteDoesNotCorrupt() {
        val dir = Files.createTempDirectory("netq-inv")
        val file = dir.resolve("inventory.json")
        val inv = NetQCleanupInventory.forFile(file)
        inv.addEntry("node-1", "secret-api-key")
        // make parent read-only to force failure
        Files.setPosixFilePermissions(file.parent, PosixFilePermissions.fromString("r-x------"))
        var thrown = false
        try {
            inv.addEntry("node-2", "k2")
        } catch (e: Exception) {
            thrown = true
            val msg = e.toString()
            assertFalse(msg.contains("secret-api-key"))
        }
        // restore
        Files.setPosixFilePermissions(file.parent, PosixFilePermissions.fromString("rwx------"))
        assertTrue(thrown)
        val entries = NetQCleanupInventory.forFile(file).entries()
        assertEquals(1, entries.size)
    }
}
