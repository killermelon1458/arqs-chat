# PAIR-R5 route repair design (proposal)

**Status:** Owner decided 2026-12-24: **option D**, revoke the replaced link on promotion. This replaces the earlier amendment to decision 5; retention of the previous link is dropped. The repair window, disable rules and orphan-link cleanup stay. Route-only stays disabled until its security review passes.

## Basis in pinned E2EE `8c83d1a`

Unsigned wrapper route fields are not authenticated by a fingerprint match. No public byte-signing API was found, but `seal(relationshipId, payload)` signs context, relationship, sender, recipient, message ID and payload, then encrypts to the pinned peer. `open()` verifies without committing replay state; `acceptVerified()` accepts once. There is no built-in expiry. This proves the peer's key, not that a relay link exists, so `listLinks` verification is still required.

## Wire shape

`arqschat1:` JSON: `v=1`, `kind`, `mode=route_only`, `exchange_id`, `reference` (response only), `sealed` (base64url envelope). No cleartext route, fingerprint or `e2ee_artifact`. Sealed payload: `arqschat-route1\n` plus strict JSON.

- Both: `type`, `exchange_id`, `mode`, `origin`, `issued_at`, `expires_at`. Inner values must match the wrapper.
- Offer: `offer_endpoint`, `link_code`.
- Response: `offer_digest` (SHA-256 of offer payload), `offer_endpoint`, `answer_endpoint`, `link_id`.

The responder redeems and verifies the link before exporting the response, because the link ID does not exist earlier.

**Expiry bounds.** `issued_at` and `expires_at` are integer epoch seconds. Reject at import and approval unless `0 < expires_at - issued_at <= 600`, `issued_at <= now + 120` and `now <= expires_at + 120`. A response's `expires_at` must not exceed its offer's. An already committed approval may finish after expiry.

**Carrier rejection.** A verified payload starting with `arqschat-route1\n` is never passed to `acceptVerified`, so no replay state is committed. `InboundAcceptor.receive` releases it as rejected. The `VERIFIED` branch of `reprocessDeferred` adds it to `refused` and records the refusal; the engine's non-accepting handler leaves its custody entry to expire.

## States

Offerer: `Invitation` (lifetime the earlier of 10 minutes and code expiry) → `Response` (opened, digest matches) → `Paired/Pending` (approved) → `Active` (link verified, contact and route snapshot unchanged).

Responder: `Review` → `Paired/Pending` → redeem or adopt the single exact non-retired link → `Active`, response exportable and re-exportable.

Approval reuses `ApprovalIntent`: re-open and recheck, persist intent with message ID and digest, `acceptVerified` with a no-op handler, persist `Paired`. `DUPLICATE` succeeds only for the session holding that intent. Starting repair abandons older route-only and route-pending sessions for the contact, and their cleanup must not revoke the new link or a retained previous link. `keepIdentityOnly` excludes route-only sessions today, so repair needs its own `abandonRepairs(contactId)`.

## Replacing the previous link (owner decision 5)

### Relay constraint

The pinned relay (`471ddc7`, `arqs-server/app/main.py`, `redeem_link_code`) allows one active link per endpoint pair: a second redemption answers 409 (`duplicate active link`). So:

- **Same endpoint pair** (expired code, lost reply, one side lost its route row): the existing link is adopted or, if already revoked, replaced. There is no second link and nothing to retain. Never schedule cleanup for a link ID equal to the active one.
- **Condemned link on the same pair** (a retired row of this contact whose link the relay still lists: pending cleanup, or falsely detected as revoked, RT-R1): it blocks redemption and may not be adopted again. Revoke it before the offer is requested or redeemed. If that fails, report cleanup pending and do not redeem.
- **Different endpoint pair:** the only case with a previous link to retain.
- **Repair back to an older pair:** a retired row of this contact, retained ones included, whose endpoints equal the pair being repaired is condemned. Revoke it before redemption and finish its `RouteUnconfirmed` job; the link being replaced then follows the normal rules.

In the current code an enrollment has one default endpoint, and it changes only with a new enrollment (for example a server switch away and back). The side that moved retired and scheduled revocation of its old links then (existing lifecycle rule, unchanged by this design), and no longer polls the old endpoint. A retained previous link therefore normally matters only to the side that did **not** move, and cannot carry traffic in both directions.

### Conflict: inbound on the previous link

**Retaining** the previous link at the relay, never sending on it, is compatible with the one-active-route rule: the app has one active route row and the previous one is a retired row.

**Accepting** inbound on it conflicts with "V1 one active ARQS route/contact" and with binding every inbound packet to the active route: it is a second live binding. This design does not choose. Current code would permanently reject and acknowledge such a packet, losing it.

