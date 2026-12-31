package us.voidpoint.arqs.chat.runtime.links

import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import us.voidpoint.arqs.chat.contract.Admission
import us.voidpoint.arqs.chat.contract.ChatError
import us.voidpoint.arqs.chat.contract.ErrorCode
import us.voidpoint.arqs.chat.contract.LinkFixResult
import us.voidpoint.arqs.chat.contract.NextAction
import us.voidpoint.arqs.chat.core.inbound.PacketRoute
import us.voidpoint.arqs.chat.core.outbound.OutboundSealer
import us.voidpoint.arqs.chat.core.outbound.SealResult
import us.voidpoint.arqs.chat.core.outbound.sealedPacket
import us.voidpoint.arqs.chat.core.ports.RouteLink
import us.voidpoint.arqs.chat.core.ports.TransportFailure
import us.voidpoint.arqs.chat.core.ports.TransportPort
import us.voidpoint.arqs.chat.core.ports.TransportResult
import us.voidpoint.arqs.chat.runtime.lifecycle.RoomLifecycleStore
import us.voidpoint.arqs.chat.runtime.pairing.CODE_LIFETIME_SECONDS
import us.voidpoint.arqs.chat.runtime.pairing.CODE_SKEW_SECONDS
import us.voidpoint.arqs.chat.runtime.storage.ChatStore
import us.voidpoint.arqs.chat.runtime.storage.ContactEntity
import us.voidpoint.arqs.chat.runtime.storage.LinkFixEntity
import us.voidpoint.arqs.chat.runtime.storage.RouteState
import us.voidpoint.arqs.chat.runtime.storage.Trust

/** How long the side that entered a code keeps asking. */
internal const val CHECK_MS = 10 * 60_000L

/** A link made with a code of ours whose user has said nothing for this long is somebody else's. */
internal const val STRANGER_MS = 2 * 60_000L

/** As [CHECK_MS], over a link that the server already had. */
private const val EXISTING_MS = 2 * 60_000L

private const val SKEW_MS = CODE_SKEW_SECONDS * 1_000
private const val WATCH_MS = 15_000L
private const val RETRY_MS = 5_000L

/** How often to ask an unreachable server about a link that may be left there. Nobody waits for it. */
private const val LEFT_RETRY_MS = 15 * 60_000L

/** Pauses between repeats of a challenge. */
private val REPEATS_MS = listOf(10_000L, 20_000L, 40_000L, 60_000L)

/** Past the deadline by this much the check ends even if the inbox could never be read to its end. */
private const val GIVE_UP_MS = 3_600_000L

/** How long a finished fix answers a repeated challenge. */
private const val KEEP_MS = 24 * 3_600_000L
private const val CHALLENGE_TTL_SECONDS = 3_600
private const val RESPONSE_TTL_SECONDS = 86_400

/** The server account in use. */
class LinkAccount(
    val serverId: Int,
    val origin: String,
    val endpoint: UUID,
    val transport: TransportPort,
    /** Whether a pairing attempt owns a link, or could turn out to. */
    val pairingMayOwn: (RouteLink) -> Boolean,
)

/** Whether this row's code could still have made a link that is not on its list. */
private fun LinkFixEntity.codeCounts(now: Long) = code != null && (now <= codeExpiresAtMs + SKEW_MS || strangerLinkId != null)

private fun LinkFixEntity.known(link: RouteLink) = link.id.toString() in codeKnown.split(',')

/**
 * A code was sent to the server, its answer was lost, and then the check ended: the server may have made a link that
 * nobody here knows. This is remembered until a listing shows it.
 */
private val LinkFixEntity.mayHaveLeftLink get() = entered == null && redeemStarted && linkId == null

private fun ids(links: List<RouteLink>) = links.joinToString(",") { it.id.toString() }

/** Whether Fix link uses [link] or could have made it. Pairing then leaves it alone. */
internal fun ChatStore.fixMayUse(link: RouteLink, nowMs: Long): Boolean = linkFixDao().all().any {
    val id = link.id.toString()
    it.linkId == id || it.peerLinkId == id || it.strangerLinkId == id ||
        it.codeCounts(nowMs) && link.from.toString() == it.localEndpoint && !it.known(link) ||
        it.linkId == null && it.redeemStarted && link.to.toString() == it.localEndpoint &&
        id !in it.enteredKnown.orEmpty().split(',')
}

