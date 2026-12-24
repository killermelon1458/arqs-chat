# LIFE · Integrate contact and route lifecycle


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Engine worker / independent capable reviewer. Allowed files: :core lifecycle/**. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, or deployment. Publication follows the Git publication policy in AGENTS.md.

**Canonical references** · Product Requirements: Contact lifecycle and server switching. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Prove local disable before cleanup, no stale generation effects, blocking and server switch, own-name revisions, nickname collisions, local-only avatar and history attribution. Review backup exclusion and credential separation with RT. **PAIR integration I6:** persist the block/disable marker before asynchronous engine revocation; keep identity-only for route-pending sessions on disconnect/removal; preserve retired route evidence, revoke only links owned by the affected relationship, and reject stale route promotion after lifecycle changes. Block, remove, revocation and server switch stop automatic sends and never silently retarget queued history; preserve undelivered outbox state until authenticated delivery or explicit user abandonment. Follow the [authoritative outbound delivery policy](../../technical/ARQS_Chat_V1_Technical_Specification.md#v1-outbound-delivery-policy). Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · Run the applicable exact baseline in [build.md](../build.md). Record test class names and XML results. Before activation add the task-specific command for any device or live gate whose environment is still unavailable.

## Frozen assignment (2026-12-24)

**Execution base** · The `main` commit that introduced this section. PAIR, IN and OUT are ancestors.

**Executor** · One Claude worker in `$HOME/git-worktrees/arqs-chat-LIFE` on `task/LIFE`; separate Claude reviewer.

**Owned paths** · `core/src/{main,test}/kotlin/us/voidpoint/arqs/chat/core/lifecycle/**` and `android-runtime/src/{main,test}/kotlin/us/voidpoint/arqs/chat/runtime/lifecycle/**` for the adapter.

**Do not edit** · `runtime/pairing/**`, `runtime/security/**` and `runtime/contacts/**` (PAIR-R3 is changing them; call their existing public APIs), IN and OUT paths, `runtime/storage/**`, contract, build files and lockfiles. Report any seam needed.

**Obligations** · I6 as above. Call OUT's `abandon` when history is deleted. Respect IN's route and block dispositions.

**Delivery** · Base and head, commands, XML counts, seam needs and open decisions.
