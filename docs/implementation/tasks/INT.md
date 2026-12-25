# INT · Qualify headless integration


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Coordinator / independent security and device reviewer. Allowed files: :android-runtime qualification/** test sources only. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, or deployment. Publication follows the Git publication policy in AGENTS.md.

**Canonical references** · Validation: Gates and evidence and Required cases and pass conditions. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Run authorized disposable real-library transport checks, API 26 emulator and two-device qualification when permitted. Record observed rollback/replay/receipt evidence and blockers. Fixes return to owning task. Verify the assigned PAIR integration acceptance in [PAIR_INTEGRATION_ASSIGNMENTS.md](../PAIR_INTEGRATION_ASSIGNMENTS.md), including cancel-without-decline, response QR before route retry, recovered-but-unpublished identities, inbound published/unblocked-contact gating, blocked-contact enforcement, lifecycle ordering, replacement-target validation, source truth and coordinator/log hygiene. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · Run the applicable exact baseline in [build.md](../build.md). Record test class names and XML results. Before activation add the task-specific command for any device or live gate whose environment is still unavailable.

## Device smoke test (2026-12-24)

Physical device, offline: 2 of 2 passed on Galaxy S7 `SM-G930U` (Android 8.0, API 26) and Galaxy S21 `SM-G991U1` (Android 14, API 34). Real Keystore, pinned E2EE pairing and seal/open, Room reopen within one process, runtime composition. Without enrollment no maintenance work runs, so the second test is no evidence for maintenance; process death, jobs, Doze, reboot and network cases are unverified. Test packages were uninstalled. The S21 has a second user profile: install with `--user 0`. The first install there, without that flag, targeted all users before uninstall.

## Offline device cases (2026-12-24)

Physical devices, `scripts/int-device.sh`, script at `6fa67f7`, integrated at `319a7c520062c1df64ce731d1dca76fe26570141`: S21 (API 34) 18/18, S7 (API 26) 17/17. Covers state and Keystore aliases across force-stop, job registration, restoration and forced run, forced Doze, notification privacy. **App standby is not demonstrated:** the package stayed exempt (S21 bucket 5) or not idle (S7), so those two passes prove nothing about standby. A forced job run does no sync. Blocked cases are listed in [INT_DEVICE_CASES.md](../INT_DEVICE_CASES.md). No phone was restarted.
