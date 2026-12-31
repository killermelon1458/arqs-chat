package us.voidpoint.arqs.chat.core.outbound

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.core.ports.TransportFailure

class CodexDisconnectTest {
    @Test fun lateFailureMustNotRestartADisconnectedText() = runBlocking {
        val h = Harness()
        val id = h.send()
        h.transport.failure = TransportFailure.Temporary
        h.transport.beforeReturn = {
            // OutboxDao.halt while the transport still owns the reservation.
            h.unavailable(ErrorCode.RouteUnavailable)
            h.store.transaction {
                h.store.updateItem(h.item(id).copy(
                    state = OutboundState.Failed, nextAttemptAtMs = null,
                    lastError = ErrorCode.RouteUnavailable.name,
                ))
            }
        }
        h.engine.drain()
        h.transport.beforeReturn = {}
        h.transport.failure = null
        h.path = h.path.copy(routeId = "fixed", generation = 2)
        h.now += 3_600_000
        h.engine.drain()
        assertEquals(1, h.transport.submitted.size)
        assertEquals(OutboundState.Failed, h.item(id).state)
    }
}
