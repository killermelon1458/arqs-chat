package us.voidpoint.arqs.chat.runtime.qualification.net

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.UUID

data class NetQCleanupIdentity(
    val label: String,
    val nodeId: String,
    val apiKey: String,
    val endpointIds: List<String>,
) {
    override fun toString(): String =
        "NetQCleanupIdentity(label=$label, nodeId=$nodeId, apiKey=<redacted>, endpointIds=$endpointIds)"
}

data class NetQCleanupResource(val type: String, val id: String)

data class NetQIdentityDeletionConfirmation(
    val deleted: Boolean,
    val nodeId: String,
    val endpointsDeleted: Long,
    val linkCodesDeleted: Long,
)

class NetQCleanupInventory(file: Path) {
    private val file = file.toAbsolutePath().normalize()
    private val parent = requireNotNull(this.file.parent) { "inventory path must have a parent directory" }
    private val lock = Any()

    init {
        require(this.file.fileName != null) { "inventory path must name a file" }
        protectParent()
        protectExistingFile()
    }

    fun recordIdentity(
        runId: String,
        label: String,
        nodeId: String,
        apiKey: String,
        defaultEndpointId: String,
    ) = mutateRoot(runId) { root, run ->
        validateLabel(label)
        require(label.startsWith("arqs-chat-netq-$runId-")) { "identity label is not scoped to its run" }
        validateUuid(nodeId, "node")
        validateUuid(defaultEndpointId, "endpoint")
        require(apiKey.isNotBlank()) { "api key is required" }

        val identity = findIdentity(run, label)
        require(identity.optString("state") == "planned") { "identity is not awaiting registration" }
        require(runIdentities(run).none { it.optString("node_id") == nodeId }) { "duplicate node" }
        identity.put("node_id", nodeId)
        identity.put("api_key", apiKey)
        identity.put("default_endpoint_id", defaultEndpointId)
        identity.put("endpoint_ids", JSONArray().put(defaultEndpointId))
        identity.put("state", "registered")
        addOutstanding(root, run, runId, "identity", nodeId)
        addOutstanding(root, run, runId, "endpoint", defaultEndpointId)
    }

    fun identity(runId: String, nodeId: String): NetQCleanupIdentity = synchronized(lock) {
        validateUuid(nodeId, "node")
        val run = findRun(readRoot(), runId)
        val matches = runIdentities(run).filter { it.optString("node_id") == nodeId }
        require(matches.size == 1) { "test node is missing or duplicated" }
        cleanupIdentity(runId, matches.single())
    }

    fun identities(runId: String): List<NetQCleanupIdentity> = synchronized(lock) {
        val run = findRun(readRoot(), runId)
        runIdentities(run)
            .filter { it.optString("state") == "registered" }
            .map { cleanupIdentity(runId, it) }
    }

    fun plannedIdentityLabels(runId: String): List<String> = synchronized(lock) {
        runIdentities(findRun(readRoot(), runId))
            .filter { it.optString("state") == "planned" }
            .map {
                val label = it.getString("label")
                validateLabel(label)
                require(label.startsWith("arqs-chat-netq-$runId-")) {
                    "planned identity label is not scoped to its run"
                }
                label
            }
    }

    fun outstandingResources(runId: String): List<NetQCleanupResource> = synchronized(lock) {
        val root = readRoot()
        findRun(root, runId)
        records(root.optJSONArray("outstanding_cleanup") ?: JSONArray())
            .filter { it.optString("run_id") == runId }
            .map {
                val type = it.getString("resource_type")
                val id = it.getString("resource_id")
                validateResourceType(type)
                validateUuid(id, type)
                NetQCleanupResource(
                    type = type,
                    id = id,
                )
            }
    }

    fun runIds(): List<String> = synchronized(lock) {
        records(readRoot().getJSONArray("runs")).map { run ->
            run.getString("run_id").also(::validateRunId)
        }
    }

    fun runState(runId: String): String = synchronized(lock) {
        findRun(readRoot(), runId).getString("state")
    }

    fun updateRunState(runId: String, state: String) = mutateRoot(runId) { root, run ->
        require(state in setOf("prepared", "active", "cleanup_required", "complete")) {
            "invalid cleanup run state"
        }
        if (state == "complete") {
            require(records(root.optJSONArray("outstanding_cleanup") ?: JSONArray())
                .none { it.optString("run_id") == runId }) { "cleanup is still outstanding" }
        }
        run.put("state", state)
    }

