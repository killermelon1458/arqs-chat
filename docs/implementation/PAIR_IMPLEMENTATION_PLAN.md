# PAIR implementation plan

> **Historical.** A working record of the first pairing implementation, kept for its reasons. The current rules are in the [pairing specification](../technical/ARQS_Chat_Pairing_and_Identity_Specification.md) and the open points in the [release blockers](PAIR_RELEASE_BLOCKERS.md).

Status: proposed implementation sequence; not implemented or validated.
Baseline: eba34043b8a02ee88e1857104b02c177f9941630.
Branch: task/PAIR-instant.

## Scope and authority

Follow AGENTS.md, docs/implementation/tasks/PAIR.md, contract.md, README.md, build.md, and the pairing specification. Use PAIR_ARCHITECTURE_AUDIT.md as defect evidence, not as a replacement for the contract. Preserve the existing E2EE engine, protected Room session seam, and NET TransportPort. Changes are restricted to PAIR-owned runtime pairing/security source and tests. Shared interfaces, schema, production composition and unrelated components require coordinator approval. Do not modify main, task/PAIR, dependency repositories, or perform live relay operations.

Pinned references: Pumping Tracker 0b679abf6c0bbc0bc60aedbe8003404ebc4760d9; ARQS 471ddc7e0ecd86b745294072cc308d239f19f47d; E2EE 8c83d1ae19816c28aa39c059b15addfeae95ae92.

This document preserves the previously presented plan without additional investigation. PreviewRelayFactory.kt initial issuance/redemption was identified by the audit but has not been independently inspected in this planning pass. Inspect it before route implementation; do not claim its behavior independently verified. Complete source/test inspection, registry and canonical specification checks, security/NET adapter inspection and E2EE retry branch inspection remain prerequisites to affected steps.

## Incremental sequence

Each step is independently reviewed and committed. Stop after Step 1 until owner supplies local validation or explicitly authorizes continuation. Paths below are relative to android-runtime/src/main or src/test/kotlin/us/voidpoint/arqs/chat/runtime/ as appropriate; inspect actual files before editing.

### 1. Immediate safety containment
Files: pairing/PairingCoordinator.kt, PairingSession.kt if necessary, PairingCoordinatorTest.kt.
Fail closed on route-only approval without verified route evidence. Remove the active-local-row shortcut in retryPairingRoute; no unverified route promotion. Distinguish borrowed existing trust from newly created session-owned trust when discarding; preserve existing relationships. Keep unrelated identity pairing behavior. Tests: raw repair plus matching fingerprint cannot activate route; stale/wrong active row cannot promote; discarding repair preserves existing trust; newly created trust cleanup remains correct. Update any tests that previously expected unsafe success. No new transport orchestration in this step.

### 2. Bound artifact parsing
Files: pairing/PairingArtifact.kt and corresponding tests. Enforce full wrapper UTF-8 size before Base64 allocation, decoded bounds, nesting/work and duplicate-key checks before tree construction. Reuse suitable WIRE parsing patterns without changing shared contracts. Test overlong encoded input, malformed Base64/JSON, deep nesting, duplicates, canonical identifiers and valid round trips.

### 3. Exact review binding
Files: PairingCoordinator.kt, PairingSession.kt, PairingArtifact.kt and tests. Bind exact protected wrapper and E2EE bytes, response reference, code, exchange, mode, fingerprint, endpoint, origin and expiry; re-inspect at approval. Reject missing or altered evidence, wrong association and stale approval. Test individual field mutations, forwarded review and valid approval.

### 4. Protected session recovery
Files: PairingSessionStore.kt, PairingSession.kt, PairingCoordinator.kt, relevant security adapter and tests. Distinguish absence from unavailable/corrupt protected data; preserve rows and session-ID AAD. Do not silently omit failures from pending enumeration. Test temporary unwrap failure, corruption, restart, mismatched IDs and recovery without leaking artifacts. Escalate shared API changes.

### 5. Separate trust and route progression
Files: PairingSession.kt, PairingCoordinator.kt, store and tests. Keep paired identity with pending/unavailable route retryable; separate artifact expiry from route recovery and never imply remote completion. Test restart, expiry, identity-only and combined partial outcomes. Preserve existing public contract or seek approval for changes.

