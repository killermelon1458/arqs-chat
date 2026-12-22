# PAIR · Integrate E2EE identity and pairing


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Security integration worker / independent capable reviewer. Allowed files: :android-runtime pairing/** and security/**. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, deployment, or pushes.

**Canonical references** · Pairing and Identity: Proposed wrapper contract and Partial outcomes and recovery. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Use actual library for identity, inspect, approval and completion. Cover wrong origin, cancelled/expired/mismatched artifact, remote review and replacement, stale route operations and partial success. Require reviewed route-only rules and independently verified compatibility. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · Run the applicable exact baseline in [build.md](../build.md). Record test class names and XML results. Before activation add the task-specific command for any device or live gate whose environment is still unavailable.