    fun addEndpoint(runId: String, nodeId: String, endpointId: String) =
        mutateRoot(runId) { root, run ->
            val identity = requireRegisteredIdentity(run, nodeId)
            validateUuid(endpointId, "endpoint")
            val endpoints = identity.optJSONArray("endpoint_ids") ?: JSONArray()
            require(endpointId !in stringValues(endpoints)) { "duplicate endpoint" }
            endpoints.put(endpointId)
            identity.put("endpoint_ids", endpoints)
            addOutstanding(root, run, runId, "endpoint", endpointId)
        }

    fun addLink(runId: String, linkId: String, ownerNodeIds: List<String>) = mutateRoot(runId) { root, run ->
        validateUuid(linkId, "link")
        require(ownerNodeIds.size == 2 && ownerNodeIds.distinct().size == 2) { "link requires two test identities" }
        ownerNodeIds.forEach { requireRegisteredIdentity(run, it) }
        val links = run.optJSONArray("links") ?: JSONArray()
        require(records(links).none { it.optString("id") == linkId }) { "duplicate link" }
        links.put(JSONObject()
            .put("id", linkId)
            .put("owner_node_ids", JSONArray(ownerNodeIds))
            .put("state", "active"))
        run.put("links", links)
        addOutstanding(root, run, runId, "link", linkId)
    }

    fun addPacket(
        runId: String,
        packetId: String,
        fromNodeId: String,
        toNodeId: String,
        expiresAt: String? = null,
    ) =
        mutateRoot(runId) { root, run ->
            validateUuid(packetId, "packet")
            require(fromNodeId != toNodeId) { "packet endpoints must differ" }
            requireRegisteredIdentity(run, fromNodeId)
            requireRegisteredIdentity(run, toNodeId)
            expiresAt?.let(::validateInstant)
            val packets = run.optJSONArray("packets") ?: JSONArray()
            require(records(packets).none { it.optString("id") == packetId }) { "duplicate packet" }
            val packet = JSONObject()
                .put("id", packetId)
                .put("from_node_id", fromNodeId)
                .put("to_node_id", toNodeId)
                .put("state", "queued")
            if (expiresAt != null) packet.put("expires_at", expiresAt)
            packets.put(packet)
            run.put("packets", packets)
            addOutstanding(root, run, runId, "packet", packetId)
        }

    fun updatePacketExpiry(runId: String, packetId: String, expiresAt: String) =
        mutateRoot(runId) { _, run ->
            validateUuid(packetId, "packet")
            validateInstant(expiresAt)
            val packet = findRecord(run, "packets", packetId)
            require(packet.optString("state") == "queued") { "packet is no longer pending" }
            packet.put("expires_at", expiresAt)
        }

    /** Re-tracks an expired packet ID before it is deliberately submitted again. */
    fun reopenExpiredPacket(runId: String, packetId: String, expiresAt: String) =
        mutateRoot(runId) { root, run ->
            validateUuid(packetId, "packet")
            validateInstant(expiresAt)
            val packet = findRecord(run, "packets", packetId)
            require(packet.optString("state") == "expired") { "packet has not expired" }
            packet.put("state", "queued")
            packet.put("expires_at", expiresAt)
            addOutstanding(root, run, runId, "packet", packetId)
        }

    fun addDelivery(runId: String, deliveryId: String, recipientNodeId: String, packetId: String? = null) =
        mutateRoot(runId) { root, run ->
            validateUuid(deliveryId, "delivery")
            requireRegisteredIdentity(run, recipientNodeId)
            packetId?.let { id ->
                validateUuid(id, "packet")
                val packet = findRecord(run, "packets", id)
                require(packet.optString("to_node_id") == recipientNodeId) {
                    "delivery recipient does not match packet"
                }
            }
            val deliveries = run.optJSONArray("deliveries") ?: JSONArray()
            require(records(deliveries).none { it.optString("id") == deliveryId }) { "duplicate delivery" }
            val delivery = JSONObject()
                .put("id", deliveryId)
                .put("recipient_node_id", recipientNodeId)
                .put("state", "queued")
            if (packetId != null) delivery.put("packet_id", packetId)
            deliveries.put(delivery)
            run.put("deliveries", deliveries)
            addOutstanding(root, run, runId, "delivery", deliveryId)
        }

