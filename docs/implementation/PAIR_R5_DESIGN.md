# PAIR-R5 route repair design (proposal)

**Status:** Proposed 2026-12-24 by a read-only design agent. Owner decisions recorded 2026-12-24 (see the last section). Design revision and independent review pending; not implemented. Route-only stays disabled. Requirements remain in [PAIR-R5](tasks/PAIR-R5.md).

## Basis in pinned E2EE `8c83d1a`

Unsigned wrapper route fields are not authenticated by a fingerprint match. No public byte-signing API was found, but `seal(relationshipId, payload)` signs context, relationship, sender, recipient, message ID and payload, then encrypts to the pinned peer. `open()` verifies without committing replay state; `acceptVerified()` accepts once. There is no built-in expiry. This proves the peer's key, not that a relay link exists, so `listLinks` verification is still required.

## Wire shape

`arqschat1:` JSON: `v=1`, `kind`, `mode=route_only`, `exchange_id`, `reference` (response only), `sealed` (base64url envelope). No cleartext route, fingerprint or `e2ee_artifact`. Sealed payload: `arqschat-route1\n` plus strict JSON.

- Both: `type`, `exchange_id`, `mode`, `origin`, `issued_at`, `expires_at`. Inner values must match the wrapper.
- Offer: `offer_endpoint`, `link_code`.
- Response: `offer_digest` (SHA-256 of offer payload), `offer_endpoint`, `answer_endpoint`, `link_id`.

The responder redeems and verifies the link before exporting the response, because the link ID does not exist earlier.

## States

Offerer: `Invitation` (lifetime the earlier of 10 minutes and code expiry) → `Response` (opened, digest matches) → `Paired/Pending` (approved) → `Active` (link verified, contact and route snapshot unchanged).

Responder: `Review` → `Paired/Pending` → redeem or adopt the single exact non-retired link → `Active`, response exportable and re-exportable.

Approval reuses `ApprovalIntent`: re-open and recheck, persist intent with message ID and digest, `acceptVerified` with a no-op handler, persist `Paired`. `DUPLICATE` succeeds only for the session holding that intent. Starting repair abandons older route-pending sessions for the contact (`keepIdentityOnly`), and their cleanup must not revoke the new link.

## Acceptance cases

Expired: terminal, new offer. Lost redemption reply: list first, otherwise stay `Pending`. Lost response: re-export, or a new offer adopts the existing link. Replayed or reflected artifact: rejected. Ambiguous links or wrong origin, endpoint, link or direction: fail closed. Stale generation: `repairCurrent` at approval and in `promote`. Block, disconnect, remove: rechecked at import, approval and promotion. Trust is never created, rotated or revoked, and relay state alone releases no queued sends. `PAIRING_DEFERRED` on import asks to finish pairing and takes no custody.

## Changes needed

- `recoverPending` must not pass a sealed envelope to `inspectArtifact`.
- `PairingArtifact`: route-only requires `sealed`, forbids `route` and `e2ee_artifact`.
- Session: envelope, digest, message ID, expected link ID.
- `publishRoute` must fail, not return silently, when the contact or active server row is missing.
- IN must reject a route payload arriving over the carrier without committing replay state.
- No contract, schema or E2EE adapter change expected. The pairing specification's route-only and `peer_fingerprint` text must be replaced.

## Depends on R3

Published contact and server row on both sides, unpublished-session recovery, ownerless-trust resolution, stable route generations. `contact.updatedAtMs` is part of the stale check, so agree what bumps it. R4 is not a prerequisite.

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

Decisions 1, 2, 3, 4, 6 and 7 are approved as recommended (2026-12-24). For decision 5 the design must define what happens when the confirming traffic never arrives, including restart, repeated repair and bounded cleanup. If it conflicts with the one-active-route rule or another invariant, stop that item and report options. `routeOnlyEnabled` stays false until the release gate passes.
