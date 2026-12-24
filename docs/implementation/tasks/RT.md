# RT · Integrate Android runtime and harness


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Android worker / Android privacy reviewer. Allowed files: :android-runtime platform/** and harness/androidTest/**. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, or deployment. Publication follows the Git publication policy in AGENTS.md.

**Canonical references** · Technical Specification: Privacy and lifecycle; Validation: Background and reliability. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Test foreground/background scheduling, single poll ownership, shutdown/restart, permissions, privacy of notifications/backups and persisted queue under process death. Retry counters, deadlines, packet expiry evidence and post-expiry attempt counts survive process restarts without resetting budgets or bursting overdue work. Scheduling follows the [authoritative outbound delivery policy](../../technical/ARQS_Chat_V1_Technical_Specification.md#v1-outbound-delivery-policy); do not add a separate reconciliation/polling protocol. Headless real-library path without production UI. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · Run the applicable exact baseline in [build.md](../build.md). Record test class names and XML results. Before activation add the task-specific command for any device or live gate whose environment is still unavailable.
