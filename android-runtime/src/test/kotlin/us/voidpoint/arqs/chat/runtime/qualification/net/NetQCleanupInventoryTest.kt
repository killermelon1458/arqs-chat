package us.voidpoint.arqs.chat.runtime.qualification.net

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.nio.charset.StandardCharsets
import java.time.Instant
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class NetQCleanupInventoryTest {
    private val fixtureRunId = "20261222T212953Z-test"
    private val firstIdentityLabel = "arqs-chat-netq-$fixtureRunId-a"
    private val secondIdentityLabel = "arqs-chat-netq-$fixtureRunId-b"

    @Rule
    @JvmField
    val temporaryFolder = TemporaryFolder()

    @Test
    fun recordsResourcesPreservesRunMetadataAndReloadsAfterReplacement() {
        val (inventory, file, runId) = newInventory()
        val firstNode = "11111111-1111-4111-8111-111111111111"
        val secondNode = "22222222-2222-4222-8222-222222222222"
        val firstEndpoint = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val secondEndpoint = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        val extraEndpoint = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        val linkId = "33333333-3333-4333-8333-333333333333"
        val linkCodeId = "66666666-6666-4666-8666-666666666666"
        val expiredLinkCodeId = "77777777-7777-4777-8777-777777777777"
        val packetId = "44444444-4444-4444-8444-444444444444"
        val deliveryId = "55555555-5555-4555-8555-555555555555"
        val ttlPacketId = "88888888-8888-4888-8888-888888888888"
        val ttlDeliveryId = "99999999-9999-4999-8999-999999999999"

        assertEquals(listOf(firstIdentityLabel, secondIdentityLabel), inventory.plannedIdentityLabels(runId))
        inventory.recordIdentity(runId, firstIdentityLabel, firstNode, "api-key-one", firstEndpoint)
        inventory.recordIdentity(runId, secondIdentityLabel, secondNode, "api-key-two", secondEndpoint)
        inventory.addEndpoint(runId, firstNode, extraEndpoint)
        inventory.addLinkCode(runId, linkCodeId, firstEndpoint, "a_to_b", "2026-12-22T00:05:00Z")
        inventory.addLinkCode(runId, expiredLinkCodeId, firstEndpoint, "bidirectional", "2026-12-22T00:05:00Z")
        inventory.addLink(runId, linkId, listOf(firstNode, secondNode))
        inventory.addPacket(runId, packetId, firstNode, secondNode)
        inventory.addDelivery(runId, deliveryId, secondNode, packetId)
        inventory.addPacket(
            runId,
            ttlPacketId,
            firstNode,
            secondNode,
            expiresAt = "2026-12-22T00:01:00Z",
        )
        inventory.addDelivery(runId, ttlDeliveryId, secondNode, ttlPacketId)

        val reloaded = NetQCleanupInventory.forFile(file)
        assertEquals(runId, reloaded.runIds().single())
        assertEquals(listOf(firstEndpoint, extraEndpoint), reloaded.identity(runId, firstNode).endpointIds)
        assertEquals(2, reloaded.identities(runId).size)
        assertTrue(reloaded.plannedIdentityLabels(runId).isEmpty())
        assertEquals(12, reloaded.outstandingResources(runId).size)
        assertFalse(reloaded.identities(runId).toString().contains("api-key-one"))

        assertEquals("cleanup_required", reloaded.runState(runId))
        reloaded.updatePacketExpiry(runId, ttlPacketId, "2026-12-22T00:01:30Z")
        reloaded.markLinkCodeExpired(runId, expiredLinkCodeId)
        assertEquals(11, reloaded.outstandingResources(runId).size)
        val observedExpiry = Instant.parse("2026-12-22T00:02:00Z")
        reloaded.markDeliveryExpired(runId, ttlDeliveryId, observedExpiry)
        reloaded.markPacketExpired(runId, ttlPacketId, observedExpiry)
        assertEquals(9, reloaded.outstandingResources(runId).size)
        assertThrows(IllegalArgumentException::class.java) {
            reloaded.markIdentityDeleted(
                runId,
                firstNode,
                NetQIdentityDeletionConfirmation(true, firstNode, 2, 1),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            reloaded.updateRunState(runId, "complete")
        }
        reloaded.markDeliveryAcknowledged(runId, deliveryId)
        reloaded.markPacketAcknowledged(runId, packetId)
        reloaded.markLinkRevoked(runId, linkId)
        reloaded.markLinkCodeUsed(runId, linkCodeId)
        assertThrows(IllegalArgumentException::class.java) {
            reloaded.markIdentityDeleted(
                runId,
                firstNode,
                NetQIdentityDeletionConfirmation(true, firstNode, 1, 1),
            )
        }
        reloaded.markIdentityDeleted(
            runId,
            firstNode,
            NetQIdentityDeletionConfirmation(true, firstNode, 2, 1),
        )
        reloaded.markIdentityDeleted(
            runId,
            secondNode,
            NetQIdentityDeletionConfirmation(true, secondNode, 1, 0),
        )
        reloaded.updateRunState(runId, "complete")

        val root = JSONObject(String(Files.readAllBytes(file), StandardCharsets.UTF_8))
        val run = root.getJSONArray("runs").getJSONObject(0)
        assertEquals("complete", run.getString("state"))
        assertEquals(2, run.getJSONArray("identities").length())
        assertEquals("deleted", run.getJSONArray("identities").getJSONObject(0).getString("state"))
        assertFalse(run.getJSONArray("identities").getJSONObject(0).has("api_key"))
        assertEquals("revoked", run.getJSONArray("links").getJSONObject(0).getString("state"))
        assertEquals("acknowledged", run.getJSONArray("packets").getJSONObject(0).getString("state"))
        assertEquals("expired", run.getJSONArray("packets").getJSONObject(1).getString("state"))
        assertEquals("acknowledged", run.getJSONArray("deliveries").getJSONObject(0).getString("state"))
        assertEquals("expired", run.getJSONArray("deliveries").getJSONObject(1).getString("state"))
        assertEquals("used", run.getJSONArray("link_codes").getJSONObject(0).getString("state"))
        assertEquals("expired", run.getJSONArray("link_codes").getJSONObject(1).getString("state"))
        assertEquals("2026-12-22T00:01:30Z", run.getJSONArray("packets").getJSONObject(1).getString("expires_at"))
        assertEquals("https://arqs.voidpoint.us", root.getString("origin"))
        assertEquals(0, root.getJSONArray("outstanding_cleanup").length())
        assertTrue(reloaded.outstandingResources(runId).isEmpty())
    }

    @Test
    fun protectsDirectoryAndInventoryFile() {
        val (inventory, file, runId) = newInventory()
        inventory.recordIdentity(
            runId,
            firstIdentityLabel,
            "11111111-1111-4111-8111-111111111111",
            "private-api-key",
            "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
        )

        assertEquals(
            PosixFilePermissions.fromString("rwx------"),
            Files.getPosixFilePermissions(file.parent),
        )
        assertEquals(
            PosixFilePermissions.fromString("rw-------"),
            Files.getPosixFilePermissions(file),
        )
    }

    @Test
    fun rejectedPacketClearsCleanupAndAllowsIdentityDeletion() {
        val (inventory, file, runId) = newInventory()
        val firstNode = "11111111-1111-4111-8111-111111111111"
        val secondNode = "22222222-2222-4222-8222-222222222222"
        val firstEndpoint = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val secondEndpoint = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        val packetId = "44444444-4444-4444-8444-444444444444"
        inventory.recordIdentity(runId, firstIdentityLabel, firstNode, "key-one", firstEndpoint)
        inventory.recordIdentity(runId, secondIdentityLabel, secondNode, "key-two", secondEndpoint)
        inventory.addPacket(runId, packetId, firstNode, secondNode)

        inventory.markPacketRejected(runId, packetId)

        assertFalse(
            inventory.outstandingResources(runId).any { it.type == "packet" && it.id == packetId },
        )
        val run = JSONObject(String(Files.readAllBytes(file), StandardCharsets.UTF_8))
            .getJSONArray("runs")
            .getJSONObject(0)
        assertEquals("rejected", run.getJSONArray("packets").getJSONObject(0).getString("state"))

        inventory.markIdentityDeleted(
            runId,
            firstNode,
            NetQIdentityDeletionConfirmation(true, firstNode, 1, 0),
        )
        inventory.markIdentityDeleted(
            runId,
            secondNode,
            NetQIdentityDeletionConfirmation(true, secondNode, 1, 0),
        )
        inventory.updateRunState(runId, "complete")
        assertTrue(inventory.outstandingResources(runId).isEmpty())
    }

    @Test
    fun expiredPacketCanBeReopenedAndRejectedOrAcknowledgedAgain() {
        val (inventory, _, runId) = newInventory()
        val firstNode = "11111111-1111-4111-8111-111111111111"
        val secondNode = "22222222-2222-4222-8222-222222222222"
        val packetId = "44444444-4444-4444-8444-444444444444"
        val oldDeliveryId = "55555555-5555-4555-8555-555555555555"
        val newDeliveryId = "66666666-6666-4666-8666-666666666666"
        inventory.recordIdentity(
            runId, firstIdentityLabel, firstNode, "key-one", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
        )
        inventory.recordIdentity(
            runId, secondIdentityLabel, secondNode, "key-two", "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
        )
        inventory.addPacket(runId, packetId, firstNode, secondNode, "2026-12-22T00:01:00Z")
        assertThrows(IllegalArgumentException::class.java) {
            inventory.reopenExpiredPacket(runId, packetId, "2026-12-22T00:03:00Z")
        }
        inventory.addDelivery(runId, oldDeliveryId, secondNode, packetId)
        val observed = Instant.parse("2026-12-22T00:02:00Z")
        inventory.markDeliveryExpired(runId, oldDeliveryId, observed)
        inventory.markPacketExpired(runId, packetId, observed)

        inventory.reopenExpiredPacket(runId, packetId, "2026-12-22T00:03:00Z")
        assertTrue(inventory.outstandingResources(runId).any { it.type == "packet" && it.id == packetId })
        inventory.addDelivery(runId, newDeliveryId, secondNode, packetId)
        assertThrows(IllegalArgumentException::class.java) {
            inventory.markPacketAcknowledged(runId, packetId)
        }
        inventory.markDeliveryAcknowledged(runId, newDeliveryId)
        inventory.markPacketAcknowledged(runId, packetId)
        assertFalse(inventory.outstandingResources(runId).any { it.type in setOf("packet", "delivery") })
    }

    @Test
    fun identityStringRedactsApiKey() {
        val (inventory, _, runId) = newInventory()
        val nodeId = "11111111-1111-4111-8111-111111111111"
        inventory.recordIdentity(
            runId,
            firstIdentityLabel,
            nodeId,
            "never-print-this-key",
            "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
        )

        val description = inventory.identity(runId, nodeId).toString()
        assertFalse(description.contains("never-print-this-key"))
        assertTrue(description.contains("<redacted>"))
    }

    @Test
    fun invalidOrOutOfScopeResourceUpdatesFailClosed() {
        val (inventory, _, runId) = newInventory()
        assertThrows(IllegalArgumentException::class.java) {
            inventory.recordIdentity(runId, firstIdentityLabel, "not-a-uuid", "key", "bad-endpoint")
        }
        assertThrows(IllegalArgumentException::class.java) {
            inventory.recordIdentity(
                runId,
                "arqs-chat-netq-wrong-run-a",
                "11111111-1111-4111-8111-111111111111",
                "key",
                "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            inventory.recordIdentity(
                runId,
                firstIdentityLabel,
                "11111111-1111-4111-8111-111111111111",
                " ",
                "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            )
        }

        val nodeId = "11111111-1111-4111-8111-111111111111"
        inventory.recordIdentity(
            runId,
            firstIdentityLabel,
            nodeId,
            "key",
            "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
        )
        assertThrows(IllegalArgumentException::class.java) {
            inventory.addEndpoint(runId, nodeId, "bad-endpoint")
        }
        assertThrows(IllegalArgumentException::class.java) {
            inventory.addPacket(
                runId,
                "44444444-4444-4444-8444-444444444444",
                nodeId,
                "99999999-9999-4999-8999-999999999999",
            )
        }
    }

    @Test
    fun permissionSetupFailureIsExplicitAndSanitized() {
        val parentIsFile: Path = temporaryFolder.newFile("not-a-directory").toPath()
        val inventoryFile = parentIsFile.resolve("inventory.json")

        val error = assertThrows(IllegalStateException::class.java) {
            NetQCleanupInventory.forFile(inventoryFile)
        }
        assertFalse(error.message.orEmpty().contains("api-key"))
    }

    private fun newInventory(): Triple<NetQCleanupInventory, Path, String> {
        val directory = temporaryFolder.newFolder()
        val file = directory.toPath().resolve("cleanup-inventory.json")
        val identities = JSONArray()
            .put(JSONObject().put("label", firstIdentityLabel).put("state", "planned"))
            .put(JSONObject().put("label", secondIdentityLabel).put("state", "planned"))
        val run = JSONObject()
            .put("run_id", fixtureRunId)
            .put("state", "prepared")
            .put("created_at_utc", "2026-12-22T00:00:00Z")
            .put("identities", identities)
            .put("links", JSONArray())
            .put("packets", JSONArray())
            .put("deliveries", JSONArray())
        val root = JSONObject()
            .put("schema_version", 1)
            .put("origin", "https://arqs.voidpoint.us")
            .put("runs", JSONArray().put(run))
            .put("outstanding_cleanup", JSONArray())
        Files.write(file, root.toString().toByteArray(StandardCharsets.UTF_8))
        return Triple(NetQCleanupInventory.forFile(file), file, fixtureRunId)
    }
}
