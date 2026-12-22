# PAIR · Integrate E2EE identity and pairing


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Security integration worker / independent capable reviewer. Allowed files: :android-runtime pairing/** and security/**. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, deployment, or pushes.

**Canonical references** · Pairing and Identity: Proposed wrapper contract and Partial outcomes and recovery. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Use actual library for identity, inspect, approval and completion. Cover wrong origin, cancelled/expired/mismatched artifact, remote review and replacement, stale route operations and partial success. Require reviewed route-only rules and independently verified compatibility. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · Run the applicable exact baseline in [build.md](../build.md). Record test class names and XML results. Before activation add the task-specific command for any device or live gate whose environment is still unavailable.

## Reviewed route-only boundary

Route-only repair accepts an offer for the existing active, pinned relationship and retains that relationship. Require the exact offer and response to be confirmed from the peer's device in person or through an independently authenticated channel before trusting their unsigned route fields. A full fingerprint match establishes which existing relationship the user is reviewing. It cannot authenticate the endpoint, link or wrapper. Bind review to the exact bytes, expected peer and local identity, exchange ID, mode, expiry, configured origin, endpoint pair and current route generation. Reinspect at approval. Refuse unsolicited, stale, self or mismatched routes. Confirm the exact active bidirectional link with NET and recheck after uncertain redemption. No new trust, plaintext handshake, identity rotation or release of queued sends based solely on relay state.

Use pinned E2EE and the existing payload and pairing formats. `E2ee.inspect`, `acceptInvitation`, `completePairing`, `PairingApproval.of` and explicit `replacing` cover signed-artifact review. `ChatStore.supportDatabase()` and `e2eeTransactionRunner()` are the shared store entry points. Do not call the E2EE engine from inside an open app transaction. Keep pairing state and link orchestration in PAIR-owned files. If a durable app session or cleanup seam requires a shared schema addition, define the required interface and stop for coordinator review before modifying DB. Library and fixture tests do not establish Android Keystore or deployed-server behavior.

Use the pinned offline library profile in [build.md](../build.md) for `:android-runtime:testDebugUnitTest :app:assembleDebug`. Own only `android-runtime/src/{main,test}/kotlin/us/voidpoint/arqs/chat/runtime/{pairing,security}/**`. Require named positive and negative test cases and independent review before integration.
