# IN · Integrate atomic inbound acceptance


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Durability integration worker / independent capable reviewer. Allowed files: :core inbound/** and :android-runtime acceptance/**. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, or deployment. Publication follows the Git publication policy in AGENTS.md.

**Canonical references** · Messaging Protocol: Inbound dispositions; Validation: Messaging and receipts. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Deliver one coordinated transaction/ACK package. Prove shared rollback, commit-before-ACK crash, duplicate recovery, two-contact dispatch, deferred persistence and bounds, transient no ACK and terminal identity loss. Verify authenticated receipt intents and unsupported-content disposition. **PAIR integration I4:** only a published, unblocked contact may create/accept a Chat message or produce a delivery receipt; an active E2EE relationship or recovered approval alone is insufficient. Test absent, blocked and newly published contacts across restart/recovery. Carrier ACKs are not app success: follow the [Messaging Protocol's inbound disposition mapping](../../technical/ARQS_Chat_Messaging_Protocol_V1.md#inbound-dispositions), including uniform `received` after a completed permanent rejection and ACK for pairing deferral only after bounded ciphertext custody is durable. Transient outcomes without durable custody remain unacknowledged.

**Validation** · Run the applicable exact baseline in [build.md](../build.md). Record test class names and XML results. Before activation add the task-specific command for any device or live gate whose environment is still unavailable.

## Implementation assignment and current state

**Execution base** · Local `main` at `90401819fb211beb5632a482960c1dec2c7f376b`. The accepted WIRE (`b5d2cd4298e44a05c29cd2bd287660966e5ecdf2`), NET (`793acd634a0026cb9a7ec28f01a5943ab84fdd68`), DB (`5e49b1e4908df9126f7a2e4f67ceb6380b3aebff`) and integrated PAIR (`1d7fbd3574375613e43f222e63c3f8dd5f819cd6`) revisions were each verified as ancestors of this base.

**Recommended executor** · Claude implementation, with Codex as an alternative, plus independent durability review. The transaction/ACK boundary, crash recovery, authenticated deduplication and bounded custody have high consequence and state-space; a free-agent attempt would likely increase review and correction cost. This recommendation does not authorize paid work.

**Read before editing** · This task, [task registry](README.md), [frozen contract](../contract.md), [build instructions](../build.md), [Messaging Protocol V1](../../technical/ARQS_Chat_Messaging_Protocol_V1.md), especially “Inbound dispositions,” receipt intent and size/custody constraints, [V1 technical specification](../../technical/ARQS_Chat_V1_Technical_Specification.md), and I4 in [PAIR integration assignments](../PAIR_INTEGRATION_ASSIGNMENTS.md). Preserve the approved user-controlled identity trust principle in the root `AGENTS.md` and the pairing specification.

**Existing implementation and references** · The accepted base contains `contract/src/main/kotlin/us/voidpoint/arqs/chat/contract/ChatEngine.kt`, `core/src/main/kotlin/us/voidpoint/arqs/chat/core/ports/TransportPort.kt`, and `android-runtime/src/main/kotlin/us/voidpoint/arqs/chat/runtime/storage/ChatDao.kt`, including the shared contract, transport seam and accepted persistence/PAIR changes. The IN implementation was added in the task branch after this base. Use the existing E2EE transaction and quarantine APIs at the exact pinned revision documented in `build.md`; do not add source-checkout build dependencies or modify shared contracts, schemas, dependency files or other task ownership without coordinator approval.

**I4 and recovery boundary** · An active E2EE relationship or recovered approval alone must never authorize application message acceptance, visibility or a delivery receipt; only a published, unblocked contact may do so. Apply the E2EE carrier mapping after durable disposition: permanent rejects use uniform `received`, deferred ciphertext may release server custody only after bounded durable storage, and transient no-custody outcomes are not acknowledged. `IN` exposes restart-safe `reprocessDeferred()`; **WIREUP** must invoke it at startup and after confirmed contact publication. See [PAIR integration assignments](../PAIR_INTEGRATION_ASSIGNMENTS.md).

**Acceptance and validation** · Implement the coordinated transaction/ACK package and focused positive/negative tests for shared rollback, commit-before-ACK crash, authenticated duplicate recovery, multi-contact dispatch, deferred persistence/bounds, transient no-ACK, terminal local-identity loss, authenticated receipt intents and unsupported-content disposition. Run focused `:core:test` and `:android-runtime:testDebugUnitTest` for the new cases, then the exact full offline command in `build.md` (`:contract:test :core:test :android-runtime:testDebugUnitTest :app:assembleDebug`), inspect XML counts and assemble the debug APK. Do not perform live-server/device qualification. Keep implementation isolated under the task-owned paths, commit locally, and require an independent capable durability review before acceptance.

## Submitted implementation under review

Claude committed the initial implementation as `3d9fef92208d159579ee4d587b501d7a7ec38d82` on `task/IN`, based on `90401819fb211beb5632a482960c1dec2c7f376b`. The worker reported 254 passing tests (3 contract, 45 core, 206 runtime), debug APK assembly and checksum-verified Maven. This evidence has not yet been reproduced by the coordinator. Independent review identified terminal deferral dispositions incorrectly retained without ACK, deferred duplicate recovery not re-arming delivery receipt intent, and the WIREUP startup/publication call requirement. The first two corrections are in progress on the same task branch; the third is assigned to WIREUP. Do not accept or integrate IN until corrections, coordinator validation and independent durability review pass. Protected worker logs are under `$HOME/logs/arqs-chat/IN/`.

## Independent review of `8151b0b` (2026-12-24): accept with corrections

Transaction, commit-before-ACK and receipt ordering held on inspection; the reviewer ran no tests. Blocking findings:

- **B1** · Packet endpoints are dropped, so route binding is never verified.
- **B2** · The server returns the oldest queued packets with a limit and no cursor. Retained packets (unpublished, unverified, blocked-but-not-revoked contacts, persistent handler failures) can fill a batch and starve all contacts.
- **B3** · Deferred ciphertext acknowledged before publication can expire after 24 hours, or be refused by quota or an unreliable clock and acknowledged, leaving no evidence. The sender keeps the message, but only manual retry recovers it reliably.

In correction: route checks, rejection of blocked and retired contacts, batch size 200, loss visibility with expiry and quota tests, per-entry failure isolation. No development acceptance until corrections, a re-review, coordinator validation and the owner decisions below.

**Open owner decisions** · (1) Raise the deferral window from 24 hours to at least the seven-day packet TTL. (2) Allow one resend before TTL expiry after authenticated communication from the recipient (amends the outbound policy). (3) Accept quota and clock refusals as acknowledged drops with visibility, or require otherwise. (4) Bounded app custody for authenticated but unpublished peers, and its residence time. (5) Disposition for a route that is still pending (currently: retain unacknowledged). (6) Whether to pursue an ARQS cursor or defer operation.

## Re-review of `6808d0a` (2026-12-24): not accepted

Code inspection only. Queued for correction when an implementation slot frees.

- **Blocking R1** · With an unusable clock, pinned deferral returns `PERMANENT_REJECT / UNKNOWN_PEER`; IN acknowledges and records nothing. Retain while the clock is unusable, or record that rejection. The same path affects a redelivery after a failed ledger write.
- **Blocking R2** · A batch of 200 large packets risks Android memory, timeout or the client's response cap, and the dispatcher never lowers the limit, so a poll can fail permanently (inferred, not measured). Shrink on failure; grow only when retained packets fill a batch.
- **Also fix** · Reconcile the deferred ledger when its table is full; do not report a route-pending duplicate as expired after release; handle route-rejected entries that stay in engine custody.
- **Record or decide** · Route rejections leave no evidence; 200 or more retained packets still starve the inbox; a generic quarantine cleanup would delete loss evidence (WIREUP and cleanup owners).

## Development acceptance (2026-12-24)

Final re-review of `432aa753b9d2a1cab0ab7a138adee8a1210cc586` closed both re-review blockers by inspection. The coordinator reproduced the offline gate on that head: contract 3, core 49, runtime 229, no failures, errors or skips, debug APK built. Integrated at `012e6017e8a8f9f41572e7760f5033a77c4cc45f`; code is identical to the reviewed head. This supersedes the earlier note that acceptance waits on the owner decisions: they are carried as release blockers instead. It is not security or release acceptance.

**Residuals** · A memory failure on the client's reading thread can still crash the app (inferred). A refused entry can be counted twice. Refused entries hold engine quota until expiry. Authenticated route rejects leave no record. Ledger rows share the quarantine table and must not be expired by generic cleanup. WIREUP must pass `ownEndpoint` and call `reprocessDeferred()` after startup, contact publication and route publication.
