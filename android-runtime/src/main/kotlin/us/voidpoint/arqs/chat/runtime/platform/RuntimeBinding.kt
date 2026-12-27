package us.voidpoint.arqs.chat.runtime.platform

import java.io.Closeable
import java.util.UUID
import us.voidpoint.arqs.chat.core.inbound.InboundDispatcher
import us.voidpoint.arqs.chat.core.ports.CarrierPacket
import us.voidpoint.arqs.chat.core.ports.Delivery
import us.voidpoint.arqs.chat.core.ports.LinkOffer
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.SubmissionReceipt
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import us.voidpoint.arqs.chat.runtime.acceptance.InboundAcceptor
import us.voidpoint.arqs.chat.runtime.pairing.PairingCoordinator
import us.voidpoint.arqs.chat.runtime.storage.ServerEntity
import us.voidpoint.arqs.chat.runtime.transport.ArqsTransport
import us.voidpoint.arqs.chat.runtime.transport.TransportConfig

/**
 * The stored ARQS credential named by a server record, or null while it cannot be read. The value
 * must come from Keystore-protected storage that is excluded from backup.
 */
fun interface CredentialSource {
    fun apiKey(credentialRef: String): String?
}

/** A client bound to one origin and credential. [Closeable] clients are closed on shutdown. */
fun interface TransportFactory {
    fun create(config: TransportConfig): TransportPort

    companion object {
        val Arqs = TransportFactory { ArqsTransport.fromConfig(it) }
    }
}

/** One client per server record, retired records included, so their links can still be revoked. */
internal class TransportCache(
    private val credentials: CredentialSource,
    private val factory: TransportFactory,
) {
    private data class Key(val serverId: Int, val origin: String, val endpoint: String, val credentialRef: String)

    private val clients = HashMap<Key, TransportPort>()

    /** The kind of the latest failure to make a client. */
    @Volatile var lastFailure: String? = null
        private set

    @Synchronized
    fun transport(server: ServerEntity): TransportPort? {
        val endpoint = server.defaultEndpoint ?: return null
        val key = Key(server.id, server.origin, endpoint, server.credentialRef)
        clients[key]?.let { return it }
        return try {
            val apiKey = credentials.apiKey(server.credentialRef) ?: return null
            factory.create(TransportConfig(server.origin, apiKey, UUID.fromString(endpoint)))
                .also { clients[key] = it }
        } catch (e: Exception) {
            lastFailure = e.javaClass.simpleName
            null // only the type is kept: the message may carry the origin or credential
        }
    }

    @Synchronized
    fun reconnect() = clients.values.forEach { it.reconnect() }

    @Synchronized
    fun close() {
        for (client in clients.values) {
            try {
                (client as? Closeable)?.close()
            } catch (_: Exception) {
                // Shutting down.
            }
        }
        clients.clear()
    }
}

/** Everything that depends on the current enrollment; rebuilt when the server record changes. */
internal class Binding(
    val serverId: Int?,
    val origin: String,
    val endpoint: UUID?,
    val transport: TransportPort?,
    val acceptor: InboundAcceptor?,
    val dispatcher: InboundDispatcher?,
    val coordinator: PairingCoordinator,
    /** What [coordinator]'s client saw, for retry pacing; null without a client. */
    val observed: ObservedTransport?,
)

/** Keeps what pairing results do not carry: the server's retry hint and a refused link code. */
internal class ObservedTransport(private val inner: TransportPort) : TransportPort by inner {
    @Volatile var retryAfterSeconds: Long? = null
        private set
    @Volatile var codeRefused = false
        private set

    fun reset() {
        retryAfterSeconds = null
        codeRefused = false
    }

    override suspend fun redeemLink(code: String, endpoint: UUID): TransportResult<RouteLink> =
        note(inner.redeemLink(code, endpoint)).also {
            if (it is TransportResult.Failed && it.kind in REFUSALS) codeRefused = true
        }

    override suspend fun listLinks(): TransportResult<List<RouteLink>> = note(inner.listLinks())

    override suspend fun revokeLink(id: UUID): TransportResult<Unit> = note(inner.revokeLink(id))

    private fun <T> note(result: TransportResult<T>): TransportResult<T> {
        if (result is TransportResult.Failed) result.retryAfterSeconds?.let { retryAfterSeconds = it }
        return result
    }

    private companion object {
        /** A single-use code answered like this will never work. */
        val REFUSALS = setOf(TransportFailure.Invalid, TransportFailure.NotFound, TransportFailure.Conflict)
    }
}

/**
 * The transport of the outbound workflow, which lives as long as the database while enrollments
 * change. A packet is only handed to the client that owns its origin endpoint; otherwise the
 * failure is transient, so a switched or unavailable enrollment never stops a message permanently.
 */
internal class ActiveTransport(private val binding: () -> Binding, private val health: RuntimeHealth) : TransportPort {
    override suspend fun submit(packet: CarrierPacket): TransportResult<SubmissionReceipt> {
        val current = binding()
        val transport = current.transport?.takeIf { current.endpoint == packet.from } ?: return unavailable().also {
            health.failed(RuntimeHealth.Area.Sending, "no connection for this message's server")
        }
        return transport.submit(packet).also {
            when (it) {
                is TransportResult.Ok -> health.sent()
                is TransportResult.Failed -> {
                    val reason = "the server did not take a packet: " + it.kind.name
                    if (it.kind.unanswered) health.sendUnanswered(reason) else health.failed(RuntimeHealth.Area.Sending, reason)
                }
            }
        }
    }

    override suspend fun poll(waitSeconds: Int, limit: Int): TransportResult<List<Delivery>> =
        binding().transport?.poll(waitSeconds, limit) ?: unavailable()

    override suspend fun ackReceived(deliveryId: UUID): TransportResult<Unit> =
        binding().transport?.ackReceived(deliveryId) ?: unavailable()

    override suspend fun requestLink(endpoint: UUID): TransportResult<LinkOffer> =
        binding().transport?.requestLink(endpoint) ?: unavailable()

    override suspend fun redeemLink(code: String, endpoint: UUID): TransportResult<RouteLink> =
        binding().transport?.redeemLink(code, endpoint) ?: unavailable()

    override suspend fun listLinks(): TransportResult<List<RouteLink>> =
        binding().transport?.listLinks() ?: unavailable()

    override suspend fun revokeLink(id: UUID): TransportResult<Unit> =
        binding().transport?.revokeLink(id) ?: unavailable()

    private fun unavailable() = TransportResult.Failed(TransportFailure.Temporary)
}

/** No answer came, so nothing is known about what the server thinks of the request. */
internal val TransportFailure.unanswered: Boolean
    get() = this == TransportFailure.Temporary || this == TransportFailure.Uncertain
