# Proposed PAIR implementation handoff to Claude

**Approval status:** Prepared for owner approval; no paid agent has been started and no charge has been incurred.
**Recommendation:** Transfer implementation ownership to a capable Claude development agent, with a different independent reviewer for acceptance. Codex is an acceptable alternative if selected by the owner. Do not make another Kilo Auto Free attempt a prerequisite.

## Assignment

Complete the existing ARQS Chat PAIR task against its reviewed scope. Preserve the current E2EE flow, protected Room session seam and useful tests where sound; correct the security, route-binding and recovery defects listed below. Do not replace the implementation wholesale without evidence. Keep identity trust separate from ARQS route state. Do not mark the task accepted or integrate it; return a locally committed branch for independent capable review.

## Checkout and preservation requirements

- Assigned worktree: `/home/malachi/git-worktrees/arqs-chat-PAIR`
- Branch: `task/PAIR`
- Task base and current `HEAD`: `8a99a781979f7bf68f108859803a461bec0b885e`
- The accepted DB prerequisite `5e49b1e4908df9126f7a2e4f67ceb6380b3aebff` and NET prerequisite `793acd634a0026cb9a7ec28f01a5943ab84fdd68` are ancestors of this base.
- The existing PAIR draft is in seven owned files under `android-runtime/src/{main,test}/kotlin/us/voidpoint/arqs/chat/runtime/{pairing,security}/**`: `PairingArtifact.kt`, `PairingClock.kt`, `PairingCoordinator.kt`, `PairingSession.kt`, `PairingSessionStore.kt`, `PairingArtifactTest.kt`, and `PairingCoordinatorTest.kt`. It is staged and additionally modified: 2,070 staged insertions, plus 760 unstaged insertions and 142 deletions (2,688 net added lines). It is not part of `HEAD`.
- The coordinator verified that the protected checkpoint `$HOME/logs/arqs-chat/PAIR/pair-audit-checkpoint.json` still matches the staged and unstaged diffs. Do not reset, clean, stash, overwrite, or silently unstage this work. Inspect both diffs before editing. If the assigned checkout, base, checkpoint or ownership differs, stop and report it.
- Own only the PAIR paths authorized in `docs/implementation/tasks/PAIR.md`. Do not modify shared schemas/interfaces, build files, dependency versions/locks, task registry status, production UI, other worktrees, or dependency repositories without coordinator review. Do not push or deploy.

## Read these sources; do not repeat broad discovery

The canonical acceptance and product boundaries are:

- `docs/implementation/tasks/PAIR.md`, especially **Reviewed route-only boundary** and its exact offline validation.
- `docs/technical/ARQS_Chat_Pairing_and_Identity_Specification.md`, especially wrapper contract, approval, route-only verification, partial outcomes and recovery.
- `docs/implementation/contract.md` and `docs/implementation/README.md` for frozen interfaces and decisions.
- `docs/implementation/PAIR_ARCHITECTURE_AUDIT.md` for the complete current-state comparison, reproduction recipes, Pumping Tracker review, complexity analysis and recommended task decomposition. This handoff repeats the blocking findings below; the coordinator should include this document's relevant content in the assignment prompt if it is not present in the worker's isolated checkout.

Use only the pinned sources, read-only:

- ARQS Kotlin `0.1.1`, revision `471ddc7e0ecd86b745294072cc308d239f19f47d`, local checkout `$HOME/git/arqs`. Relevant: `apis/API.md`, `apis/kotlin/README.md`, `apis/kotlin/src/main/kotlin/us/voidpoint/arqs/ARQSClient.kt`.
- E2EE Android `0.2.0-dev.2`, revision `8c83d1ae19816c28aa39c059b15addfeae95ae92`, local checkout `$HOME/git/arqs-e2ee`. Relevant: `kotlin/e2ee-core/src/main/kotlin/us/voidpoint/arqs/e2ee/E2ee.kt`, `Pairing.kt`, and `store/{KeyProtector,SecurityStore}.kt`.
- Pumping Tracker, revision `0b679abf6c0bbc0bc60aedbe8003404ebc4760d9`, local checkout `/home/malachi/git/pumping-tracker`, read-only reference only. Most relevant: `app/src/secureRelay/java/app/pumping/sync/preview/PreviewRelayFactory.kt:214-272` for request/list/redeem/exact-link verification/conflict recheck; `:290, :309, :360, :401` for route repair; and `app/src/syncRuntime/java/app/pumping/sync/preview/SecurePreview.kt:437-467` for inspection and explicit E2EE approval/replacement. Adapt only the narrow behavior; do not copy the synchronization coordinator, Pumping data model, or unsigned route hints as authentication.

The relevant Chat transport already exists: `core/src/main/kotlin/us/voidpoint/arqs/chat/core/ports/TransportPort.kt` exposes link request, redemption, listing and revocation; `android-runtime/src/main/kotlin/us/voidpoint/arqs/chat/runtime/transport/ArqsTransport.kt` validates link offers/links. Do not add a competing transport interface.

Use the existing OpenJDK 21, Android SDK, Gradle wrapper/cache and checksum-verified local Maven input documented in `docs/implementation/build.md`. Do not install tools, rebuild libraries, change pins or use dependency checkouts as build inputs. If a necessary shared contract or protected-storage change is outside PAIR ownership, stop and request coordinator review.

## Current implementation findings

The complete audit is `docs/implementation/PAIR_ARCHITECTURE_AUDIT.md`. The blocking findings are reproduced here so assignment does not depend on access to another worktree:

