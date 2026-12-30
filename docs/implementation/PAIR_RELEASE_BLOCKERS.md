# PAIR release blockers

Development acceptance and final security acceptance are separate gates. The owner authorized PAIR development acceptance at `865572aa604af35ba65fc41a791228e71d62c054` based on the independent Claude review and its reproduced 223-test offline gate. That authorization does not clear any blocker below. Route-only remains disabled.

| ID | Release blocker | Current disposition |
| --- | --- | --- |
| R1 | Old pairing-session discard must not revoke an established published relationship or its route. | Corrected in PAIR-R12 commit `ffe2a0b823350199be647cbbcc392bbf739445bd`; targeted independent review found no significant issue; 226-test offline gate and APK assembly passed. Integrated at `1d7fbd3574375613e43f222e63c3f8dd5f819cd6`; development blocker cleared, subject to final SEC review. |
| R2 | A stale/cancelled session must not claim or revoke a relationship another session created. | Corrected in PAIR-R12 commit `ffe2a0b823350199be647cbbcc392bbf739445bd`; crash/restart double-discard regression passes; targeted review found no significant issue; 226-test offline gate and APK assembly passed. Integrated at `1d7fbd3574375613e43f222e63c3f8dd5f819cd6`; development blocker cleared, subject to final SEC review. |
| R3 | Recover paired-but-unpublished identities and provide safe, explicitly user-approved resolution of ownerless trust. | Cleared for development at `651d02d`; subject to final SEC review. 0.13.0 (security review finding 3): an approval cut short after the engine committed is finished on the next recovery, also after expiry, and unfinishable trust is listed with its fingerprint and finish, replace and remove choices. Awaiting the owner's Codex check and SEC. |
| R4 | Distinguish temporary session unavailability from permanent corruption; quarantine permanently unreadable rows without blocking unrelated pairing/cleanup or losing ownership claims. | Cleared for development at `bdc9228`, including explicit quarantine after confirmed key loss. Before release the UI must offer it and disclose retained relay links (UI, WIREUP). 0.15.0 (finding 23): set-aside pairings stay counted on screen and the prompt says trust or a server link may remain. |
| R5 | Complete and independently qualify authenticated route repair (or an equivalent authenticated re-offer). | Mandatory V1 release gate; route-only stays disabled. Sealed repair implemented and accepted for development at `319a7c5` with the gate off. Option D integrated for development (`b7ad485`). Open: `ContactPublisher.rebind` retires a different-endpoint route without revoking its link; route-only responder revocation can stale the offerer's repair (security review); replaced-route loss is not shown until WIREUP surfaces `deferredStatus()`, a repair window can hold the head of the inbox for 7 days, clock-set-back can leave a session not given up, and the security qualification. 0.15.0 (finding 22): the app now refuses replacing a contact that has another fingerprint; continuity at the coordinator is unchanged and belongs to R5. |
| SEC | Independent capable security/durability acceptance of the integrated candidate. | Outstanding; required before release regardless of test counts or development acceptance. |

Keep this register current when corrections are assigned, validated, independently reviewed and integrated. No blocker may be marked resolved from a worker report alone; record the accepted commit and reproducible evidence. See the [complete independent review](PAIR_INDEPENDENT_REVIEW_865572.md) and [integration assignments](PAIR_INTEGRATION_ASSIGNMENTS.md).

## Inbound delivery blockers (from IN review)

| ID | Release blocker | Current disposition |
| --- | --- | --- |
| IN-R1 | Silent or unrecoverable loss after transport ACK. | Narrowed at `944f15c`: seven-day deferral, custody for unpublished peers, durable loss records, one early resend. Still open: losses are not shown to the user (UI, WIREUP); deferred messages of a pairing that never completes are dropped when its invitation ends (E2EE library limit, so seven days does not apply there). 0.13.0: the loss count is shown to the user; dismissing it and early loss of deferred messages are security review finding 6, stage 2. 0.15.0 (finding 6): dismissing clears only the losses shown and early loss is reported. 0.27.0: a responder sends its own name and picture only after the inviter has been heard, so an unfinished pairing between two such versions loses nothing by itself. A peer with an older version can still cause the warning, and it stays because the app cannot see what was in the lost data. Awaiting the Codex check and SEC. |
| IN-R2 | 200 or more retained packets can hide every newer packet, because the ARQS inbox has no cursor. | Open. Needs an ARQS cursor or defer operation, or an approved custody policy for unpublished peers. Server switch and peer-revoked links now retain rather than reject, adding to this. Owner approved bounded unpublished-peer custody (IN-FIX) and a cursor/defer proposal. Narrowed at `944f15c`; route-pending, unverified-contact and storage-failure packets can still fill the inbox. Proposal: `ARQS_INBOX_PROPOSAL.md`. 0.13.0 (finding 1): packets that cannot be accepted yet are held on the device (256 per contact, 1024 in total, 7 days, losses counted) and then acknowledged. Still on the server: packets that cannot be stored, which are reported as a stuck inbox. Awaiting the Codex check and SEC. |

## Lifecycle release blockers (from LIFE review)

| ID | Release blocker | Current disposition |
| --- | --- | --- |
| LIFE-R1 | A block does not survive remove and re-pair. | Cleared for development at `651d02d`, tested through the lifecycle engine. |
| LIFE-R2 | A disconnected or removed contact's pending route can be promoted after a crash. | Cleared for development at `651d02d`: pairing checks the persisted disable job. |
| LIFE-R3 | A route verified without a route row is not revoked at the relay. | Republication onto a disconnected contact fixed at `651d02d`; the unrevoked relay link remains open. 0.15.0 (findings 9, 21): a link another contact or pairing uses is never revoked. A server switch during route verification left no rowless active route in test (not reproduced). A redeemed link that cannot be attributed may still remain. |

## Platform release blockers (from RT review)

| ID | Release blocker | Current disposition |
| --- | --- | --- |
| RT-R1 | A link listing that is consistently wrong for 60 seconds (for example a restored server database) permanently revokes routes. Trust is kept. | Open. Needs a recoverable state or authenticated route repair (R5). 0.13.0 (finding 4): a missing link now makes the route unavailable, not revoked; it resumes when the same link and endpoints are listed again. Routes already revoked by earlier versions stay revoked. Awaiting the Codex check and SEC. |
| RT-R2 | No device behaviour is verified: process reclaim, reboot, Doze, job delivery, notifications, Keystore, backup and transfer. | Open; belongs to INT with device authorization. |

## Key storage blocker (from INT)

| ID | Release blocker | Current disposition |
| --- | --- | --- |
| KEY-R1 | Every pairing-session save creates a new Android Keystore key and nothing deletes superseded ones (measured: 7 added by one two-party pairing on each phone). The library exposes no deletion, and these keys share the identity key's alias prefix, so deleting by prefix would destroy the identity. | Open. Owner decided: one app-owned Keystore key for all session rows, outside the identity key alias prefix; design and independent review before implementation. |