| Option | Effect |
| --- | --- |
| A. Retain at the relay only; neither send nor accept | No rule changes. Retention only delays revocation; anything the peer sends on the old pair is not delivered |
| B. Receive-only previous binding until confirmation or the deadline | Old-pair packets are delivered. Needs an explicit exception to the route rule and the inbound binding rule |
| C. Responder does not promote on redemption: old route stays active, new one is a candidate until authenticated traffic arrives on it | No early switch of sending. Still two receive bindings; needs a candidate state, and the offerer must send first |
| D. Revoke on promotion after all | Simplest; reverses decision 5, justified only by the relay constraint above |

Revocation on the relay does not remove packets already queued: `revoke_link` only marks the link and its directed routes. They stay pollable until ACK or expiry, so retaining the link (A) delivers nothing extra to the app compared with revoking it (D). What the app then does with them is decided by its route binding, not by the retention.

**Reviewer recommendation:** D, which reverses the owner's amendment; otherwise A. The choice is the owner's.

The retention mechanics below are the same for A and B. C would replace the responder's promotion rule. Under D the retained row, `RouteUnconfirmed`, `RouteAnnounce` and their storage are not needed; the replaced link gets its `Link` job at promotion, and the repair window and disable rules still apply.

### Retention and confirmation

At each route-only promotion, in the same app transaction:

1. If the replaced active route has another link ID, leave its row retired (`activeKey` null, status unchanged, excluded from adoption). Do not schedule its `Link` job.
2. Create the job `RouteUnconfirmed(contactId, newRouteId)`, due at promotion plus 7 days (the packet TTL; proposed). Create it also when the pair is unchanged, so the peer gets its confirmation.
3. Create the job `RouteAnnounce(contactId, newRouteId)`, due now.

Steps 2 and 3 apply even when the route row is unchanged (`publishRoute` returns early today). Session link cleanup must treat a link held by a retained row as referenced; only the jobs below and a disable revoke it.

**Traffic.** `RouteAnnounce` sends the current own-name `profile.v1` on the new route in a **freshly sealed** envelope with a new packet ID, under the normal outbound retry policy. `queueProfile` reuses the old envelope after a route change, which the peer may already have accepted (a duplicate does not confirm), so the outbound engine needs an explicit announce operation. No wire type is added. Without an own name nothing is sent and only ordinary messages or receipts can confirm.

**Confirmation.** A newly accepted (not duplicate, not rejected) authenticated envelope from the contact whose carrier `from`/`to` equal the new active route's endpoints. Record it inside the acceptance transaction: mark `RouteUnconfirmed` confirmed and due. When it runs, it schedules `Link` jobs for the contact's retained rows, then announces once more. That second announce lets the peer confirm if the first one reached us before we promoted. Later traffic triggers nothing, so each side sends at most two per promotion.

**Deadline without confirmation.** Schedule the `Link` jobs for the retained rows anyway and finish; do not announce. The new route stays active and unconfirmed (`remoteCompletionKnown` false); messages show only the evidence actually received. No automatic rollback and no new offer. The user can repair again.

**Storage (options A to C only).** A `RouteUnconfirmed` job is one `cleanup_task` row:

| Value | Stored as |
| --- | --- |
| New route row ID and retained row ID (empty if none) | `target` = `newRouteId\|retainedRowId` (`targetId`, and part of the job ID) |
| Original deadline | `nextAttemptAtMs`; a replacement job copies it with the retained row ID |
| Confirmed flag | New `CleanupJob.confirmed`, persisted as `terminalReason = "confirmed"` |

`schedule()` resets `nextAttemptAtMs`, so creating or replacing this job needs a store operation that sets the deadline, and `schedule()` must not be used to re-arm it. The job only schedules local `Link` jobs, so it has no remote backoff of its own.

**Restart and clock.** Jobs, rows and announce outbox items are persisted, so maintenance resumes them; restart never resets a deadline. A deadline is wall-clock time. Setting the clock back never makes it due early; whenever a deadline is more than 7 days ahead of now, rewrite it as now plus 7 days. The same rule bounds `RepairWindow`. A clock set forward can end either early. A failed revocation follows the existing `Link` job backoff and parking.

**Repeated repair.** At most one retained previous link per contact. If the route being replaced is itself still unconfirmed and an older row is retained, revoke the unconfirmed one at once and keep the older one with its original deadline. Otherwise the replaced link becomes the retained one and any older retained link is revoked. Re-adopting the same link (lost response, then a new offer) restarts confirmation and announce but not a retained link's deadline.

### Traffic arriving before the offerer imports

