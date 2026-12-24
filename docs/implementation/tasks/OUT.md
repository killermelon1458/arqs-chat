# OUT · Integrate durable outbound workflow


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Engine worker / independent capable reviewer. Allowed files: :core outbound/**. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, or deployment. Publication follows the Git publication policy in AGENTS.md.

**Canonical references** · Follow the single authoritative [V1 outbound delivery policy](../../technical/ARQS_Chat_V1_Technical_Specification.md#v1-outbound-delivery-policy), [Messaging Protocol V1](../../technical/ARQS_Chat_Messaging_Protocol_V1.md), [product requirements](../../product/ARQS_Chat_V1_Product_Requirements.md), [frozen contract](../contract.md), and [build instructions](../build.md). Read the [freeze record](../README.md); do not duplicate or change the owner's approved retry/TTL defaults.

**Deliverables and acceptance** · Prove durable admission before queued state, immutable same-attempt payload/packet-ID retries, durable retry counters/deadlines/expiry across restart, authenticated delivery-receipt merge, no regression on late receipts or transport failures, manual retry after automatic exhaustion/TTL, authenticated-recipient-triggered post-expiry resubmission with the original logical UUID, and no return of deleted history. Keep server acceptance distinct from recipient delivery. Exhaustion, packet expiry, block or route loss must not silently delete the message or retryable state; explicit abandonment is user-controlled. Coordinate receipt intent and DAOs through accepted FND/DB seams; shared interface/schema changes require coordinator approval. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · Run the applicable exact baseline in [build.md](../build.md). Record test class names and XML results. Before activation add the task-specific command for any device or live gate whose environment is still unavailable.

## Frozen assignment (2026-12-24)

**Execution base** · The local `main` commit that introduced this section. WIRE, NET, DB and PAIR are ancestors.

**Executor** · One Claude worker in `$HOME/git-worktrees/arqs-chat-OUT` on `task/OUT`; a separate Claude reviewer. Publish per the Git publication policy in AGENTS.md.

**Owned paths** (this section extends the ownership line above):
- `core/src/{main,test}/kotlin/us/voidpoint/arqs/chat/core/outbound/**`
- `android-runtime/src/{main,test}/kotlin/us/voidpoint/arqs/chat/runtime/outbound/**` for the Room and E2EE adapter
- Seam: `core/.../ports/TransportPort.kt`, only so a submission result carries the server-reported expiry; matching changes to `runtime/transport/ArqsTransport.kt`, its test and the `submit` signature in test fakes
- Seam: outbox and outbox-attempt entities and `OutboxDao` in `runtime/storage/`, the exported schema `1.json` and storage tests. Schema v1 is unreleased, so edit it in place. Give new fields Kotlin defaults so IN still compiles; do not change `receipt_intent` or other entities incompatibly.

**Do not edit** · `contract/**`, build files, lockfiles, IN paths (`inbound/`, `acceptance/`), pairing and contact-publication paths. Report any other seam needed.

**Persisted evidence required by the policy** · requested TTL (604,800 s default, on every packet including receipts and profiles), server `expires_at`, per-packet retry count and 24-hour horizon, next attempt time, what created each packet attempt (initial, post-expiry, manual), per-message post-expiry count and time, and enough history to enforce the 60 per minute retry cap across restart. Five retries apply per transport packet.

**Conventions shared with IN** · A receipt intent's `recipientIdentityId` is the peer receiving the receipt. Outgoing messages store recipient = peer and sender = local identity.

**Out of scope** · Scheduling and process lifecycle (RT), inbound handling, live-server tests, dependency changes. Deferred-custody recovery is under IN review and may add a follow-up requirement.

**Delivery** · Report base and head, exact commands, XML counts, seam changes and unresolved decisions.

## Independent review of `b181a1a` (2026-12-24): changes required

No Gradle run by the reviewer. Queued for correction when an implementation slot frees.

- **Blocking 1** · Outgoing `message.content` holds encoded event JSON; IN and the contract expect text. Store text, keep the payload digest, compare text and reply ID for idempotency.
- **Blocking 2** · Re-arming sets the receipt intent to `Sending` before the requeue; a crash or failed requeue strands it, and an accepted packet never settles it. Make the hand-off atomic and add a crash test.
- **Blocking 3** · `Trust.Unverified` contacts can be sent to. Require `Verified`.
- **Also** · One throwing item must not abort `drain()`; test an exhausted uncertain packet followed by peer communication.

**Integration** · Two IN test fakes must adopt `SubmissionReceipt`. No caller yet for `onDeliveryReceipt`, `onPeerCommunication` or `abandon` (assign to RT/WIREUP with IN). Post-expiry resubmission is inert until then. The pinned client exposes no `Retry-After` header; resolve before release.

## Development acceptance (2026-12-24)

The reviewer closed all three blockers on `a6c0da22e327971415c7a41edb6dd238e674b47f` by inspection. The coordinator merged it with IN, adapted the two IN test fakes to `SubmissionReceipt`, and ran the offline gate on that tree: contract 3, core 86, runtime 238, no failures, errors or skips. Integrated at `fa79a12a59663e368a1ef88cb6693486f9510b51`. Not security or release acceptance.

**Wiring still owed (RT, WIREUP)** · Construct one `OutboundEngine` per database and schedule `drain()`. Call `onDeliveryReceipt`, `onPeerCommunication` (new authenticated events only) and `abandon` on history deletion. Until then post-expiry resubmission is inert and delivered items keep their payload.

**Before release** · `Retry-After` is not surfaced by the pinned client and would apply to one item only. Finished outbox rows are never pruned. Owner may revisit: 1-hour receipt re-arm suppression, 128 KiB payload limit, no post-expiry resubmission for receipts and profiles.
