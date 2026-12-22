# OUT · Integrate durable outbound workflow


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Engine worker / independent capable reviewer. Allowed files: :core outbound/**. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, deployment, or pushes.

**Canonical references** · Messaging Protocol: Size and delivery constraints. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Prove durable admission, immutable sealed bytes/UUID retry, authenticated evidence merge, no regression on late receipts, repair preserving logical UUID, bounded retries and no return of deleted history. Coordinate receipt intent interface through FND/DB. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · Run the applicable exact baseline in [build.md](../build.md). Record test class names and XML results. Before activation add the task-specific command for any device or live gate whose environment is still unavailable.
