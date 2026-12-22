# DB · Implement durable tables and migrations


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Persistence worker / durability reviewer. Allowed files: :android-runtime storage/**. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, deployment, or pushes.

**Canonical references** · Technical Specification: Persistent conceptual model. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Provide DAOs and migration/export evidence for stable IDs, dedup, tombstones, outbox, receipt intent, replay lookup and bounded quarantine records. Test restart, concurrent inserts, rollback and old schema migration. Leave E2EE transaction runner integration to IN. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · Run the applicable exact baseline in [build.md](../build.md). Record test class names and XML results. Before activation add the task-specific command for any device or live gate whose environment is still unavailable.
