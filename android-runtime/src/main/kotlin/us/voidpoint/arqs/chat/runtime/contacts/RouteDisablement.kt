package us.voidpoint.arqs.chat.runtime.contacts

import us.voidpoint.arqs.chat.core.lifecycle.CleanupJob
import us.voidpoint.arqs.chat.core.lifecycle.CleanupKind
import us.voidpoint.arqs.chat.runtime.storage.ChatStore

/**
 * Whether the user disconnected, blocked or removed this contact while it was bound to
 * [relationshipId]. Such a relationship never regains a route. Read from the job LIFE commits with
 * the disable, which is kept once done; generic cleanup must not delete it. A later relationship is
 * unaffected, and a route that is merely absent or was retired by pairing is not a disable.
 */
fun ChatStore.isRouteDisabled(contactId: String, relationshipId: String): Boolean =
    transportDao().cleanupTask(
        CleanupJob.storageId(CleanupKind.RouteSessions, contactId, relationshipId),
    ) != null
