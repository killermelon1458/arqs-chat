# PAIR implementation handoff

> **Historical.** A working record of the first pairing implementation, kept for its reasons. The current rules are in the [pairing specification](../technical/ARQS_Chat_Pairing_and_Identity_Specification.md) and the open points in the [release blockers](PAIR_RELEASE_BLOCKERS.md).

## Current coordinator handoff (2026-12-24)

The owner authorized **development acceptance** for `task/PAIR-instant` at `865572aa604af35ba65fc41a791228e71d62c054`, based on the independent Claude review and independently reproduced offline validation (223 tests, zero failures/errors/skips; debug APK built). The immediate PAIR-R12 corrections, shared contract/DAO seams and docs reconciliation were independently reviewed, passed the 226-test offline gate and were integrated into local `main` at `1d7fbd3574375613e43f222e63c3f8dd5f819cd6`. This is not final security acceptance. The complete review is [PAIR_INDEPENDENT_REVIEW_865572.md](PAIR_INDEPENDENT_REVIEW_865572.md); the current release gates are [PAIR_RELEASE_BLOCKERS.md](PAIR_RELEASE_BLOCKERS.md).

R1/R2 and I5 are corrected and integrated. The preserved `task/PAIR-instant` and `task/PAIR` worktrees were not modified. The next PAIR-specific release work is R3 ownerless and paired-but-unpublished recovery with contact publication, R4 corruption quarantine after R3 to avoid overlapping session-recovery ownership, and mandatory R5 authenticated route repair. Route-only remains disabled.

`IN` is now Ready at `1d7fbd3574375613e43f222e63c3f8dd5f819cd6`; its proposed Claude/Codex assignment and validation boundaries are in [tasks/IN.md](tasks/IN.md), pending explicit paid-work approval. `OUT` remains blocked on a bounded retry/TTL decision. The eight caller responsibilities are assigned in [PAIR_INTEGRATION_ASSIGNMENTS.md](PAIR_INTEGRATION_ASSIGNMENTS.md). Keep final independent security/durability acceptance outstanding until its separate gate passes.

The exact historical implementation plan and pinned reference guidance follow for context; they do not authorize modifying the preserved submission worktree.

## Historical implementation handoff (superseded)

## Assignment and current state

The original handoff began at `5fd909fc793ad1b0fb540814a418886b6fc7792f` and requested Steps 3–12 in `task/PAIR-instant`. That handoff has been superseded by the current coordinator handoff above; do not follow its old branch/worktree instruction.

The authoritative task contract is `docs/implementation/tasks/PAIR.md`; the current incremental plan and prior architecture audit are in the assigned worktree at `docs/implementation/PAIR_IMPLEMENTATION_PLAN.md` and `docs/implementation/PAIR_ARCHITECTURE_AUDIT.md`. Also follow `AGENTS.md`, `docs/implementation/tasks/README.md`, `docs/implementation/contract.md`, `docs/implementation/build.md`, and `docs/technical/ARQS_Chat_Pairing_and_Identity_Specification.md`. The plan steps are:

| Steps | Objective |
| --- | --- |
| 3 | Bind exact reviewed wrapper/E2EE bytes, response reference, code, exchange, mode, fingerprint, endpoint, origin and expiry; re-inspect at approval. |
| 4 | Distinguish missing protected sessions from unavailable/corrupt data, preserve rows and session-ID AAD, and surface pending-enumeration failures. |
| 5–6 | Keep paired identity retryable when route progression is partial; persist replacement intent and reconcile E2EE/app-store outcomes safely. |
| 7–9 | Add exact route verification on `TransportPort`, generation-bound atomic promotion, and combined pairing/route orchestration. |
| 10–11 | Authenticate route-only repair using existing trust and exact peer-confirmed evidence; persist cancellation and clean up only session-owned state. |
| 12 | Complete fake-transport, pinned E2EE, protected-storage, two-party, replacement, recovery and negative-case qualification. |

## Evidence and reference material

### Owner-approved identity trust policy (2026-12-24)

For human identity authentication, the user may choose direct QR exchange after confirming the intended person's device, an external communication channel they independently choose to trust, or independent full-fingerprint comparison. Fingerprint comparison stays available but is not mandatory solely because acquisition was remote. Require clear information and explicit informed approval for every method; receiving or importing an artifact alone never establishes trust. This policy does not relax signed-artifact/cryptographic validation, proof of possession, exact identity binding, replacement authorization, or exact origin/endpoint/link verification.

