# IN · Integrate atomic inbound acceptance


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Durability integration worker / independent capable reviewer. Allowed files: :core inbound/** and :android-runtime acceptance/**. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, deployment, or pushes.

**Canonical references** · Messaging Protocol: Inbound dispositions; Validation: Messaging and receipts. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Deliver one coordinated transaction/ACK package. Prove shared rollback, commit-before-ACK crash, duplicate recovery, two-contact dispatch, deferred persistence and bounds, transient no ACK and terminal identity loss. Verify authenticated receipt intents and unsupported-content disposition. **PAIR integration I4:** inbound acceptance requires a published, unblocked contact; an active E2EE relationship or recovered approval by itself is insufficient. Test absent, blocked, and newly published contacts, including restart/recovery, without acknowledging unauthorized messages. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · Run the applicable exact baseline in [build.md](../build.md). Record test class names and XML results. Before activation add the task-specific command for any device or live gate whose environment is still unavailable.