The responder promotes and announces before the offerer has imported the response. If the pair differs, the offerer's `InboundAcceptor` today rejects that packet permanently; with no active route after a disconnect it does the same. When the offer is created, the offerer records `RepairWindow` with `target` = `sessionId|offerEndpoint` and a 7-day deadline.

While it is open, a packet from that verified, unblocked contact **addressed to the offer's own endpoint** that fails only on route mismatch, or on a disabled and absent route, is retained (`RouteUnavailable`), not rejected. Other destinations follow current rules. Retained packets count against the known inbox limit (IN-R2).

The window closes when the offerer promotes (in the same transaction), at its deadline, or on disable. **Disconnect with a window open** completes the window and abandons the repair session: retained and later packets then follow current disconnect rules (permanent reject and ACK on their next delivery), and the response can no longer be promoted. An offer made after the disconnect opens a new window.

### Block, disconnect and remove

All three revoke every link of the contact at once, regardless of confirmation (retried while offline):

- `retireRoutes` already takes every row not `Revoked`, including a retained one, and schedules its `Link` job.
- The existing `RouteSessions`, `PeerSessions` and `ServerSessions` jobs must also abandon the route-only sessions in their scope and clean up the links they own (`PairingRouteSessions` skips route-only today). Disable also completes `RouteUnconfirmed`, `RouteAnnounce` and `RepairWindow`.
#### Orphan links from offers

An **outstanding offer** is every offer of ours whose link code has not expired (plus the 120-second skew), whatever became of its session: pending, cancelled, abandoned, expired session, invitation, combined or route-only. An unreadable or quarantined row may hold one and its code expiry cannot be read, so it counts as outstanding. An ended offer also counts until its cleanup has listed once after code expiry.

- `mayHaveLink` must be true for every session holding its own offer code, including an unanswered route-only offer. Today it requires `offeredEndpoint`, and `revokeOwnedLinks` returns without it.
- With no peer endpoint, candidates are listed links of the offer's local endpoint that are absent from its baseline and not claimed by any route row or other session.
- Revoke a candidate only when no other outstanding offer could have created it; otherwise leave it and disclose it. An unreadable row keeps cleanup pending, as now. A quarantined row makes such a candidate retained and disclosed.
- A repair offer that expires unimported or is superseded by a newer offer never revokes its orphan link: it is disclosed and left for the next repair to adopt (owner decision 6). An orphan is also left while another live repair for the same contact could adopt it.
- After an explicit cancel, block, disconnect, remove or server switch, cleanup stays pending until code expiry plus skew and then **lists again** before finishing, because the relay has no code cancellation and redemption stays possible until then (server default 600 seconds). An empty earlier listing does not finish it.
- Inbound stays rejected locally throughout.

## Persistence and schema

- **No Room schema or contract change.** Retained links are existing retired `route` rows. The jobs are `cleanup_task` rows.
- **Flag, coordinator approval needed:** three new `CleanupKind` values (`RouteUnconfirmed`, `RouteAnnounce`, `RepairWindow`) in `core`. An earlier build cannot read them. These jobs are not user-visible cleanup: `pendingCleanup`, `retryCleanup` and the outstanding count returned by `runCleanup` must exclude them, or a retry would end retention early.
- **`else` branches:** `RoomLifecycleStore.type` ends in `else -> ContactRemove`, so give each new kind an explicit branch (`CleanupType.Other`). `LifecycleEngine.sessionScope` returns null for unknown kinds, which is correct for these; `attempt` needs a branch for each.
- **Downgrade:** an earlier build's `jobs()` calls `CleanupKind.valueOf` on every unfinished row and throws. While any new-kind job is unfinished, that build cannot recover or run any lifecycle cleanup (including block revocation), does not retry pairing routes, fails to schedule, and reports an error after a disable has already committed. Completed rows are not read. Downgrade is therefore unsupported.
- **Session payload** (encrypted blob): add the sealed envelope, offer digest, approval message ID and expected link ID, all with defaults so existing rows decode.

## Ownership

| Files | Change |
| --- | --- |
| `runtime/pairing/`: `PairingArtifact`, `PairingSession`, `PairingSessionStore`, `PairingCoordinator`, `PairingRouteCoordinator` | Sealed wire shape, states, condemned-link revocation, `abandonRepairs`, promotion and jobs |
| `core/lifecycle/`: `LifecyclePorts`, `LifecycleEngine`; `runtime/lifecycle/`: `RoomLifecycleStore`, `PairingRouteSessions` | New job kinds; block, disconnect, remove |
| `core/outbound/OutboundEngine` | Fresh-seal announce |
| `runtime/acceptance/InboundAcceptor` | Confirmation and repair window |
| `runtime/platform/ChatRuntime` | Run jobs; retry route-only sessions (`retryRoutes` excludes them today); keep `routeOnlyEnabled` default false |
| Tests of the above; pairing specification text | |