The pending implementation must be reviewed against this policy. At the read-only review of `task/PAIR-instant` HEAD `696346fc7128a0670046d29b901d1f1e540eb9dc`, `PairingCoordinator.approvePairing` accepts only `Verification.InPerson` or `Verification.IndependentFingerprint` and always requires `matchedFingerprint` to equal the inspected peer (`PairingCoordinator.kt` around lines 473–477); `approveRouteOnly` also always requires the matched fingerprint and rejects Paste labeled InPerson (`:1152–1158`). The contract enum currently has only those two values. Adding a trusted-channel choice may require a shared-contract change outside PAIR file ownership; obtain coordinator approval before changing that API. Relevant tests are `PairingCoordinatorTest.approvePairingWrongFingerprintRejected` and `PairingRouteOnlyTest.forwardedOfferNeedsAnAuthenticatedChannel`. `PairingArtifact.fingerprint` and `PairingSession.offeredFingerprint` comments also describe these values as independently compared; review/update those comments to distinguish optional human comparison from mandatory internal identity binding. Review whether the selected-method semantics are represented correctly; preserve mismatch rejection when comparison is selected and preserve the route-only offer/response, origin, exact-link and pinned-identity checks. Add pending review cases for trusted-channel approval without manual fingerprint comparison, direct-device approval without mandatory comparison, optional fingerprint match/mismatch, explicit approval after import, and cryptographic or route tampering rejected regardless of selected method. Do not modify the pending task worktree or implementation as part of this documentation assignment.

The architecture audit identifies exact wrapper re-binding, typed protected-session failures, partial-route retry and replacement durability as unresolved. Transport-backed link orchestration and generation checks are absent; route-only repair must not trust a fingerprint match alone; cancellation/cleanup needs durable ownership. Replacement reconciliation, route-only authentication, atomic promotion and cleanup are security/durability gates: stop and escalate rather than inventing semantics if existing seams cannot satisfy them. Preserve the existing E2EE engine, protected Room session seam and NET `TransportPort`; no broad Pumping Tracker runtime reuse.

Use the local dependency checkouts only as read-only source references at the pinned revisions. `~/git/arqs` is ARQS Kotlin `471ddc7e0ecd86b745294072cc308d239f19f47d`; relevant docs/source are `apis/kotlin/README.md`, `apis/API.md`, and `apis/kotlin/src/main/kotlin/us/voidpoint/arqs/ARQSClient.kt`. `~/git/arqs-e2ee` is E2EE Android `8c83d1ae19816c28aa39c059b15addfeae95ae92`; relevant docs/source are `kotlin/README.md`, `kotlin/e2ee-android/README.md`, `docs/ARQS_INTEGRATION.md`, `E2ee.kt`, `Pairing.kt`, and `store/{KeyProtector,SecurityStore}.kt`. Pumping Tracker is `/home/malachi/git/pumping-tracker`, pinned `0b679abf6c0bbc0bc60aedbe8003404ebc4760d9`; consult `PreviewRelayFactory.kt` and `RelayRepairSession.kt` narrowly for route/link verification patterns. The audit gives specific source locations and exclusions. Verify each checkout is at its pinned revision before reading; never modify or build from these repositories. Continue using the existing checksum-verified local Maven input rather than source-checkout dependencies.

Steps 1–2 qualification at the assigned head passed: `PairingArtifactTest` 36/36, contract 3/3, core 34/34, runtime 125/125 (162 total, no failures/errors/skips), and debug APK assembly (4,589,458 bytes). The correction validates any present artifact fingerprint as exactly 64 lowercase ASCII hex characters, matching the spec and E2EE's full 32-byte `IdentityId.toHex()`. The route model still allows a null fingerprint for partial route data; later steps must enforce the required completeness and authenticated binding before route use. Logs: `$HOME/logs/arqs-chat/PAIR-instant/qualification-5fd909f-focused.log`, `qualification-5fd909f-contract-core.log`, and `qualification-5fd909f-full.log`.

## Work and validation requirements

Own only `android-runtime/src/{main,test}/kotlin/us/voidpoint/arqs/chat/runtime/{pairing,security}/**`. Shared schema, production composition, public contracts and unrelated components remain coordinator-owned. Use `docs/implementation/build.md` for exact tool paths, artifact checksum verification and the pinned dependency setup. On Gateway, the verified settings are:

```bash
export JAVA_HOME=/home/malachi/.local/share/arqs-chat/jdk-21
export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME=/home/malachi/Android/Sdk
export CHAT_MAVEN=/home/malachi/git/arqs-chat/.arqs-maven
(cd "$CHAT_MAVEN" && sha256sum -c /home/malachi/git/arqs-chat/gradle/arqs-artifacts.sha256)
./gradlew --offline --no-daemon --max-workers=1 -ParqsMaven="$CHAT_MAVEN" \
  :contract:test :core:test :android-runtime:testDebugUnitTest :app:assembleDebug
```

Serialize substantial Gradle builds (`--max-workers=1`). Add and run focused positive and negative tests for each step, then the full offline gate; inspect XML reports and record exact counts, commands and skips. Use only fake transport in qualification. Do not claim security acceptance from passing tests alone. Request an independent capable security/durability review before integration, especially for Steps 6, 8, 10 and 11. Report the exact head, changed paths, commits, validation evidence, unresolved decisions and resume point to the coordinator.
