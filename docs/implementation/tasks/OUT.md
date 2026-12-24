# OUT · Integrate durable outbound workflow


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Engine worker / independent capable reviewer. Allowed files: :core outbound/**. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, deployment, or pushes.

**Canonical references** · Follow the single authoritative [V1 outbound delivery policy](../../technical/ARQS_Chat_V1_Technical_Specification.md#v1-outbound-delivery-policy), [Messaging Protocol V1](../../technical/ARQS_Chat_Messaging_Protocol_V1.md), [product requirements](../../product/ARQS_Chat_V1_Product_Requirements.md), [frozen contract](../contract.md), and [build instructions](../build.md). Read the [freeze record](../README.md); do not duplicate or change the owner's approved retry/TTL defaults.

**Deliverables and acceptance** · Prove durable admission before queued state, immutable same-attempt payload/packet-ID retries, durable retry counters/deadlines/expiry across restart, authenticated delivery-receipt merge, no regression on late receipts or transport failures, manual retry after automatic exhaustion/TTL, authenticated-recipient-triggered post-expiry resubmission with the original logical UUID, and no return of deleted history. Keep server acceptance distinct from recipient delivery. Exhaustion, packet expiry, block or route loss must not silently delete the message or retryable state; explicit abandonment is user-controlled. Coordinate receipt intent and DAOs through accepted FND/DB seams; shared interface/schema changes require coordinator approval. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · Run the applicable exact baseline in [build.md](../build.md). Record test class names and XML results. Before activation add the task-specific command for any device or live gate whose environment is still unavailable.

## Ready assignment preparation

The package owns only `core/src/main/kotlin/us/voidpoint/arqs/chat/core/outbound/**` and its matching test package. The accepted base provides `core/src/main/kotlin/us/voidpoint/arqs/chat/core/ports/ChatWire.kt`, `TransportPort.kt`, the shared contract, and the Room outbox/receipt-intent DAOs in `android-runtime/src/main/kotlin/us/voidpoint/arqs/chat/runtime/storage/ChatDao.kt`. No `core/outbound/` implementation or tests exist on the accepted base. IN is a separate task under review; do not edit its paths. Use the pinned ARQS/E2EE references and local Maven as specified in `build.md`; no upstream builds, dependency changes, live-server tests or work outside the assigned package. Report the exact base/head, tests, XML counts and unresolved shared seams; independent durability review is mandatory before acceptance.