    fun addLinkCode(
        runId: String,
        linkCodeId: String,
        sourceEndpointId: String,
        requestedMode: String,
        expiresAt: String,
    ) = mutateRoot(runId) { root, run ->
        validateUuid(linkCodeId, "link code")
        validateUuid(sourceEndpointId, "endpoint")
        require(requestedMode in setOf("bidirectional", "a_to_b", "b_to_a")) { "invalid link mode" }
        try {
            Instant.parse(expiresAt)
        } catch (_: java.time.format.DateTimeParseException) {
            throw IllegalArgumentException("link code expiry must be an ISO-8601 instant")
        }
        val owner = runIdentities(run).singleOrNull { identity ->
            identity.optString("state") == "registered" &&
                sourceEndpointId in stringValues(identity.optJSONArray("endpoint_ids") ?: JSONArray())
        } ?: throw IllegalArgumentException("link code source is not a recorded test endpoint")
        val codes = run.optJSONArray("link_codes") ?: JSONArray()
        require(records(codes).none { it.optString("id") == linkCodeId }) { "duplicate link code" }
        codes.put(JSONObject()
            .put("id", linkCodeId)
            .put("owner_node_id", owner.getString("node_id"))
            .put("source_endpoint_id", sourceEndpointId)
            .put("requested_mode", requestedMode)
            .put("expires_at", expiresAt)
            .put("state", "active"))
        run.put("link_codes", codes)
        addOutstanding(root, run, runId, "link_code", linkCodeId)
    }

    fun markLinkCodeUsed(runId: String, linkCodeId: String) = mutateLinkCode(runId, linkCodeId) { root, code ->
        require(code.optString("state") == "active") { "link code is not active" }
        code.put("state", "used")
        clearOutstanding(root, runId, "link_code", linkCodeId)
    }

    fun markLinkCodeExpired(runId: String, linkCodeId: String) = mutateLinkCode(runId, linkCodeId) { root, code ->
        require(code.optString("state") == "active") { "link code is not active" }
        code.put("state", "expired")
        clearOutstanding(root, runId, "link_code", linkCodeId)
    }

    fun markLinkRevoked(runId: String, linkId: String) =
        updateRecord(runId, "links", linkId, "revoked")

    fun markPacketAcknowledged(runId: String, packetId: String) =
        updateRecord(runId, "packets", packetId, "acknowledged")

    fun markPacketRejected(runId: String, packetId: String) =
        updateRecord(runId, "packets", packetId, "rejected")

    fun markPacketExpired(runId: String, packetId: String, observedAt: Instant) =
        mutateRoot(runId) { root, run ->
            validateUuid(packetId, "packet")
            val packet = findRecord(run, "packets", packetId)
            requireObservedExpiry(packet, observedAt)
            val deliveries = records(run.optJSONArray("deliveries") ?: JSONArray())
                .filter { it.optString("packet_id") == packetId }
            require(deliveries.all { it.optString("state") in setOf("acknowledged", "expired") }) {
                "packet still has uncleaned deliveries"
            }
            packet.put("state", "expired")
            clearOutstanding(root, runId, "packet", packetId)
        }

    fun markDeliveryAcknowledged(runId: String, deliveryId: String) =
        updateRecord(runId, "deliveries", deliveryId, "acknowledged")

    fun markDeliveryExpired(runId: String, deliveryId: String, observedAt: Instant) =
        mutateRoot(runId) { root, run ->
            validateUuid(deliveryId, "delivery")
            val delivery = findRecord(run, "deliveries", deliveryId)
            val packetId = delivery.optString("packet_id")
            validateUuid(packetId, "packet")
            val packet = findRecord(run, "packets", packetId)
            requireObservedExpiry(packet, observedAt)
            delivery.put("state", "expired")
            clearOutstanding(root, runId, "delivery", deliveryId)
        }