1. **Unverified route activation** — `PairingCoordinator.kt:424-490, 567-613`. `repairRoute` accepts raw route fields without retaining a wrapper/link ID and leaves generations null; `approveRouteOnly` may activate without NET. Repro: repair a verified contact with an unlinked endpoint and approve; expect pending/rejection, current draft can return `Route.Active`.
2. **Existing trust revoked by discarding repair** — `PairingCoordinator.kt:556-559, 612`. Repro: start route repair for a verified contact, discard it, and inspect its relationship; the current method revokes the relationship borrowed from the contact.
3. **Replacement save failure loses old and new trust** — `PairingCoordinator.kt:351-412`. E2EE replacement commits before session save; the catch revokes only the new relationship. Repro: replace an existing peer, make `store.save(updated)` fail, and verify old trust remains recoverable; current draft can leave neither relation active.
4. **Combined route cannot establish or retry safely** — `PairingCoordinator.kt:113-150, 512-544`. There is no `TransportPort` dependency. Repro: complete identity pairing without a route and retry; it rejects the now-`Paired` session. A pending session plus a stale/wrong-endpoint active Room row can instead be reported active.
5. **Generation guards are not populated by normal flows** — `PairingCoordinator.kt:97-100, 524-529, 610-612`. Normal start/repair sets null generations, so retry skips comparisons; existing tests manually seed them.
6. **Wrapper is not fully rebound** — `PairingCoordinator.kt:473-490`. It compares selected fields but not exact artifact bytes, response reference and link code. Mutating an unchecked field should invalidate approval but is not checked; route-only sessions may contain no wrapper at all.
7. **Input bounds are enforced too late** — `PairingArtifact.kt:116-133, 219`. Base64 allocation and JSON tree parsing occur before decoded-size/depth-work checks. The 16 KiB limit is decoded JSON, not wrapper text. Test oversized wrapper text and deep JSON; rejection must precede expensive allocation/recursive parsing.
8. **Protected-store errors appear absent** — `PairingSessionStore.kt:69-96`. Make unwrap/deserialization fail, then call `load`/`listPending`; current behavior returns null/omits the row instead of surfacing typed unavailable/corrupt state.

Some narrow fixes already exist in the draft: response association, explicit approval/session saving, transient recovery classification, and structural duplicate-key detection. Preserve and test them if sound; passing tests/build do not clear the defects above.

## Existing validation evidence

The earlier Kilo run passed `:android-runtime:testDebugUnitTest` with 110 runtime tests. A later coordinator run passed the focused PAIR regressions and full offline build/APK assembly after route-only and parser fixes; the final full-suite count was not captured. The audit records those exact commands and scopes. Treat this as historical evidence only: reproduce the complete PAIR acceptance suite against your final head, and do not claim independent review or acceptance from tests/build alone.

## Acceptance criteria

- Reinspect the exact signed E2EE artifact at approval. Preserve existing identity/replacement semantics and source-aware, explicit fingerprint confirmation; names, endpoint IDs, route hints and a parsed fingerprint alone do not authenticate route data.
- For combined pairing, implement the existing task's route offer/redeem flow through `TransportPort`. Bind exact configured HTTPS origin, local/remote endpoint pair, direction/mode, link ID/status, wrapper bytes, exchange, peer/local identity, expiry and current route/contact generation. After uncertain redemption, list and verify the exact active bidirectional link before retrying or claiming success.
- Keep identity trust and route lifecycle separate so `Paired` identity with `Route.Pending` remains recoverable and retryable. Route success must not create/replace trust or release queued messages.
- Keep route-only disabled/fail-closed unless the task's exact independently authenticated offer/response and link verification requirements are met. Preserve an existing relationship when route repair is discarded.
- Make replacement and interrupted E2EE/session persistence recoverable without silently losing the previous verified peer. Surface typed unavailable/corrupt protected-session outcomes; do not silently turn them into missing sessions.
- Enforce the specified whole-text bound before Base64 allocation and enforce parser depth/work before recursive tree construction. Keep malformed UTF-8, nested duplicate-key, oversized-input and depth negative cases.
- Add focused regressions for each applicable finding, including replacement-save failure preserving recoverability, repair discard preserving prior trust, paired-with-pending-route retry, wrong/stale link binding, wrapper mutation, generation changes from normal start/repair, and protected-store failure.
- No live-server operation is needed for implementation. Use fake/in-memory transport fixtures. Do not enroll, redeem a live link, handle credentials or touch the NETQ inventory. Do not expand PAIR into contact/conversation publication or production UI.

## Validation and return package

Run from the assigned worktree, serialized with other Gradle builds:

```bash
./gradlew --offline --no-daemon --max-workers=1 -ParqsMaven="$CHAT_MAVEN" \
  :android-runtime:testDebugUnitTest :app:assembleDebug
```

Also run the full offline baseline if changes cross package boundaries:

```bash
./gradlew --offline --no-daemon --max-workers=1 -ParqsMaven="$CHAT_MAVEN" \
  :contract:test :core:test :android-runtime:testDebugUnitTest :app:assembleDebug
```

Report exact test class names and XML counts, failures/skips with reasons, `git diff --check`, branch/base/head, owned paths, decisions, remaining defects and resume point. Commit only reviewed PAIR paths locally with the required co-author trailer; no push. Return the task for a separate independent capable security/durability review. Only the coordinator may update the registry or record an accepted integrated revision.
