# PAIR-R5 route repair design (proposal)

> **Historical.** This route repair was never switched on and was removed in 0.29.0. [Fix link](FIX_LINK_DESIGN.md) replaces it.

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

Approval reuses `ApprovalIntent`: re-open and recheck, persist intent with message ID and digest, `acceptVerified` with a no-op handler, persist `Paired`. `DUPLICATE` succeeds only for the session holding that intent. Starting repair abandons older route-only and route-pending sessions for the contact, and their cleanup must not revoke the new link. `keepIdentityOnly` excludes route-only sessions today, so repair needs its own `abandonRepairs(contactId)`.

## Replacing the previous link (owner decision 5, option D)

The replaced link is revoked on promotion. Nothing retains it, sends on it or accepts from it.

**Relay constraint.** The pinned relay (`471ddc7`, `arqs-server/app/main.py`, `redeem_link_code`) allows one active link per endpoint pair. So:

- **Same endpoint pair with the link still usable** (lost reply, one side lost its route row): it is adopted. Never revoke a link ID equal to the active one.
- **Condemned link** (a retired row of this contact whose link the relay still lists, including a replaced one whose job has not run): revoke it before the offer is requested or redeemed. If that fails, report cleanup pending and do not redeem. Repairing back to a previously replaced pair works this way.

**Promotion.** In the app transaction that records the new route, a previous active route with another link ID is retired as `CleanupPending` and gets its own `Link` job. Only that link: never "all other routes". The job is persisted, retried with the normal backoff and resumed after restart. Route rows keep their server reference and are not deleted.

**Inbound on the replaced route.** A new authenticated packet from a verified, unblocked contact that does not match the active route but does match an earlier route of that contact is refused (acknowledged as rejected) and counted in the deferred ledger as a refused loss before it is released. No replay record is committed. If the loss cannot be recorded, the packet stays on the server. Already accepted packets, blocked contacts and endpoint pairs that never were a route are not counted. A packet addressed to an endpoint this installation no longer uses is refused before it is opened and is not counted.

**Traffic before the offerer imports.** The responder promotes before the offerer has imported the response. If the pair differs, or after a disconnect, the offerer would reject that packet. When the offer is created, the offerer records `RepairWindow` with `target` = `sessionId|offerEndpoint` and a 7-day deadline.

While it is open, a packet from that verified, unblocked contact **addressed to the offer's own endpoint** that fails only on route mismatch, or on a disabled and absent route, is retained (`RouteUnavailable`), not rejected. Other destinations follow current rules. Retained packets count against the known inbox limit (IN-R2).

The window closes when the offerer promotes (in the same transaction), at its deadline, or on disable. **Disconnect with a window open** completes the window and abandons the repair session: retained and later packets then follow current disconnect rules, and the response can no longer be promoted. An offer made after the disconnect opens a new window.

**Clock.** A window deadline more than 7 days ahead of now is rewritten as now plus 7 days; setting the clock back never extends it beyond that.

### Block, disconnect and remove

All three revoke every link of the contact at once (retried while offline):

- `retireRoutes` already takes every row not `Revoked`, including a replaced one, and schedules its `Link` job.
- The existing `RouteSessions`, `PeerSessions` and `ServerSessions` jobs must also abandon the route-only sessions in their scope and clean up the links they own. Disable also completes `RepairWindow`.

#### Orphan links from offers

An **outstanding offer** is every offer of ours whose link code has not expired (plus the 120-second skew), whatever became of its session: pending, cancelled, abandoned, expired session, invitation, combined or route-only. An unreadable or quarantined row may hold one and its code expiry cannot be read, so it counts as outstanding. An ended offer also counts until its cleanup has listed once after code expiry.

- `mayHaveLink` must be true for every session holding its own offer code, including an unanswered route-only offer. Today it requires `offeredEndpoint`, and `revokeOwnedLinks` returns without it.
- With no peer endpoint, candidates are listed links of the offer's local endpoint that are absent from its baseline and not claimed by any route row or other session.
- Revoke a candidate only when no other outstanding offer could have created it; otherwise leave it and disclose it. An unreadable row keeps cleanup pending, as now. A quarantined row makes such a candidate retained and disclosed.
- A repair offer that expires unimported or is superseded by a newer offer never revokes its orphan link: it is disclosed and left for the next repair to adopt (owner decision 6). An orphan is also left while another live repair for the same contact could adopt it.
- After an explicit cancel, block, disconnect, remove or server switch, cleanup stays pending until code expiry plus skew and then **lists again** before finishing, because the relay has no code cancellation and redemption stays possible until then (server default 600 seconds). An empty earlier listing does not finish it.
- Inbound stays rejected locally throughout.

