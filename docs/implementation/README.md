# Implementation decision record

Planning baseline `89a987b7951f508beac45a79c5a5dc006e5e0f1c` on local `main`. All ten planning documents match Agent Exchange `db1bbb0e392e666a58acecc3f62650b7834ff7bd` after link normalization. [Canonical planning index](../README.md)

The [PAIR architecture, implementation, and reuse audit](PAIR_ARCHITECTURE_AUDIT.md) records the historical read-only audit and owner-facing recommendations. The current review and acceptance gates are in the linked review record and blocker register below.

The [development resource allocation assessment](resource-allocation.md) records current executor recommendations and escalation gates. PAIR submission `865572aa604af35ba65fc41a791228e71d62c054` has owner-authorized development acceptance based on the independent review and 223 reproduced offline tests. R1/R2 and I5 passed targeted review and the 226-test integrated gate; the accepted correction is on local `main` at `1d7fbd3574375613e43f222e63c3f8dd5f819cd6`. `IN` is Ready at this base, while `OUT` awaits retry/TTL policy. Final security acceptance and R3-R5 remain outstanding. See the [review record](PAIR_INDEPENDENT_REVIEW_865572.md), [release blockers](PAIR_RELEASE_BLOCKERS.md), and [task registry](tasks/README.md).

## Decisions and freeze gates

| Status | Area | Decision or evidence |
| --- | --- | --- |
| Approved scope | Product | Native Android, one-to-one protected text over ARQS, multiple contacts on one endpoint, explicit pairing and verified receipts. Public enrollment only. File sending needs separate review and authorization. |
| Observed | ARQS Kotlin | `us.voidpoint.arqs:arqs-kotlin:0.1.1` at `471ddc7e0ecd86b745294072cc308d239f19f47d`. API 26 example with compile SDK 36.1. Explicit packet IDs and caller ACK, node-wide mailbox. Reference server example allows 262144 packet bytes. |
| Observed | E2EE Android | `0.2.0-dev.2` source baseline `8c83d1ae19816c28aa39c059b15addfeae95ae92`. API 26, Java 17 bytecode, compile SDK 36, shared SQLite transaction integration with documented Room 2.7.2 example. Use the exact upstream protocol and carrier mapping. |
| Observed | Reuse | Pumping Tracker `0b679abf6c0bbc0bc60aedbe8003404ebc4760d9` contains QR screen, pairing card, relay factory, carrier and device tests cited in the audit. Adapt presentation and link validation. Audit expressly identifies the single-peer mailbox assumption as unsuitable for Chat. |
| Frozen | Foundation | See [build and dependency pins](build.md). Compose and Room code generation are later lane prerequisites. |
| Approved | Namespace and compatibility | Application ID and immutable context are `us.voidpoint.arqs.chat`. Keep API 26 support. |
| Pending authorization | Deployment inputs | The disposable origin, policy, and deployed limits are NETQ inputs listed in [build.md](build.md). |
| Review required | Wire and pair formats | Freeze strict UTF-8 JSON Chat event v1 and proposed `arqschat1:` Base64URL text wrapper with the upstream artifact intact. Require matching context/relationship, exact invite/response association, source verification, no trust promotion from route fields, and explicit route-only review. Confirm artifact cap, QR fit and distinct invitation/link expiry. |
| Review required | Storage | Shared Room/SQLite with E2EE runner owning acceptance transaction. Persist app dedup, tombstones, replay-to-receipt lookup and receipt intent together with acceptance. Test rollback on handler/DAO failure. ACK only from committed disposition. Retain immutable outbound event and exact sealed bytes/packet ID for uncertain retry. |
| Partially approved | Resource policy | Owner-approved outbound retry, packet-TTL, rate-cap and post-expiry resubmission defaults are defined in the [V1 technical specification](../technical/ARQS_Chat_V1_Technical_Specification.md#v1-outbound-delivery-policy); NETQ must verify deployed support. Inbound poll ownership, batch/concurrency and quarantine/custody caps remain qualification-gated. Stop automatic resend for terminal route/block failures. |

### Route and custody policy

Route-only repair starts from a pinned verified contact. A matched full fingerprint in a wrapper is a comparison, not an authentication result. Approve the exact reviewed offer and verify configured HTTPS origin, both endpoints, direction, matching link ID and current bidirectional status. Keep authenticated relationship unchanged. Use contact/route generations to reject stale asynchronous completion across cancel, block, disconnect or server switch. Persist local disable before network cleanup. Retry uncertain cleanup explicitly and preserve history ownership by original identity. Require independent review of the route-only offer before freeze.

Inbound uses the upstream mapping for uniform finalized ACK, durable bounded ciphertext custody for deferred items, and no ACK on transient without custody. Dispatch across all relevant contact candidates before disposition. Never derive successful peer delivery from ARQS acceptance. Enqueue delivery receipt with the acceptance transaction and keep read monotonic and foreground-driven. Quarantine carries only encrypted bytes and minimal bounded metadata, and reprocesses after pairing with expiry and idempotent cleanup.

## Interfaces and file ownership

The foundation defines four Gradle modules, with one package root matching the confirmed namespace. `:contract` is pure Kotlin shared types and fake/test fixtures. `:core` is headless wire and engine policy. `:android-runtime` owns persistence, libraries, Android background and disposable harness. `:app` owns Compose and production composition wiring. Each task owns distinct subpackages under the normal `src/main/kotlin/us/voidpoint/arqs/chat/` and its corresponding test roots. Keep dependency wiring with the coordinator. [Task registry](tasks/README.md) · [Frozen interfaces](contract.md)
