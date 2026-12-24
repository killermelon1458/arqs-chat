# INT · Qualify headless integration


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Coordinator / independent security and device reviewer. Allowed files: :android-runtime qualification/** test sources only. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, or deployment. Publication follows the Git publication policy in AGENTS.md.

**Canonical references** · Validation: Gates and evidence and Required cases and pass conditions. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Run authorized disposable real-library transport checks, API 26 emulator and two-device qualification when permitted. Record observed rollback/replay/receipt evidence and blockers. Fixes return to owning task. Verify the assigned PAIR integration acceptance in [PAIR_INTEGRATION_ASSIGNMENTS.md](../PAIR_INTEGRATION_ASSIGNMENTS.md), including cancel-without-decline, response QR before route retry, recovered-but-unpublished identities, inbound published/unblocked-contact gating, blocked-contact enforcement, lifecycle ordering, replacement-target validation, source truth and coordinator/log hygiene. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · Run the applicable exact baseline in [build.md](../build.md). Record test class names and XML results. Before activation add the task-specific command for any device or live gate whose environment is still unavailable.