`core/outbound` and acceptance are also owned by IN-FIX. The coordinator serializes this after IN-FIX and grants the shared paths.

## Acceptance cases

Expired: terminal, new offer. Lost redemption reply: list first, otherwise stay `Pending`. Lost response: re-export, or a new offer adopts the existing link. Replayed or reflected artifact: rejected. Ambiguous links or wrong origin, endpoint, link or direction: fail closed. Stale generation: `repairCurrent` at approval and in `promote`. Block, disconnect, remove: rechecked at import, approval and promotion. Repair never creates, rotates or revokes trust, and relay state alone releases no queued sends. `PAIRING_DEFERRED` on import asks to finish pairing and takes no custody. A route change detected while an offer is outstanding (relay revocation, or a contact update) fails the stale check: the user makes a new offer. Stop `applyProfile` advancing `contact.updatedAtMs`, so an announce does not cause this.

Previous link, each with a fake relay that enforces one link per pair:

1. Same pair: adopt, no second link, no cleanup of the active link.
2. Condemned same-pair link: revoked before redemption; revocation failure means no redemption.
3. Different pair: previous link stays after promotion on both orderings; revoked only for that contact, only after a new accepted envelope on the new pair.
4. Duplicate, rejected, wrong-pair or other-contact traffic does not confirm; a reused envelope is not used for announce.
5. Responder traffic before import is retained, then accepted; outside the window current rules apply.
6. No confirmation: revoked at the deadline, not before, including across restart and clock set backwards.
7. Crash between promotion and announce, and between confirmation and revocation.
8. Repeated repair: never more than one retained link; original deadline kept.
9. Block, disconnect and remove during retention, during an unanswered offer and after redemption: all attributable links revoked at once, offline retry, ambiguous link retained and disclosed. Other contacts' links untouched.
10. At most two announces per side per promotion.
11. Previous-pair inbound: per the owner's choice above.
12. Redemption after cancel or block but before code expiry is found by the later listing and revoked; cleanup does not finish before expiry plus skew. Repeat with a second offer outstanding (cancelled, invitation, combined, unreadable, quarantined): no wrong revocation.
13. Route payload over the carrier, direct and deferred: rejected, no replay record.
14. Window: closes on promotion, ignores other destination endpoints, ends on disconnect. Expiry bounds at each limit.
15. Repair back to an older pair revokes the retained link before redemption.

## Changes needed

- `recoverPending` must not pass a sealed envelope to `inspectArtifact`.
- `PairingArtifact`: route-only requires `sealed`, forbids `route` and `e2ee_artifact`.
- Session: envelope, digest, message ID, expected link ID.
- `publishRoute` must fail, not return silently, when the contact or active server row is missing.
- IN must reject a route payload arriving over the carrier without committing replay state.
- No contract, schema or E2EE adapter change (see Persistence and schema). The pairing specification's route-only and `peer_fingerprint` text must be replaced.

## Depends on R3

Published contact and server row on both sides, unpublished-session recovery, ownerless-trust resolution, stable route generations (cleared for development at `651d02d`). `contact.updatedAtMs` is part of the stale check: route and relationship changes advance it, presentation and profile changes must not. R4 is not a prerequisite.

## Owner decisions

| # | Decision | Recommendation |
| --- | --- | --- |
| 1 | Sealed payload replaces the unsigned route section | Accept |
| 2 | Keep trust-method selection for repair | Keep (specification requires it) |
| 3 | Responder approves the offer before the link ID exists; offerer approves it in the response | Accept |
| 4 | Repair response is shown only after networking (differs from I3) | Accept |
| 5 | Revoke the replaced link | **Amended:** not on promotion. Keep it until authenticated traffic from that contact arrives over the new link, then revoke only that contact's previous link. Block, disconnect and remove still revoke all the contact's links at once |
| 6 | Possible orphan link if the response is never imported | Accept; next repair adopts it |
| 7 | Lifetime and clock skew | 10 minutes and 2 minutes |

Decisions 1, 2, 3, 4, 6 and 7 are approved as recommended (2026-12-24). Decision 5 as amended is designed above. `routeOnlyEnabled` stays false until the release gate passes.

### Open questions

1. Inbound on the previous link: option A, B, C or D above.
2. Is 7 days the right deadline, and is revoking at the deadline right? The alternative keeps the link until the next repair, disconnect, block or remove, which is not time-bounded.
3. Is it acceptable that an unattributable link from an unanswered offer is left in place and disclosed after block or remove?
