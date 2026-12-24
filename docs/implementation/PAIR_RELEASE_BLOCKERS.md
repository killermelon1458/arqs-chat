# PAIR release blockers

Development acceptance and final security acceptance are separate gates. The owner authorized PAIR development acceptance at `865572aa604af35ba65fc41a791228e71d62c054` based on the independent Claude review and its reproduced 223-test offline gate. That authorization does not clear any blocker below. Route-only remains disabled.

| ID | Release blocker | Current disposition |
| --- | --- | --- |
| R1 | Old pairing-session discard must not revoke an established published relationship or its route. | Corrected in PAIR-R12 commit `ffe2a0b823350199be647cbbcc392bbf739445bd`; targeted independent review found no significant issue; 226-test offline gate and APK assembly passed. Integrated at `1d7fbd3574375613e43f222e63c3f8dd5f819cd6`; development blocker cleared, subject to final SEC review. |
| R2 | A stale/cancelled session must not claim or revoke a relationship another session created. | Corrected in PAIR-R12 commit `ffe2a0b823350199be647cbbcc392bbf739445bd`; crash/restart double-discard regression passes; targeted review found no significant issue; 226-test offline gate and APK assembly passed. Integrated at `1d7fbd3574375613e43f222e63c3f8dd5f819cd6`; development blocker cleared, subject to final SEC review. |
| R3 | Recover paired-but-unpublished identities and provide safe, explicitly user-approved resolution of ownerless trust. | Ready: PAIR-R3 now includes contact publication and recovery and no longer waits for WIREUP; required before release. |
| R4 | Distinguish temporary session unavailability from permanent corruption; quarantine permanently unreadable rows without blocking unrelated pairing/cleanup or losing ownership claims. | Registered as a bounded persistence/recovery task; sequence after R3 to avoid overlapping session-recovery ownership; required before release. |
| R5 | Complete and independently qualify authenticated route repair (or an equivalent authenticated re-offer). | Mandatory V1 release gate; route-only stays disabled until it passes. |
| SEC | Independent capable security/durability acceptance of the integrated candidate. | Outstanding; required before release regardless of test counts or development acceptance. |

Keep this register current when corrections are assigned, validated, independently reviewed and integrated. No blocker may be marked resolved from a worker report alone; record the accepted commit and reproducible evidence. See the [complete independent review](PAIR_INDEPENDENT_REVIEW_865572.md) and [integration assignments](PAIR_INTEGRATION_ASSIGNMENTS.md).

## Inbound delivery blockers (from IN review)

| ID | Release blocker | Current disposition |
| --- | --- | --- |
| IN-R1 | Silent or unrecoverable loss after transport ACK: the 24-hour deferral window is shorter than the 7-day TTL, quota and clock refusals discard with only a count, no UI shows that count, and recovery relies on sender retry. The owner does not accept this as a delivery guarantee. | Open. Loss is recorded; needs the owner decisions in `tasks/IN.md`. |
| IN-R2 | 200 or more retained packets can hide every newer packet, because the ARQS inbox has no cursor. | Open. Needs an ARQS cursor or defer operation, or an approved custody policy for unpublished peers. |

## Lifecycle release blockers (from LIFE review)

| ID | Release blocker | Current disposition |
| --- | --- | --- |
| LIFE-R1 | A block does not survive remove and re-pair: pairing checks only non-retired contacts. | Open. PAIR-R3 work in progress covers retired rows; needs a block, remove, re-pair test at integration. |
| LIFE-R2 | After a crash, a disconnected or removed contact's pending route can be promoted unless `recover()` runs before any route retry. | Open. WIREUP ordering obligation; a durable check inside pairing is preferred. |
| LIFE-R3 | A route verified without a route row is not revoked by LIFE, and R3 re-verification could publish it on a disconnected contact. | Open. Resolve at PAIR-R3 integration. |