    fun markIdentityDeleted(runId: String, nodeId: String, confirmation: NetQIdentityDeletionConfirmation) =
        mutateRoot(runId) { root, run ->
            val identity = requireRegisteredIdentity(run, nodeId)
            val endpoints = stringValues(identity.optJSONArray("endpoint_ids") ?: JSONArray())
            val linkCodes = records(run.optJSONArray("link_codes") ?: JSONArray())
                .filter { it.optString("owner_node_id") == nodeId }
            require(confirmation.deleted && confirmation.nodeId == nodeId) {
                "identity deletion confirmation does not match test identity"
            }
            require(confirmation.endpointsDeleted == endpoints.size.toLong()) {
                "identity deletion endpoint count does not match inventory"
            }
            val activeLinkCodeCount = linkCodes.count { it.optString("state") == "active" }
            require(confirmation.linkCodesDeleted in activeLinkCodeCount.toLong()..linkCodes.size.toLong()) {
                "identity deletion link-code count does not match inventory"
            }
            val links = records(run.optJSONArray("links") ?: JSONArray())
            require(links.none { link ->
                val owners = link.optJSONArray("owner_node_ids")?.let(::stringValues)
                    ?: throw IllegalStateException("inventory link owners are missing")
                link.optString("state") != "revoked" && nodeId in owners
            }) { "identity has links that are not revoked" }
            require(records(run.optJSONArray("packets") ?: JSONArray()).none { packet ->
                packet.optString("state") !in setOf("acknowledged", "expired", "rejected") &&
                    (packet.optString("from_node_id") == nodeId || packet.optString("to_node_id") == nodeId)
            }) { "identity has unresolved packets" }
            require(records(run.optJSONArray("deliveries") ?: JSONArray()).none { delivery ->
                delivery.optString("state") !in setOf("acknowledged", "expired") &&
                    delivery.optString("recipient_node_id") == nodeId
            }) { "identity has deliveries that are not acknowledged" }
            identity.remove("api_key")
            identity.put("state", "deleted")
            clearOutstanding(root, runId, "identity", nodeId)
            endpoints.forEach { clearOutstanding(root, runId, "endpoint", it) }
            linkCodes.forEach { linkCode ->
                if (linkCode.optString("state") == "active") {
                    val linkCodeId = linkCode.getString("id")
                    linkCode.put("state", "deleted")
                    clearOutstanding(root, runId, "link_code", linkCodeId)
                }
            }
        }

    fun markEndpointDeleted(runId: String, nodeId: String, endpointId: String) =
        mutateRoot(runId) { root, run ->
            val identity = requireRegisteredIdentity(run, nodeId)
            validateUuid(endpointId, "endpoint")
            val endpoints = identity.optJSONArray("endpoint_ids") ?: JSONArray()
            require(endpointId in stringValues(endpoints)) { "unknown endpoint" }
            val retained = stringValues(endpoints).filterNot { it == endpointId }
            identity.put("endpoint_ids", JSONArray().also { array -> retained.forEach { array.put(it) } })
            if (identity.optString("default_endpoint_id") == endpointId) {
                identity.remove("default_endpoint_id")
            }
            clearOutstanding(root, runId, "endpoint", endpointId)
        }

    private fun updateRecord(runId: String, collection: String, id: String, state: String) =
        mutateRoot(runId) { root, run ->
            val kind = when (collection) {
                "links" -> "link"
                "packets" -> "packet"
                "deliveries" -> "delivery"
                else -> throw IllegalArgumentException("invalid inventory collection")
            }
            validateUuid(id, kind)
            val record = findRecord(run, collection, id)
            val expectedState = if (collection == "links") "active" else "queued"
            require(record.optString("state") == expectedState) { "$kind is not in an active state" }
            if (collection == "packets") {
                val deliveries = records(run.optJSONArray("deliveries") ?: JSONArray())
                    .filter { it.optString("packet_id") == id }
                require(deliveries.all { it.optString("state") in setOf("acknowledged", "expired") }) {
                    "packet has unacknowledged deliveries"
                }
            }
            record.put("state", state)
            clearOutstanding(root, runId, kind, id)
        }

    private fun findRecord(run: JSONObject, collection: String, id: String): JSONObject {
        val entries = run.optJSONArray(collection) ?: throw IllegalArgumentException("unknown $collection record")
        return records(entries).firstOrNull { it.optString("id") == id }
            ?: throw IllegalArgumentException("unknown $collection record")
    }