/**
 * Fix link: replaces the lost server link of a contact whose identity is still trusted, without
 * pairing again. One side makes an ordinary link code, the other redeems it. The link then becomes
 * the contact's route only through [LinkCheck] messages under the existing trust, one from each side:
 * the side that entered the code asks over the new link, the side that made it answers. Trust, the
 * contact and the history are never touched.
 *
 * Everything is kept in [LinkFixEntity] before it is acted on, so any step can be repeated after a
 * restart. [receive] runs inside the acceptance transaction; the rest calls the server and is
 * serialized here.
 */
class LinkFixer(
    private val chat: ChatStore,
    private val sealer: OutboundSealer,
    private val account: () -> LinkAccount?,
    private val clock: () -> Long,
    /** Something can be done now; see [step]. */
    private val wake: () -> Unit,
    /** A contact's link became active. Called at least once, outside any transaction. */
    private val onActive: suspend (contactId: String) -> Unit,
) {
    private val working = Mutex()
    private val dao get() = chat.linkFixDao()
    private val random = SecureRandom()
    private val lifecycle = RoomLifecycleStore(chat)

    /** Ends whose packets on a link of ours were refused: not the contact a code was made for. */
    private val refused = ConcurrentHashMap<UUID, Long>()

    /** When this run made a contact's code, counted like [refused]: a later code can be for somebody refused earlier. */
    private val made = ConcurrentHashMap<String, Long>()
    private val order = AtomicLong()

    private fun refuse(end: UUID) = refused.put(end, order.incrementAndGet()) == null

    /** Whether this end was refused when all of these codes were already open. */
    private fun refusedFor(end: UUID, open: List<LinkFixEntity>): Boolean {
        val at = refused[end] ?: return false
        return open.all { (made[it.contactId] ?: 0) < at }
    }

    /** When the inbox was last read to its end. */
    @Volatile private var inboxEmptyAt = 0L

    fun inboxEmpty() { inboxEmptyAt = clock() }

    /** A packet from this end was refused for good. [sender] is its verified identity, or null without one. */
    fun packetRefused(from: UUID, sender: String?) {
        val open = dao.all().filter { it.codeCounts(clock()) }
        if (open.isEmpty()) return
        // Whatever the contact itself sent does not make it a stranger.
        val contact = sender?.let { chat.installationDao().contactByActiveIdentity(it)?.id }
        if (open.none { it.contactId == contact } && refuse(from)) wake()
    }

    // Commands

    /** Contacts whose code may be the one that somebody else used up. Asked for again, they get a new one. */
    private val doubtful: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    suspend fun getCode(contactId: String): Admission<Unit> = working.withLock {
        val account = account() ?: return rejected(ErrorCode.Temporary, NextAction.Retry)
        val contact = contact(contactId) ?: return rejected(ErrorCode.ReplacementRequired)
        val now = clock()
        val before = row(contact, account)
        // One with time left is shown again.
        if (before?.code != null && !before.codeClosed && before.peerLinkId == null && before.strangerLinkId == null &&
            contactId !in doubtful && before.codeExpiresAtMs > now + 60_000
        ) {
            change(contactId) { it.copy(result = null) }
            return Admission.Accepted(Unit)
        }
        clearRetired(contactId, account)?.let { return it }
        val links = when (val listed = account.transport.listLinks()) {
            is TransportResult.Ok -> listed.value
            is TransportResult.Failed -> return failed(listed)
        }
        // An earlier code's leftovers are not mistaken for a use of the new one.
        for (link in links) {
            if (before?.codeCounts(now) != true || link.from != account.endpoint || before.known(link) || !free(link, "", account)) continue
            val result = account.transport.revokeLink(link.id)
            if (result is TransportResult.Failed && result.kind != TransportFailure.NotFound) return failed(result)
        }
        val offer = when (val requested = account.transport.requestLink(account.endpoint)) {
            is TransportResult.Ok -> requested.value
            is TransportResult.Failed -> return failed(requested)
        }
        val row = (row(contact, account) ?: fresh(contact, account)).copy(
            code = offer.code,
            codeExpiresAtMs = offer.expiresAtEpochSeconds?.let { it * 1_000 } ?: (now + CODE_LIFETIME_SECONDS * 1_000),
            codeClosed = false, codeKnown = ids(links), strangerLinkId = null,
            peerRandom = null, peerLinkId = null, peerEndpoint = null, answered = false, result = null,
            updatedAtMs = now,
        )
        made[contactId] = order.incrementAndGet()
        chat.inTransaction { dao.save(row) }
        doubtful.remove(contactId)
        wake()
        Admission.Accepted(Unit)
    }

    suspend fun enterCode(contactId: String, text: String): Admission<Unit> {
        working.withLock {
            val account = account() ?: return rejected(ErrorCode.Temporary, NextAction.Retry)
            val contact = contact(contactId) ?: return rejected(ErrorCode.ReplacementRequired)
            val now = clock()
            val before = row(contact, account)
            if (before?.entered != null) return Admission.Accepted(Unit)
            if (before?.mayHaveLeftLink == true) when (val listed = account.transport.listLinks()) {
                is TransportResult.Ok -> removeLeft(before, account, listed.value)
                is TransportResult.Failed -> return failed(listed)
            }
            val code = text.filterNot { it.isWhitespace() || it == '-' }.uppercase()
            val wrong = when {
                code.length !in 4..32 || code.any { it !in 'A'..'Z' && it !in '0'..'9' } -> LinkFixResult.WrongCode
                dao.all().any { it.code == code } -> LinkFixResult.OwnCode
                else -> null
            }
            if (wrong == null) clearRetired(contactId, account)?.let { return it }
            chat.inTransaction {
                val row = (row(contact, account) ?: fresh(contact, account)).copy(result = null, updatedAtMs = now)
                dao.save(
                    if (wrong != null) row.copy(result = wrong.name) else row.copy(
                        entered = code, enteredKnown = null, redeemStarted = false, linkId = null, linkEndpoint = null,
                        linkOwned = false, attempts = 0, nextAtMs = 0, deadlineMs = now + CHECK_MS,
                        random = ByteArray(LinkCheck.RANDOM_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) },
                    ),
                )
            }
        }
        // The first answer of the server is worth waiting for.
        step()
        wake()
        return Admission.Accepted(Unit)
    }

    /**
     * Lets nothing under way link the contact any more, without waiting for a server call that is
     * running. [cancel] or the next [step] clears up what is left.
     */
    fun stop(contactId: String) = chat.inTransaction {
        change(contactId) {
            it.copy(codeClosed = true, peerRandom = null, peerLinkId = null, peerEndpoint = null, random = null, deadlineMs = 0)
        }
    }

    /** Ends what is under way. The server cannot take a code back, so a link made with it is still removed. */
    suspend fun cancel(contactId: String): Admission<Unit> = working.withLock {
        chat.inTransaction {
            val row = dao.fix(contactId) ?: return@inTransaction
            endEntry(row, null)
            change(contactId) { it.copy(codeClosed = true, peerRandom = null, peerLinkId = null, peerEndpoint = null, result = null) }
        }
        wake()
        Admission.Accepted(Unit)
    }

    fun acknowledge(contactId: String): Admission<Unit> {
        chat.inTransaction { change(contactId) { it.copy(result = null) } }
        return Admission.Accepted(Unit)
    }

    // Received messages

    /**
     * Records a verified [check]. False refuses it. Call inside the transaction that records its
     * acceptance: a valid response makes the link active together with it.
     */
    fun receive(check: LinkCheck, sender: String, relationshipId: String, route: PacketRoute): Boolean {
        val contact = chat.installationDao().contactByActiveIdentity(sender)?.takeIf { usable(it) } ?: return false
        if (contact.relationshipId != relationshipId) return false
        val row = dao.fix(contact.id)?.takeIf { it.relationshipId == relationshipId && it.localEndpoint == route.to.toString() }
        return when (check.kind) {
            LinkCheck.Kind.Challenge ->
                check.challenger == route.from && check.responder == route.to && challenged(contact, row, check)
            LinkCheck.Kind.Response ->
                check.responder == route.from && check.challenger == route.to && row != null && answered(contact, row, check)
        }
    }

    private fun challenged(contact: ContactEntity, row: LinkFixEntity?, check: LinkCheck): Boolean {
        val now = clock()
        val link = check.linkId.toString()
        val repeated = row != null && row.peerRandom == check.random && row.peerLinkId == link &&
            row.peerEndpoint == check.challenger.toString()
        val open = row?.code != null && !row.codeClosed && now <= row.codeExpiresAtMs + SKEW_MS
        when {
            repeated -> dao.save(row!!.copy(answered = false, updatedAtMs = now))
            open && !elsewhere(contact.id, link) -> dao.save(
                row!!.copy(
                    peerRandom = check.random, peerLinkId = link, peerEndpoint = check.challenger.toString(),
                    answered = false, updatedAtMs = now,
                ),
            )
            // Another contact used a code that was not made for them.
            dao.all().any { it.contactId != contact.id && it.codeCounts(now) } -> refuse(check.challenger)
            else -> return false
        }
        wake()
        return true
    }

    private fun answered(contact: ContactEntity, row: LinkFixEntity, check: LinkCheck): Boolean {
        val link = check.linkId.toString()
        if (row.entered == null || row.attempts == 0 || row.random != check.random || row.linkId != link ||
            row.linkEndpoint != check.responder.toString() || elsewhere(contact.id, link)
        ) return false
        val origin = chat.transportDao().server(row.serverId)?.origin ?: return false
        if (!chat.publishRoute(origin, contact.id, check.linkId, check.challenger, check.responder, clock())) return false
        dao.save(finished(row).copy(
            entered = null, enteredKnown = null, redeemStarted = false, random = null, linkId = null, linkEndpoint = null,
        ))
        wake()
        return true
    }

    /** The link is active. A code of ours for the same contact is no longer needed. */
    private fun finished(row: LinkFixEntity) =
        row.copy(result = LinkFixResult.Fixed.name, settled = false, codeClosed = true, updatedAtMs = clock())

    /**
     * Whether a packet of this contact came over a link that is about to become its route. It is
     * then kept until that is decided.
     */
    fun expects(contactId: String, route: PacketRoute): Boolean {
        val row = dao.fix(contactId)?.takeIf { it.localEndpoint == route.to.toString() } ?: return false
        return row.entered != null && row.linkEndpoint == route.from.toString() ||
            row.peerLinkId != null && !row.answered && row.peerEndpoint == route.from.toString()
    }

    // Work

    /** Whether something is under way that needs the app to keep running, and until when at most. */
    fun openUntil(row: LinkFixEntity): Long? = listOfNotNull(
        row.deadlineMs.takeIf { row.entered != null },
        (row.codeExpiresAtMs).takeIf { row.code != null && !row.codeClosed },
        (row.updatedAtMs + STRANGER_MS).takeIf { row.peerLinkId != null && !row.answered },
    ).maxOrNull()?.takeIf { it > clock() }

    /**
     * When [step] is needed next while the app is not running, or null. Unlike a running app this
     * does not look for a stranger's link until the code has run out.
     */
    fun nextDueMs(): Long? = dao.all().mapNotNull { due(it, watching = false) }.minOrNull()

    private fun due(row: LinkFixEntity, watching: Boolean = true): Long? {
        val now = clock()
        return listOfNotNull(
            now.takeIf { !row.settled || row.peerLinkId != null && !row.answered },
            row.nextAtMs.takeIf { row.entered != null || row.mayHaveLeftLink },
            (now + WATCH_MS).takeIf { watching && row.codeCounts(now) },
            (row.codeExpiresAtMs + SKEW_MS).takeIf { row.code != null },
        ).minOrNull()
    }

    /**
     * Does what can be done now, for every contact. Returns the pause before the next call, or null
     * when nothing is open.
     */
    suspend fun step(): Long? = working.withLock {
        val rows = dao.all()
        if (rows.isEmpty()) return null
        val account = account() ?: return RETRY_MS.takeIf { rows.any { due(it) != null } }
        for (row in rows) if (!belongs(row, account)) drop(row, account)
        val now = clock()
        if (dao.all().any { row -> due(row) != null }) {
            when (val listed = account.transport.listLinks()) {
                is TransportResult.Ok -> {
                    for (row in dao.all()) if (row.mayHaveLeftLink) removeLeft(row, account, listed.value)
                    for (row in dao.all()) if (row.entered != null && row.nextAtMs <= now) ask(row.contactId, account, listed.value)
                    for (row in dao.all()) if (row.peerLinkId != null && !row.answered) answer(row, account, listed.value)
                    watch(account, listed.value)
                }
                is TransportResult.Failed -> {
                    // Without the server nothing is known, except that the time is over.
                    for (row in dao.all()) if (row.entered != null && row.linkId == null && now > row.deadlineMs) {
                        chat.inTransaction { endEntry(row, LinkFixResult.NoServer) }
                    }
                    for (row in dao.all()) if (row.mayHaveLeftLink) {
                        chat.inTransaction { change(row.contactId) { it.copy(nextAtMs = now + LEFT_RETRY_MS) } }
                    }
                }
            }
        }
        for (row in dao.all()) {
            if (!row.settled) {
                onActive(row.contactId)
                chat.inTransaction { change(row.contactId) { it.copy(settled = true) } }
            } else if (due(row) == null && row.result == null && now - row.updatedAtMs !in 0..KEEP_MS) {
                dao.delete(row.contactId)
            }
        }
        // What is still due at once has just failed.
        dao.all().mapNotNull(::due).minOrNull()?.let { due -> (due - clock()).takeIf { it > 0 } ?: RETRY_MS }
    }

    /** The side that entered the code: redeems it, then asks until the other side has answered. */
    private suspend fun ask(contactId: String, account: LinkAccount, links: List<RouteLink>) {
        val row = redeemed(dao.fix(contactId) ?: return, account, links) ?: return
        val now = clock()
        val link = row.linkId ?: return
        val remote = UUID.fromString(row.linkEndpoint)
        if (row.attempts > 0 && links.none { it.id.toString() == link }) {
            // The other side removed it.
            return chat.inTransaction { endEntry(row, LinkFixResult.NoAnswer) }
        }
        if (now > row.deadlineMs) {
            // An answer may still lie in the inbox.
            if (inboxEmptyAt < row.deadlineMs && now < row.deadlineMs + GIVE_UP_MS) {
                return save(contactId) { it.copy(nextAtMs = now + RETRY_MS) }
            }
            return chat.inTransaction { endEntry(row, if (row.linkOwned) LinkFixResult.NoAnswer else LinkFixResult.CodeUsedUp) }
        }
        val check = LinkCheck(
            LinkCheck.Kind.Challenge, checkNotNull(row.random), UUID.fromString(link), account.endpoint, remote,
        )
        // Counted first: the answer can arrive before the server has confirmed the question.
        save(contactId) { it.copy(attempts = it.attempts + 1, nextAtMs = now + REPEATS_MS[minOf(row.attempts, REPEATS_MS.lastIndex)]) }
        if (!send(check, row, account, remote, CHALLENGE_TTL_SECONDS)) save(contactId) { it.copy(nextAtMs = now + RETRY_MS) }
    }

    /** The row once its link is known; null while it is not, or when the code was no use. */
    private suspend fun redeemed(row: LinkFixEntity, account: LinkAccount, links: List<RouteLink>): LinkFixEntity? {
        if (row.linkId != null) return row
        val known = row.enteredKnown ?: ids(links)
        fun end(result: LinkFixResult): LinkFixEntity? = chat.inTransaction { endEntry(row, result, sure = true) }.let { null }
        fun use(link: RouteLink, owned: Boolean): LinkFixEntity? {
            val other = other(link, account)
            // The server names only links of this account.
            if (other == null) return end(LinkFixResult.NoAnswer)
            save(row.contactId) {
                it.copy(
                    linkId = link.id.toString(), linkEndpoint = other.toString(), linkOwned = owned,
                    // A link the server already had proves nothing about the code, so it gets less time.
                    deadlineMs = if (owned) it.deadlineMs else minOf(it.deadlineMs, clock() + EXISTING_MS),
                )
            }
            return dao.fix(row.contactId)
        }
        fun made(now: List<RouteLink>) = made(row.contactId, known, account, now)
        if (row.redeemStarted) made(links)?.let { return use(it, owned = true) }
        if (clock() > row.deadlineMs) return end(LinkFixResult.NoServer)
        save(row.contactId) { it.copy(enteredKnown = known, redeemStarted = true) }
        val result = account.transport.redeemLink(checkNotNull(row.entered), account.endpoint)
        if (result is TransportResult.Ok) return use(result.value, owned = true)
        result as TransportResult.Failed
        when (result.kind) {
            TransportFailure.NotFound, TransportFailure.Invalid, TransportFailure.Oversize -> return end(LinkFixResult.WrongCode)
            TransportFailure.Conflict -> Unit
            else -> {
                val pause = (result.retryAfterSeconds?.coerceIn(0, 600) ?: 0) * 1_000
                save(row.contactId) { it.copy(nextAtMs = clock() + maxOf(RETRY_MS, pause)) }
                return null
            }
        }
        // Used up, run out, or the server already has a link between the two: that one is then checked.
        val after = (account.transport.listLinks() as? TransportResult.Ok)?.value ?: run {
            save(row.contactId) { it.copy(nextAtMs = clock() + RETRY_MS) }
            return null
        }
        if (row.redeemStarted) made(after)?.let { return use(it, owned = true) }
        val existing = existing(row.contactId, account, after) ?: return end(LinkFixResult.CodeUsedUp)
        return use(existing, owned = false)
    }

    /** The link of a redemption whose answer was lost. */
    private fun made(contactId: String, known: String, account: LinkAccount, links: List<RouteLink>) = links.singleOrNull {
        it.to == account.endpoint && it.id.toString() !in known.split(',') && free(it, contactId, account)
    }

    /** See [mayHaveLeftLink]. */
    private fun removeLeft(row: LinkFixEntity, account: LinkAccount, links: List<RouteLink>) = chat.inTransaction {
        // An unknown link may as well be the one another contact's code is waiting for.
        if (dao.all().any { it.entered != null && it.redeemStarted && it.linkId == null }) {
            change(row.contactId) { it.copy(nextAtMs = clock() + RETRY_MS) }
            return@inTransaction
        }
        made(row.contactId, row.enteredKnown.orEmpty(), account, links)?.let { link ->
            lifecycle.condemnLink(
                row.contactId, account.serverId, link.id.toString(), row.localEndpoint, other(link, account).toString(), clock(),
            )
        }
        change(row.contactId) { it.copy(enteredKnown = null, redeemStarted = false) }
    }

    /** A link to this contact that the server already has. */
    private fun existing(contactId: String, account: LinkAccount, links: List<RouteLink>): RouteLink? {
        val transport = chat.transportDao()
        transport.activeRoute(contactId)?.let { route -> links.find { it.id.toString() == route.linkId } }?.let { return it }
        val usable = links.filter { free(it, contactId, account) }
        val ends = strings(
            "SELECT DISTINCT remoteEndpoint FROM route WHERE contactId = ? AND serverId = ?", contactId, account.serverId.toString(),
        )
        return usable.find { other(it, account).toString() in ends } ?: usable.singleOrNull()
    }

    /** Whether nothing else has or may claim this link. */
    private fun free(link: RouteLink, contactId: String, account: LinkAccount): Boolean =
        other(link, account) != null && !chat.transportDao().hasRouteRow(link.id.toString()) &&
            dao.all().none { it.contactId != contactId && link.id.toString() in listOf(it.linkId, it.peerLinkId) } &&
            !account.pairingMayOwn(link)

    /** The side that made the code: answers a challenge once the server confirms the link it names. */
    private suspend fun answer(row: LinkFixEntity, account: LinkAccount, links: List<RouteLink>) {
        val remote = UUID.fromString(row.peerEndpoint)
        val link = links.find { it.id.toString() == row.peerLinkId && other(it, account) == remote }
        val current = chat.transportDao().activeRoute(row.contactId)?.linkId == row.peerLinkId
        if (link == null || !current && !free(link, row.contactId, account)) {
            // Not a link that can be used. The code stays open for the right one.
            return save(row.contactId) { it.copy(peerRandom = null, peerLinkId = null, peerEndpoint = null) }
        }
        val check = LinkCheck(LinkCheck.Kind.Response, checkNotNull(row.peerRandom), link.id, remote, account.endpoint)
        // Sent before the link becomes active, so that it arrives ahead of the waiting messages.
        if (!send(check, row, account, remote, RESPONSE_TTL_SECONDS)) return
        chat.inTransaction {
            val now = dao.fix(row.contactId) ?: return@inTransaction
            // Blocked, removed, cancelled or asked anew meanwhile.
            if (now.peerRandom != row.peerRandom || now.peerLinkId != row.peerLinkId || contact(row.contactId) == null) return@inTransaction
            if (chat.publishRoute(account.origin, row.contactId, link.id, account.endpoint, remote, clock())) {
                // If this side entered a code too, the same link now serves both.
                endEntry(now, null)
                dao.fix(row.contactId)?.let { dao.save(finished(it).copy(answered = true)) }
            }
        }
    }

    /** The side that made a code: finds links made with it by somebody else, and notices when it ran out. */
    private suspend fun watch(account: LinkAccount, links: List<RouteLink>) {
        for (link in links) {
            val id = link.id.toString()
            val rows = dao.all().filter { it.codeCounts(clock()) && !it.known(link) }
            if (rows.isEmpty() || link.from != account.endpoint || !free(link, "", account)) continue
            val now = clock()
            val since = rows.find { it.strangerLinkId == id }?.strangerSinceMs ?: now
            for (row in rows) if (row.strangerLinkId == null) save(row.contactId) { it.copy(strangerLinkId = id, strangerSinceMs = now) }
            // A code that was cancelled has no rightful user any more.
            val open = rows.filter { !it.codeClosed }
            if (open.isNotEmpty() && !refusedFor(link.to, open) && now - since in 0..STRANGER_MS) continue
            when (val result = account.transport.revokeLink(link.id)) {
                is TransportResult.Failed -> if (result.kind != TransportFailure.NotFound) continue
                is TransportResult.Ok -> Unit
            }
            refused.remove(link.to)
            if (rows.size > 1) open.forEach { doubtful.add(it.contactId) }
            for (row in rows) save(row.contactId) {
                // The server does not say which of several codes made the link, so the others are not lost with it.
                if (rows.size > 1) return@save it.copy(strangerLinkId = null)
                it.copy(
                    code = null, codeClosed = true, strangerLinkId = null,
                    result = if (it.codeClosed) it.result else LinkFixResult.UsedByOther.name,
                )
            }
        }
        for (row in dao.all()) {
            if (row.code == null) continue
            // The link is gone, or it has become the contact's.
            val open = links.any { it.id.toString() == row.strangerLinkId && free(it, "", account) }
            if (row.strangerLinkId != null && !open) save(row.contactId) { it.copy(strangerLinkId = null) }
            if (!open && clock() > row.codeExpiresAtMs + SKEW_MS && (row.peerLinkId == null || row.answered)) save(row.contactId) {
                it.copy(code = null, codeClosed = true, result = if (it.codeClosed) it.result else LinkFixResult.CodeExpired.name)
            }
        }
    }

    /** False when it should be tried again. A link that is gone shows in the next listing. */
    private suspend fun send(check: LinkCheck, row: LinkFixEntity, account: LinkAccount, to: UUID, ttl: Int): Boolean {
        val envelope = (sealer.seal(row.relationshipId, check.encode()) as? SealResult.Sealed)?.envelope ?: return false
        return account.transport.submit(sealedPacket(account.endpoint, to, ttl, envelope)) is TransportResult.Ok
    }

    // State

    /** Verified and unblocked, with the relationship of the pairing still in place. */
    private fun usable(contact: ContactEntity) = !contact.blocked && contact.retiredAtMs == null &&
        contact.trust == Trust.Verified && contact.relationshipId != null && contact.activeIdentityId != null

    private fun contact(id: String): ContactEntity? = chat.installationDao().contact(id)?.takeIf(::usable)

    private fun belongs(row: LinkFixEntity, account: LinkAccount) = row.serverId == account.serverId &&
        row.localEndpoint == account.endpoint.toString() && contact(row.contactId)?.relationshipId == row.relationshipId

    private fun row(contact: ContactEntity, account: LinkAccount) = dao.fix(contact.id)?.takeIf { belongs(it, account) }

    private fun fresh(contact: ContactEntity, account: LinkAccount) = LinkFixEntity(
        contactId = contact.id, relationshipId = checkNotNull(contact.relationshipId), serverId = account.serverId,
        localEndpoint = account.endpoint.toString(), updatedAtMs = clock(),
    )

    /** The contact was blocked, removed or paired anew, or the account is another one. */
    private fun drop(row: LinkFixEntity, account: LinkAccount) = chat.inTransaction {
        val same = row.serverId == account.serverId && row.localEndpoint == account.endpoint.toString()
        if (same) endEntry(row, null)
        // A link may still be made with the code, and must then be removed.
        if (same && (row.codeCounts(clock()) || dao.fix(row.contactId)?.mayHaveLeftLink == true)) change(row.contactId) { it.copy(codeClosed = true, peerLinkId = null, result = null) }
        else dao.delete(row.contactId)
    }

    /** Ends the entered code's check. A link made for it is revoked by the ordinary cleanup. */
    private fun endEntry(row: LinkFixEntity, result: LinkFixResult?, /** The server's answer is known. */ sure: Boolean = false) {
        if (row.entered == null) return
        val lost = !sure && row.redeemStarted && row.linkId == null
        if (row.linkOwned && row.linkId != null && !chat.transportDao().hasRouteRow(row.linkId)) {
            lifecycle.condemnLink(
                row.contactId, row.serverId, row.linkId, row.localEndpoint, checkNotNull(row.linkEndpoint), clock(),
            )
        }
        change(row.contactId) {
            it.copy(
                entered = null, enteredKnown = it.enteredKnown.takeIf { lost }, redeemStarted = lost, random = null, linkId = null,
                linkEndpoint = null, linkOwned = false, attempts = 0, nextAtMs = 0, result = result?.name,
            )
        }
    }

    private fun change(contactId: String, change: (LinkFixEntity) -> LinkFixEntity) {
        dao.fix(contactId)?.let { dao.save(change(it).copy(updatedAtMs = clock())) }
    }

    private fun save(contactId: String, change: (LinkFixEntity) -> LinkFixEntity) =
        chat.inTransaction { change(contactId, change) }

    /** Whether this link is recorded for another contact, or as one of this contact that was given up. */
    private fun elsewhere(contactId: String, linkId: String): Boolean {
        val transport = chat.transportDao()
        return transport.hasRouteRow(linkId) && transport.activeRoute(contactId)?.linkId != linkId
    }

    private fun other(link: RouteLink, account: LinkAccount): UUID? = when {
        !link.bidirectional || link.from == link.to -> null
        link.from == account.endpoint -> link.to
        link.to == account.endpoint -> link.from
        else -> null
    }

    /**
     * Links of this contact that were given up but that the server still has would stand in the way
     * of a new one, so they are revoked first.
     */
    private suspend fun clearRetired(contactId: String, account: LinkAccount): Admission.Rejected? {
        val transport = chat.transportDao()
        val rows = strings(
            "SELECT id FROM route WHERE contactId = ? AND localEndpoint = ? AND activeKey IS NULL",
            contactId, account.endpoint.toString(),
        ).mapNotNull(transport::route)
        if (rows.isEmpty()) return null
        val live = when (val listed = account.transport.listLinks()) {
            is TransportResult.Ok -> listed.value.map { it.id.toString() }.toSet()
            is TransportResult.Failed -> return failed(listed)
        }
        for (row in rows) {
            if (row.linkId !in live) continue
            val result = account.transport.revokeLink(UUID.fromString(row.linkId))
            if (result is TransportResult.Failed && result.kind != TransportFailure.NotFound) return failed(result)
            transport.updateRoute(row.copy(status = RouteState.Revoked, updatedAtMs = clock()))
        }
        return null
    }

    private fun strings(sql: String, vararg args: String): List<String> =
        chat.supportDatabase().query(sql, arrayOf<Any>(*args)).use { cursor ->
            generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toList()
        }

    private fun failed(result: TransportResult.Failed): Admission.Rejected = when (result.kind) {
        TransportFailure.RateLimited -> rejected(ErrorCode.RateLimited, NextAction.Retry)
        TransportFailure.Unauthorized -> rejected(ErrorCode.SetupRequired, NextAction.OpenSettings)
        else -> rejected(ErrorCode.Temporary, NextAction.Retry)
    }

    private fun rejected(code: ErrorCode, next: NextAction = NextAction.Review) =
        Admission.Rejected(ChatError(code, next == NextAction.Retry, next))
}
