# WIREUP · Wire and qualify production app


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Coordinator / independent app and security reviewer. Allowed files: :app composition/** and end-to-end tests. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, or deployment. Publication follows the Git publication policy in AGENTS.md.

**Canonical references** · Validation: Android UI and accessibility; Product Requirements: Exit criteria. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Bind real engine and ensure fake absent from production. Verify two-device flow, Android selection, navigation, notifications and durability. Report success only after integration evidence. **PAIR integration I1/I4/I6/I8:** publish the contact and conversation before route retry; restore recoverable approvals and finish paired-but-unpublished contact publication after restart; invoke IN's bounded `reprocessDeferred()` at startup and after confirmed contact publication; persist block/disable state before revocation and preserve route-pending identity-only sessions; create one `PairingCoordinator` per process and rebuild it after enrollment; pass truthful `PairingSource` and never log `PairingSession`, artifacts or link codes. Coordinate with PAIR-R3 and IN so only published, unblocked contacts permit Chat message acceptance or delivery receipts. Carrier ACKs follow the [E2EE inbound disposition mapping](../../technical/ARQS_Chat_Messaging_Protocol_V1.md#inbound-dispositions) and are not app success. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · Run the applicable exact baseline in [build.md](../build.md). Record test class names and XML results. Before activation add the task-specific command for any device or live gate whose environment is still unavailable.

## Activation (2026-12-24)

The owner asked to prioritise a working V1 proof of concept, so WIREUP starts while the remaining INT cases run. It extends to the real `ChatEngine` over the runtime, ARQS public enrollment with a Keystore-protected credential store, and `ChatRuntimeOwner` in the app. Acceptance still needs the INT evidence.