    private fun requireObservedExpiry(packet: JSONObject, observedAt: Instant) {
        val expiresAt = packet.optString("expires_at")
            .takeIf { it.isNotBlank() }
            ?.let(::parseInstant)
            ?: throw IllegalArgumentException("packet expiry is not recorded")
        require(!observedAt.isBefore(expiresAt)) { "packet expiry has not been reached" }
    }

    private fun validateInstant(value: String) {
        parseInstant(value)
    }

    private fun parseInstant(value: String): Instant = try {
        Instant.parse(value)
    } catch (_: java.time.format.DateTimeParseException) {
        throw IllegalArgumentException("expiry must be an ISO-8601 instant")
    }

    private fun mutateLinkCode(runId: String, linkCodeId: String, block: (JSONObject, JSONObject) -> Unit) =
        mutateRoot(runId) { root, run ->
            validateUuid(linkCodeId, "link code")
            val codes = run.optJSONArray("link_codes") ?: throw IllegalArgumentException("unknown link code")
            val code = records(codes).firstOrNull { it.optString("id") == linkCodeId }
                ?: throw IllegalArgumentException("unknown link code")
            block(root, code)
        }

    private fun mutateRoot(runId: String, block: (JSONObject, JSONObject) -> Unit) = synchronized(lock) {
        validateRunId(runId)
        val root = readRoot()
        val run = findRun(root, runId)
        block(root, run)
        saveRoot(root)
    }

    private fun addOutstanding(
        root: JSONObject,
        run: JSONObject,
        runId: String,
        resourceType: String,
        resourceId: String,
    ) {
        validateResourceType(resourceType)
        validateUuid(resourceId, resourceType)
        val outstanding = root.optJSONArray("outstanding_cleanup") ?: JSONArray()
        val duplicate = records(outstanding).any {
            it.optString("run_id") == runId &&
                it.optString("resource_type") == resourceType &&
                it.optString("resource_id") == resourceId
        }
        if (!duplicate) {
            outstanding.put(JSONObject()
                .put("run_id", runId)
                .put("resource_type", resourceType)
                .put("resource_id", resourceId))
        }
        root.put("outstanding_cleanup", outstanding)
        run.put("state", "cleanup_required")
    }

    private fun clearOutstanding(root: JSONObject, runId: String, resourceType: String, resourceId: String) {
        validateResourceType(resourceType)
        validateUuid(resourceId, resourceType)
        val outstanding = root.optJSONArray("outstanding_cleanup") ?: JSONArray()
        val entries = records(outstanding)
        require(entries.any {
            it.optString("run_id") == runId &&
                it.optString("resource_type") == resourceType &&
                it.optString("resource_id") == resourceId
        }) { "cleanup resource is not outstanding" }
        val retained = entries.filterNot {
            it.optString("run_id") == runId &&
                it.optString("resource_type") == resourceType &&
                it.optString("resource_id") == resourceId
        }
        root.put("outstanding_cleanup", JSONArray().also { array -> retained.forEach { array.put(it) } })
    }