### 6. Durable replacement intent and reconciliation
Files: PairingCoordinator.kt, PairingSession.kt, store, security adapter as needed and tests. Persist intent before E2EE replacement; reconcile idempotently after uncertain or committed outcomes. Pinned E2EE replacement revokes old and creates new atomically within its own store; do not compensate by revoking the new relationship after app save failure. Never call E2EE inside an open app transaction. Inspect exact retry semantics first; escalate if no safe reconciliation seam exists. Test failures before/after E2EE commit, preservation of old trust on upstream failure, recovery of new trust after app save failure, restart and duplicate retry. Independent security/durability review required.

### 7. Exact route verification component
Files: new PAIR-owned PairingRouteCoordinator.kt and tests, existing TransportPort dependency. Adapt narrow Pumping Tracker PreviewRelayFactory.kt issuance, origin/self-link checks, exact active bidirectional endpoint matching, redemption verification and conflict re-listing; independently inspect pinned source before adapting. RelayRepairSession.kt provides exact issued-link matching and durable provisional-state patterns. Do not copy enrollment, preferences, single-peer synchronization or full repair-proof runtime. Verify exact link ID, endpoints, direction/status and configured origin; no trust mutation. Fake transport tests for wrong endpoints, ID, direction, inactive link, origin and uncertain responses.

### 8. Generation binding and atomic promotion
Files: PairingCoordinator.kt, PairingSession.kt, route coordinator and tests. Capture actual route/contact generations at operation creation; re-read and compare atomically before final promotion. Reject stale asynchronous results and contact changes. Test production creation paths, races, restart and stale results. Seek coordinator approval if shared storage changes are necessary.

### 9. Combined route orchestration
Files: PairingCoordinator.kt, route coordinator, session/store, artifact and tests. Issue and persist bounded link offer; export exact origin, endpoint and code; redeem only after applicable approval and origin checks; verify exact link through NET, re-list after uncertain redemption before retrying. Keep trust independent of route success. Test both parties, expiry, conflict, consumed code, restart and paired-identity route retry. Use fake transport only.

### 10. Authenticated route-only repair
Files: pairing coordinator, route coordinator, session/artifact/store and tests. Require existing active pinned trust and exact offer/response confirmation in person or independently authenticated channel. Fingerprint match alone does not authenticate routing fields. Bind exact bytes, identities, exchange, mode, expiry, origin, endpoints and generations; re-inspect at approval and confirm exact active bidirectional link through NET. Reject unsolicited, stale, self or mismatched exchanges. No new trust, plaintext handshake, rotation or queued-send release based solely on relay state. Review artifact shape against authoritative contract; escalate discrepancies. Independent security review before enabling.

### 11. Cancellation and cleanup
Files: pairing coordinator, route coordinator, session/store and tests. Persist local cancellation before remote cleanup; revoke only session-owned trust and exact owned provisional links; preserve borrowed trust and unrelated routes. Recover uncertain cleanup without unsafe repeated redemption or revocation. Test cancellation at each stage, restart, cleanup failure and ownership boundaries.

### 12. Qualification
Files: PAIR tests and authorized documentation. Exercise real pinned E2EE behavior, protected Room storage, fake NET transport, two-party pairing, replacement and route recovery, negative cases and restart. Verify acceptance requirements against task and contract; independent Copilot review; report remaining integration dependencies separately. No live server tests.

## Validation and gates

Batches: containment/artifacts/storage (1–4), trust/recovery (5–6), route infrastructure/combined (7–9), repair/cleanup/qualification (10–12). Commit small slices; do not treat passing tests as security acceptance. Escalate replacement reconciliation, route-only authentication and atomic promotion/cleanup decisions when evidence is insufficient.

Gateway performs local validation using the pinned JDK 21, Android SDK and offline Maven artifacts per build.md. Verify the artifact manifest with sha256sum -c using the documented repository path. Run focused runtime tests for each step and the full offline gate:
`./gradlew --offline --no-daemon --max-workers=4 -ParqsMaven="$CHAT_MAVEN" :contract:test :core:test :android-runtime:testDebugUnitTest :app:assembleDebug`
Use Gateway's actual configured paths; do not assume Obtuse paths apply. Report commit SHA, changed files, exact commands, test counts/results, unexecuted checks and unresolved concerns. No compilation or tests were executed for this plan.
