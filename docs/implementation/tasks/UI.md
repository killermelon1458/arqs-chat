# UI · Build production Compose UI


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Claude / UI and accessibility reviewer. Allowed files: :app ui/** and corresponding UI tests. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, or deployment. Publication follows the Git publication policy in AGENTS.md.

**Canonical references** · UI Specification: Screen/navigation requirements and Interaction and accessibility acceptance. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Use accepted contract and deterministic fake. Test selection, lifecycle, accessibility, pairing review and uncertainty states. Production wiring and final acceptance require INT; hand wiring to WIREUP. **PAIR integration I2/I3/I7/I8:** dismissing inviter-side response review makes no engine call and preserves the invitation; display the responder QR before awaiting route/network work; explain replacement as an explicit identity-continuity decision and do not imply any unrelated contact is a valid target; report the actual acquisition source and never log sessions, artifacts or link codes. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · Run the applicable exact baseline in [build.md](../build.md). Record test class names and XML results. Before activation add the task-specific command for any device or live gate whose environment is still unavailable.
