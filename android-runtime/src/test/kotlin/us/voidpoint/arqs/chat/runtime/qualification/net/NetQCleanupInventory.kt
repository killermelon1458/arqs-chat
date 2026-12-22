package us.voidpoint.arqs.chat.runtime.qualification.net

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

@Serializable
data class NetQCleanupInventoryEntry(
    val nodeId: String,
    val apiKey: String,
    val label: String? = null,
    val endpointIds: List<String> = emptyList(),
    val linkIds: List<String> = emptyList(),
    val packetIds: List<String> = emptyList(),
    val deliveryIds: List<String> = emptyList(),
) {
    override fun toString(): String =
        "NetQCleanupInventoryEntry(nodeId=$nodeId, apiKey=***, label=$label, " +
            "endpointIds=$endpointIds, linkIds=$linkIds, packetIds=$packetIds, " +
            "deliveryIds=$deliveryIds)"
}

@Serializable
data class NetQCleanupInventoryData(
    val entries: MutableList<NetQCleanupInventoryEntry> = mutableListOf(),
)

class NetQCleanupInventory(private val file: Path) {

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    init {
        val parent = file.parent
        if (parent != null) {
            Files.createDirectories(parent)
            Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwx------"))
        }
    }

    fun load(): NetQCleanupInventoryData {
        if (!Files.exists(file)) return NetQCleanupInventoryData()
        val text = Files.readString(file)
        return json.decodeFromString(NetQCleanupInventoryData.serializer(), text)
    }

    private fun validateId(id: String, kind: String) {
        require(id.isNotBlank()) { "$kind id must not be blank" }
        require(!id.contains('\n') && !id.contains('\r')) { "$kind id must not contain newlines" }
    }

    private fun validateLabel(label: String?) {
        if (label != null) require(label.isNotBlank()) { "label must not be blank" }
    }

    fun save(data: NetQCleanupInventoryData) {
        val parent = file.parent
        if (parent != null) {
            Files.createDirectories(parent)
            Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwx------"))
        }
        val tmp = if (parent != null) Files.createTempFile(parent, ".netq-inventory-", ".tmp")
        else Files.createTempFile(".netq-inventory-", ".tmp")
        try {
            Files.writeString(tmp, json.encodeToString(data))
            Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"))
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: Exception) {
                throw IllegalStateException("atomic write failed", e)
            }
        } catch (e: Exception) {
            try { Files.deleteIfExists(tmp) } catch (_: Exception) {}
            if (e is IllegalStateException) throw e
            throw IllegalStateException("permission setup or write failed", e)
        }
        if (Files.exists(file)) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
        }
    }

    fun addEntry(nodeId: String, apiKey: String, label: String? = null): NetQCleanupInventoryEntry {
        validateId(nodeId, "node")
        require(apiKey.isNotBlank()) { "apiKey must not be blank" }
        validateLabel(label)
        val data = load()
        require(data.entries.none { it.nodeId == nodeId }) { "duplicate node: $nodeId" }
        val entry = NetQCleanupInventoryEntry(nodeId, apiKey, label)
        data.entries.add(entry)
        save(data)
        return entry
    }

    fun removeEntry(nodeId: String) {
        validateId(nodeId, "node")
        val data = load()
        require(data.entries.removeIf { it.nodeId == nodeId }) { "unknown node: $nodeId" }
        save(data)
    }

    private fun updateEntry(nodeId: String, transform: (NetQCleanupInventoryEntry) -> NetQCleanupInventoryEntry) {
        validateId(nodeId, "node")
        val data = load()
        val idx = data.entries.indexOfFirst { it.nodeId == nodeId }
        require(idx >= 0) { "unknown node: $nodeId" }
        data.entries[idx] = transform(data.entries[idx])
        save(data)
    }

    fun addEndpoint(nodeId: String, endpointId: String) {
        validateId(endpointId, "endpoint")
        updateEntry(nodeId) { e ->
            require(endpointId !in e.endpointIds) { "duplicate endpoint: $endpointId" }
            e.copy(endpointIds = e.endpointIds + endpointId)
        }
    }

    fun removeEndpoint(nodeId: String, endpointId: String) {
        validateId(endpointId, "endpoint")
        updateEntry(nodeId) { e ->
            require(endpointId in e.endpointIds) { "unknown endpoint: $endpointId" }
            e.copy(endpointIds = e.endpointIds - endpointId)
        }
    }

    fun addLink(nodeId: String, linkId: String) {
        validateId(linkId, "link")
        updateEntry(nodeId) { e ->
            require(linkId !in e.linkIds) { "duplicate link: $linkId" }
            e.copy(linkIds = e.linkIds + linkId)
        }
    }

    fun removeLink(nodeId: String, linkId: String) {
        validateId(linkId, "link")
        updateEntry(nodeId) { e ->
            require(linkId in e.linkIds) { "unknown link: $linkId" }
            e.copy(linkIds = e.linkIds - linkId)
        }
    }

    fun addPacket(nodeId: String, packetId: String) {
        validateId(packetId, "packet")
        updateEntry(nodeId) { e ->
            require(packetId !in e.packetIds) { "duplicate packet: $packetId" }
            e.copy(packetIds = e.packetIds + packetId)
        }
    }

    fun removePacket(nodeId: String, packetId: String) {
        validateId(packetId, "packet")
        updateEntry(nodeId) { e ->
            require(packetId in e.packetIds) { "unknown packet: $packetId" }
            e.copy(packetIds = e.packetIds - packetId)
        }
    }

    fun addDelivery(nodeId: String, deliveryId: String) {
        validateId(deliveryId, "delivery")
        updateEntry(nodeId) { e ->
            require(deliveryId !in e.deliveryIds) { "duplicate delivery: $deliveryId" }
            e.copy(deliveryIds = e.deliveryIds + deliveryId)
        }
    }

    fun removeDelivery(nodeId: String, deliveryId: String) {
        validateId(deliveryId, "delivery")
        updateEntry(nodeId) { e ->
            require(deliveryId in e.deliveryIds) { "unknown delivery: $deliveryId" }
            e.copy(deliveryIds = e.deliveryIds - deliveryId)
        }
    }

    fun entries(): List<NetQCleanupInventoryEntry> = load().entries.toList()

    fun clear() {
        save(NetQCleanupInventoryData())
    }

    companion object {
        fun forFile(path: Path): NetQCleanupInventory = NetQCleanupInventory(path)
        fun forPath(path: String): NetQCleanupInventory = NetQCleanupInventory(Paths.get(path))
    }
}
