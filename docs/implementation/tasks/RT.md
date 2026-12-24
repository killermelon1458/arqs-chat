# RT · Integrate Android runtime and harness


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Android worker / Android privacy reviewer. Allowed files: :android-runtime platform/** and harness/androidTest/**. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, or deployment. Publication follows the Git publication policy in AGENTS.md.

**Canonical references** · Technical Specification: Privacy and lifecycle; Validation: Background and reliability. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Test foreground/background scheduling, single poll ownership, shutdown/restart, permissions, privacy of notifications/backups and persisted queue under process death. Retry counters, deadlines, packet expiry evidence and post-expiry attempt counts survive process restarts without resetting budgets or bursting overdue work. Scheduling follows the [authoritative outbound delivery policy](../../technical/ARQS_Chat_V1_Technical_Specification.md#v1-outbound-delivery-policy); do not add a separate reconciliation/polling protocol. Headless real-library path without production UI. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · Run the applicable exact baseline in [build.md](../build.md). Record test class names and XML results. Before activation add the task-specific command for any device or live gate whose environment is still unavailable.

## Frozen assignment (2026-12-24)

**Execution base** · The `main` commit that introduced this section. LIFE is an ancestor.

**Executor** · One Claude worker in `$HOME/git-worktrees/arqs-chat-RT` on `task/RT`; separate Claude privacy and durability reviewer.

**Owned paths** · `android-runtime/src/{main,test}/kotlin/us/voidpoint/arqs/chat/runtime/platform/**`, `android-runtime/src/androidTest/**`, a harness package, and the `android-runtime` manifest. No new dependencies: use framework scheduling (`JobScheduler`). Best-effort background delivery, no permanent foreground service, no push service.

**Scope** · Headless composition of the accepted engines: one poll owner, inbound dispatch, outbound `drain()`, lifecycle `recover()` and `runCleanup()` before any route retry, `reprocessDeferred()` at startup and after publication, and notification privacy. See the wiring obligations in `IN.md`, `OUT.md` and `LIFE.md`.

**Do not edit** · Other packages, `runtime/contacts/**` and `runtime/pairing/**` (PAIR-R3), storage, contract, build files and lockfiles. Report missing seams instead, including any that need IN, OUT or LIFE changes. No device is available: state device cases as not run.

## Independent review of `96d600a` (2026-12-24): not accepted

- **B1** · Failed profile packets are re-armed on every maintenance pass, resetting retry budgets.
- **B2** · PAIR-R3's `publishRecovered()` is never called, so crash recovery is missing.
- **Also in correction** · Retry backoff, identity-unavailable wake loop, job registration from the foreground, destructive revoke on one link listing, backup exclusions.

Correction extends to `core/outbound` and `runtime/outbound` for B1.

**Seams owed (WIREUP or coordinator)** · An ARQS credential store; `ChatRuntimeOwner` on the app's `Application`; `AndroidE2ee.load` so permanent key loss is detected; sender identity in IN's `DeferredReport`; per-origin transports in `PairingCoordinator` for retired servers; `androidTest` dependencies. No device case has run.
