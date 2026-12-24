package us.voidpoint.arqs.chat.runtime.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class TransportRouteDaoTest : StorageTest() {
    @Test
    fun routeQueriesIncludeRetiredRowsWithoutTreatingThemAsActive() {
        val contactId = "contact-${UUID.randomUUID()}"
        val activeLinkId = UUID.randomUUID().toString()
        val retiredLinkId = UUID.randomUUID().toString()
        val activeRoute = RouteEntity(
            id = UUID.randomUUID().toString(),
            linkId = activeLinkId,
            contactId = contactId,
            serverId = 1,
            localEndpoint = "local",
            remoteEndpoint = "remote",
            status = RouteState.Active,
            generation = 2,
            activeKey = contactId,
            createdAtMs = 1,
            updatedAtMs = 1,
            retiredAtMs = null,
        )
        val retiredRoute = activeRoute.copy(
            id = UUID.randomUUID().toString(),
            linkId = retiredLinkId,
            generation = 7,
            activeKey = null,
            retiredAtMs = 2,
        )
        store.inTransaction {
            store.transportDao().insertRoute(activeRoute)
            store.transportDao().insertRoute(retiredRoute)
        }

        val dao = store.transportDao()
        assertEquals(7L, dao.latestRouteGeneration(contactId))
        assertNull(dao.latestRouteGeneration("missing-contact"))
        assertEquals(listOf(retiredLinkId), dao.retiredRouteLinkIds())
        assertTrue(dao.hasRouteRow(activeLinkId))
        assertTrue(dao.hasRouteRow(retiredLinkId))
        assertFalse(dao.hasRouteRow("missing-link"))
        assertTrue(dao.hasActiveRouteRow(activeLinkId))
        assertFalse(dao.hasActiveRouteRow(retiredLinkId))
    }
}
