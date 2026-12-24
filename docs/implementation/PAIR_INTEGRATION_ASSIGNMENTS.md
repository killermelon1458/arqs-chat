# PAIR integration assignments from independent review

These are required application and package responsibilities from the independent review of PAIR commit `865572aa604af35ba65fc41a791228e71d62c054`. Update each task's acceptance criteria before that package starts. PAIR development acceptance does not satisfy final security acceptance.

| Review item | Owning package(s) | Required behavior and acceptance |
| --- | --- | --- |
| I1 — Contact/conversation publication | WIREUP; PAIR-R3 | Publish the contact and conversation before `retryPairingRoute`. Recover and publish a paired-but-unpublished identity without creating duplicate contacts or changing trust. |
| I2 — Cancel response review | UI | On the inviting device, dismiss/cancel a response review without calling `declinePairing` or cancelling the invitation. A forged/wrong response must not invalidate the genuine pending invitation. |
| I3 — Response QR timing | UI | Display the approved response without waiting for `retryPairingRoute` or other network work. Route failure must not block response presentation. |
| I4 — Unfinished approvals and inbound gate | PAIR-R3; WIREUP; IN | Expose recoverable approvals, including committed engine relationships awaiting publication. Inbound acceptance requires a published, unblocked contact; an active engine relationship alone is insufficient. |
| I5 — Blocked-contact enforcement | PAIR-R12 / PAIR | Reject blocked identities during PAIR import/approval, with a regression proving callers cannot restore trust by bypassing UI checks. |
| I6 — Disconnect, block, remove and replace | LIFE; PAIR; WIREUP | Persist local disable/block before asynchronous revocation; call `keepIdentityOnly` for route-pending sessions; retain retired-route evidence and revoke only owned links; do not allow stale promotion after lifecycle change. |
| I7 — Replacement target | PAIR; UI | Reject replacement IDs for an unrelated peer. Offer identity continuity only as an explicit, clearly explained user decision; preserve existing trust on failure. |
| I8 — Caller hygiene | UI; WIREUP | Pass the actual `PairingSource`; construct one coordinator per process and rebuild it after enrollment; never log `PairingSession`, artifacts, or link codes. Add source-mismatch and redaction/lifecycle tests where owned. |

Shared contract work and route persistence query ownership stay with the coordinator until the approved interface changes are integrated. `IN` and `OUT` remain blocked until the PAIR correction is integrated and the task registry records their exact accepted base. See the individual task pages and [release blockers](PAIR_RELEASE_BLOCKERS.md).
