# PAIR integration assignments from independent review

> **Historical.** A working record of the first pairing implementation, kept for its reasons. The current rules are in the [pairing specification](../technical/ARQS_Chat_Pairing_and_Identity_Specification.md) and the open points in the [release blockers](PAIR_RELEASE_BLOCKERS.md).

These are required application and package responsibilities from the independent review of PAIR commit `865572aa604af35ba65fc41a791228e71d62c054`. Update each task's acceptance criteria before that package starts. PAIR development acceptance does not satisfy final security acceptance.

| Review item | Owning package(s) | Required behavior and acceptance |
| --- | --- | --- |
| I1 — Contact/conversation publication | WIREUP; PAIR-R3 | Publish the contact and conversation before `retryPairingRoute`. Recover and publish a paired-but-unpublished identity without creating duplicate contacts or changing trust. |
| I2 — Cancel response review | UI | On the inviting device, dismiss/cancel a response review without calling `declinePairing` or cancelling the invitation. A forged/wrong response must not invalidate the genuine pending invitation. |
| I3 — Response QR timing | UI | Display the approved response without waiting for `retryPairingRoute` or other network work. Route failure must not block response presentation. |
| I4 — Unfinished approvals and inbound gate | PAIR-R3; WIREUP; IN | Expose recoverable approvals, including committed engine relationships awaiting publication. Only a published, unblocked contact may create/accept a Chat message or emit a delivery receipt; an active engine relationship alone is insufficient. Carrier ACK is distinct from app success: completed permanent rejection uses uniform `received`, deferred ciphertext releases server custody only after bounded durable storage, and transient without custody remains unacknowledged. WIREUP must call IN's bounded `reprocessDeferred()` after startup and confirmed contact publication. |
| I5 — Blocked-contact enforcement | PAIR-R12 / PAIR | Reject blocked identities during PAIR import/approval, with a regression proving callers cannot restore trust by bypassing UI checks. |
| I6 — Disconnect, block, remove and replace | LIFE; PAIR; WIREUP | Persist local disable/block before asynchronous revocation; call `keepIdentityOnly` for route-pending sessions; retain retired-route evidence and revoke only owned links; do not allow stale promotion after lifecycle change. |
| I7 — Replacement target | PAIR; UI | Reject replacement IDs for an unrelated peer. Offer identity continuity only as an explicit, clearly explained user decision; preserve existing trust on failure. |
| I8 — Caller hygiene | UI; WIREUP | Pass the actual `PairingSource`; construct one coordinator per process and rebuild it after enrollment; never log `PairingSession`, artifacts, or link codes. Add source-mismatch and redaction/lifecycle tests where owned. |

The shared contract work and route persistence query changes, PAIR corrections and documentation reconciliation are integrated at `1d7fbd3574375613e43f222e63c3f8dd5f819cd6`. IN's initial implementation is in review on `task/IN`; the assignment, review corrections and WIREUP recovery-call obligation are in [tasks/IN.md](tasks/IN.md) and this table. The owner-approved OUT retry/TTL policy is consolidated in the technical specification; OUT's task assignment is being frozen from that policy. See the [task registry](tasks/README.md) and [release blockers](PAIR_RELEASE_BLOCKERS.md).