    private fun readRoot(): JSONObject {
        protectParent()
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            throw IllegalStateException("cleanup inventory does not exist")
        }
        requireRegularFile()
        protectExistingFile()
        val source = try {
            String(Files.readAllBytes(file), StandardCharsets.UTF_8)
        } catch (_: IOException) {
            throw IllegalStateException("cleanup inventory could not be read")
        }
        val root = try {
            JSONObject(source)
        } catch (_: JSONException) {
            throw IllegalStateException("cleanup inventory is invalid")
        }
        if (root.optInt("schema_version") != 1 || root.optJSONArray("runs") == null) {
            throw IllegalStateException("cleanup inventory schema is unsupported")
        }
        return root
    }

    private fun saveRoot(root: JSONObject) {
        protectParent()
        val temporary = try {
            Files.createTempFile(
                parent,
                ".netq-inventory-",
                ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            )
        } catch (_: IOException) {
            throw IllegalStateException("protected inventory temporary file could not be created")
        }
        try {
            val bytes = root.toString().toByteArray(StandardCharsets.UTF_8)
            FileChannel.open(
                temporary,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            ).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rw-------"))
            try {
                Files.move(
                    temporary,
                    file,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                throw IllegalStateException("atomic inventory replacement is unavailable")
            } catch (_: IOException) {
                throw IllegalStateException("atomic inventory replacement failed")
            }
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun protectParent() {
        try {
            Files.createDirectories(parent)
            if (Files.isSymbolicLink(parent)) {
                throw IllegalStateException("inventory directory must not be a symbolic link")
            }
            Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwx------"))
        } catch (_: IOException) {
            throw IllegalStateException("inventory directory could not be protected")
        } catch (_: UnsupportedOperationException) {
            throw IllegalStateException("POSIX inventory permissions are required")
        }
    }

    private fun protectExistingFile() {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return
        requireRegularFile()
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
        } catch (_: IOException) {
            throw IllegalStateException("inventory file could not be protected")
        } catch (_: UnsupportedOperationException) {
            throw IllegalStateException("POSIX inventory permissions are required")
        }
    }

    private fun requireRegularFile() {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw IllegalStateException("inventory path must be a regular file")
        }
    }

    private fun findRun(root: JSONObject, runId: String): JSONObject {
        validateRunId(runId)
        val runs = root.optJSONArray("runs") ?: throw IllegalStateException("inventory runs are missing")
        val matches = records(runs).filter { it.optString("run_id") == runId }
        require(matches.size == 1) { "inventory run is missing or duplicated" }
        return matches.single()
    }

    private fun findIdentity(run: JSONObject, label: String): JSONObject {
        val identities = run.optJSONArray("identities") ?: throw IllegalStateException("run identities are missing")
        val matches = records(identities).filter { it.optString("label") == label }
        require(matches.size == 1) { "test identity label is missing or duplicated" }
        return matches.single()
    }

    private fun cleanupIdentity(runId: String, identity: JSONObject): NetQCleanupIdentity {
        require(identity.optString("state") == "registered") { "test identity is not registered" }
        val label = identity.getString("label")
        validateLabel(label)
        require(label.startsWith("arqs-chat-netq-$runId-")) { "identity label is not scoped to its run" }
        val nodeId = identity.getString("node_id")
        validateUuid(nodeId, "node")
        val apiKey = identity.getString("api_key")
        require(apiKey.isNotBlank()) { "api key is missing" }
        return NetQCleanupIdentity(
            label = label,
            nodeId = nodeId,
            apiKey = apiKey,
            endpointIds = stringValues(identity.getJSONArray("endpoint_ids")),
        )
    }

    private fun runIdentities(run: JSONObject): List<JSONObject> =
        records(run.optJSONArray("identities") ?: throw IllegalStateException("run identities are missing"))

    private fun requireRegisteredIdentity(run: JSONObject, nodeId: String): JSONObject {
        validateUuid(nodeId, "node")
        val identity = runIdentities(run).firstOrNull { it.optString("node_id") == nodeId }
            ?: throw IllegalArgumentException("unknown test node")
        require(identity.optString("state") == "registered") { "test node is not active in inventory" }
        return identity
    }

    private fun records(array: JSONArray): List<JSONObject> =
        (0 until array.length()).map { index ->
            array.optJSONObject(index) ?: throw IllegalStateException("inventory record is invalid")
        }

    private fun stringValues(array: JSONArray): List<String> =
        (0 until array.length()).map { index ->
            val value = array.optString(index).takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("inventory identifier is invalid")
            validateUuid(value, "inventory")
            value
        }

    private fun validateRunId(runId: String) {
        require(runId.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "invalid inventory run id" }
    }

    private fun validateLabel(label: String) {
        require(label.matches(Regex("[A-Za-z0-9_-]{1,96}"))) { "invalid test identity label" }
    }

    private fun validateResourceType(resourceType: String) {
        require(resourceType in setOf("identity", "endpoint", "link", "link_code", "packet", "delivery")) {
            "invalid cleanup resource type"
        }
    }

    private fun validateUuid(value: String, kind: String) {
        val uuid = try {
            UUID.fromString(value)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("$kind id must be a UUID")
        }
        require(uuid.toString() == value) { "$kind id must be canonical" }
    }

    companion object {
        fun forFile(path: Path): NetQCleanupInventory = NetQCleanupInventory(path)
        fun forPath(path: String): NetQCleanupInventory = NetQCleanupInventory(Paths.get(path))
    }
}