## Persistence and schema

- **No Room schema or contract change.** Replaced links are existing retired `route` rows with `Link` jobs. `RepairWindow` is a `cleanup_task` row.
- **One new `CleanupKind` (`RepairWindow`, coordinator approved).** It is not user-visible cleanup: `pendingCleanup`, `retryCleanup` and the outstanding count of `runCleanup` exclude it. `RoomLifecycleStore.type` maps it to `CleanupType.Other`.
- **Downgrade:** an earlier build cannot read the new kind, so downgrade is unsupported while such a job is unfinished.
- **Session payload** (encrypted blob): the added fields all have defaults so existing rows decode.

## Ownership

| Files | Change |
| --- | --- |
| `runtime/pairing/`: `PairingArtifact`, `PairingSession`, `PairingSessionStore`, `PairingCoordinator`, `PairingRouteCoordinator` | Sealed wire shape, states, condemned-link revocation, `abandonRepairs`, promotion and jobs |
| `core/lifecycle/`: `LifecyclePorts`, `LifecycleEngine`; `runtime/lifecycle/`: `RoomLifecycleStore`, `PairingRouteSessions` | Repair window kind; replaced-route job; block, disconnect, remove |
| `runtime/acceptance/InboundAcceptor` | Repair window; loss on a replaced route |
| `runtime/platform/ChatRuntime` | Run jobs; retry route-only sessions; keep `routeOnlyEnabled` default false |
| Tests of the above; pairing specification text | |

Acceptance is also owned by IN-FIX. The coordinator serializes this after IN-FIX and grants the shared paths.

## Acceptance cases

Expired: terminal, new offer. Lost redemption reply: list first, otherwise stay `Pending`. Lost response: re-export, or a new offer adopts the existing link. Replayed or reflected artifact: rejected. Ambiguous links or wrong origin, endpoint, link or direction: fail closed. Stale generation: `repairCurrent` at approval and in `promote`. Block, disconnect, remove: rechecked at import, approval and promotion. Repair never creates, rotates or revokes trust, and relay state alone releases no queued sends. `PAIRING_DEFERRED` on import asks to finish pairing and takes no custody. A route change detected while an offer is outstanding (relay revocation, or a contact update) fails the stale check: the user makes a new offer. `applyProfile` does not advance `contact.updatedAtMs`, so a shared name does not cause this.

Previous link, each with a fake relay that enforces one link per pair:

1. Same pair: adopt, no second link, no cleanup of the active link.
2. Condemned same-pair link: revoked before redemption; revocation failure means no redemption.
3. Different pair: only the replaced link is revoked after promotion, on both sides; offline retry and restart. Other links untouched.
4. Repair back to a previously replaced pair works.
5. Responder traffic before import is retained, then accepted; outside the window current rules apply.
6. Traffic on the replaced route from a verified, unblocked contact: counted once as a loss, no replay record. Blocked contact or unknown pair: not counted.
7. Block, disconnect and remove with a replacement pending, during an unanswered offer and after redemption: all attributable links revoked, offline retry, ambiguous link retained and disclosed. Other contacts' links untouched.
8. Redemption after cancel or block but before code expiry is found by the later listing and revoked; cleanup does not finish before expiry plus skew. Repeat with a second offer outstanding (cancelled, invitation, combined, unreadable, quarantined): no wrong revocation.
9. Route payload over the carrier, direct and deferred: rejected, no replay record.
10. Window: closes on promotion, ignores other destination endpoints, ends on disconnect. Expiry bounds at each limit.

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
| 2 | Keep trust-method selection for repair | Superseded 2026-12-24: one confirmation, no method (owner feedback A1) |
| 3 | Responder approves the offer before the link ID exists; offerer approves it in the response | Accept |
| 4 | Repair response is shown only after networking (differs from I3) | Accept |
| 5 | Revoke the replaced link | **Option D:** revoke it on promotion (owner, 2026-12-24; replaces the retention amendment) |
| 6 | Possible orphan link if the response is never imported | Accept; next repair adopts it |
| 7 | Lifetime and clock skew | 10 minutes and 2 minutes |

Decisions 1, 3, 4, 6 and 7 are approved as recommended (2026-12-24). Decision 5 is option D. Decision 2 is superseded by the single confirmation. `routeOnlyEnabled` stays false until the release gate passes.

### Open question

Is it acceptable that an unattributable link from an unanswered offer is left in place and disclosed after block or remove?
