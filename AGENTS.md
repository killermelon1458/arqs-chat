# ARQS Chat implementation

Start with [the task registry](docs/implementation/tasks/README.md). The registry is the source of readiness, ownership and progress. Select a Ready task only when the owner assigns that task or authorizes choosing from Ready tasks. Use the task's prerequisites, paths and acceptance criteria. Read the referenced canonical sections before editing.

## Authoritative identity trust architecture

Agents implementing or reviewing identity, pairing, transport independence or related security behavior must read and follow [User-Controlled Identity Trust](docs/architecture/USER_CONTROLLED_IDENTITY_TRUST.md). This is an authoritative architectural principle governing identity trust and the separation of cryptographic identity from real-world identity and transport. User-controlled identity authentication must not be treated as an architectural deficiency merely because real-world identity or physical proximity cannot be independently verified programmatically. Assess findings against the approved trust model.

PAIR work must also follow the current [integration assignments](docs/implementation/PAIR_INTEGRATION_ASSIGNMENTS.md) and [release-blocker register](docs/implementation/PAIR_RELEASE_BLOCKERS.md). Development acceptance is not final security acceptance; route-only repair stays disabled until its separately assigned qualification passes.

- Confirm the reviewed prerequisite revisions are ancestors of the task base. The coordinator creates, moves and removes worktrees under `$HOME/git-worktrees/arqs-chat-<TASK_ID>` and assigns their branch and base. Workers use the assigned worktree and report a missing or occupied checkout. Never overwrite, stash or reset another agent's work.
- Own only the task paths. Keep build files, dependency locks and shared interfaces with the coordinator unless the package explicitly owns them. Escalate overlapping ownership, contract or library incompatibility, and material trust, privacy, durability, cost or product decisions. Record the affected task and continue independent work within scope.
- Reuse the installed OpenJDK 21, checked-in Gradle wrapper, existing Gradle cache, Android SDK configured through `ANDROID_HOME` and checksum-verified Maven input in the main checkout. The [build instructions](docs/implementation/build.md) give exact paths and commands. Do not install another SDK, JDK, Gradle distribution or compiler when a compatible version is installed. Report any actual missing resource before changing the toolchain.
- The pinned ARQS and E2EE source checkouts listed in [build instructions](docs/implementation/build.md) are reference-only. Read only task-relevant files at the recorded commits with `git show <pinned-revision>:<path>`; do not assume the checked-out branch matches the compiled dependency. Do not edit or build those repositories, or use them as Gradle dependencies. Kilo workers that need these references must run with read-only mounts for both repositories; verify they are readable but not writable inside the worker namespace. Do not rely on prompt-only restrictions.
- Run the task's exact validation, including negative cases. Record exact commands and actual outcomes with reasons for skips. Use disposable fixtures. Live server and device checks follow recorded authorization and host procedures.
- Review and stage exact task paths. Commit, and publish as described under Git publication. Do not merge, deploy or start another task without authorization. Keep task branches free of registry status edits so parallel work stays disjoint.
- Hand off task ID, base and head commit, paths, decisions, validation, defects and resume point. The coordinator updates the registry upon claim/review/handoff, reviews the diff and reproducible evidence, and records the accepted integrated revision. A worker report or compile-only result cannot unblock dependents.

## Git publication

The owner grants standing authorization for routine commits and pushes to the existing public ARQS Chat GitHub repository. It supersedes earlier requirements for individual push approval and is independent of any temporary resource-allocation authorization.

- Push accepted changes to `main` as part of normal integration. Coordination and documentation commits on `main` are routine pushes.
- Task and worktree branches may be published as work progresses, including incomplete or unreviewed work. Short-lived branches may stay local. Prefer publishing longer-running work, meaningful checkpoints and completed assignments.
- Keep branch ownership, task isolation and integration procedures. Verify each push succeeded and report failures.
- Publishing is not implementation acceptance, security acceptance or release authorization. Do not merge unaccepted work into `main` to publish it.
- Never commit credentials, private keys, tokens, sensitive runtime data or local configuration with secrets. Use proportionate routine checks, not a history audit before every push.
- Force-push, destructive history rewriting and release publication need separate approval.

The repository and its history are intentionally public; unfinished work, documented defects and review findings are acceptable there. Keep publication routine: no special reports or extra owner prompts.

## Development resource allocation

Choose the executor by expected total delivery cost and risk: implementation effort, coordination, independent review, likely rework, delay, and the consequences of a defect. Free-agent usage is not an objective. Do not require a failed Kilo Auto Free attempt before escalating when task complexity, security/durability sensitivity, prior performance, or review burden already justify a more capable agent.

- Use Kilo Auto Free for narrow, well-specified, low-risk work with local deterministic tests and contained ownership.
- Use direct Copilot/coordinator implementation for small surgical changes, integration decisions, and work whose shared-interface or repository context makes delegation more expensive than doing it directly.
- Recommend a capable paid development agent (for example Claude or Codex) early for broad stateful work, security/trust boundaries, durability/recovery, complex dependency integration, or repeated high-cost rework. Keep implementation and required independent review separate.
- A paid recommendation is not authorization. Do not start a paid agent, incur a charge, or buy credits without explicit owner approval. Prepare a self-contained handoff with the task base/head, ownership, canonical docs, pinned references, existing work, known defects, acceptance gates, and exact validation.
- Reevaluate when scope, prerequisites, model availability, or evidence changes. Continue independent Ready work while an escalation waits; do not bypass prerequisites or independent-review gates to create work.

Use the [resource-allocation assessment](docs/implementation/resource-allocation.md) for current task recommendations. Respect Gateway's limit of two implementation workers and serialize substantial Gradle builds.

The coordinator may run an authorized task with `kilo run -m kilo/kilo-auto/free` non-interactively from its assigned worktree. Keep existing Kilo permissions and use the [build environment](docs/implementation/build.md). Make prompts self-contained and keep worker inspection inside the assigned worktree. Pass the approved Maven input to Gradle through the documented environment. Redirect output and record the exit code under a task-specific local log directory outside the repository. Read the completion summary, Git diff and test results. Review and integrate independently.

For the existing Kilo configuration, keep all worker reads and edits in the assigned worktree. Pass the pinned Maven path only as the Gradle `-ParqsMaven="$CHAT_MAVEN"` argument. The coordinator verifies the artifacts. Avoid entering the main checkout from a worker. Bound each invocation with a coordinator-owned shell timeout sized to the assignment and record exit status 124 as a wrapper timeout.
