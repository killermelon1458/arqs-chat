# Development resource allocation

**Purpose:** record who does the remaining work. The policy is in [AGENTS.md](../../AGENTS.md#development-resource-allocation); the [task registry](tasks/README.md) remains authoritative for readiness and progress. A recommendation here is not authorization.

## Policy (owner, 2026-12-25)

Claude usage is being conserved. The temporary authorization of 2026-12-24 for Claude workers has ended. Kilo Auto Free does implementation, tests, documents and first-pass reviews; the coordinator does small fixes, integration, device and live work; any Claude or other paid worker needs the owner's approval for that specific task.

## Kilo availability

Confirmed 2026-12-25 on Gateway: `kilo --version` 7.11.3; one `kilo run -m kilo/kilo-auto/free` probe returned normally. Earlier "Model not found" and "unavailable for this account" errors may have come from a bug in a recent Kilo release.

## Remaining work

Design: [file transfer](FILE_TRANSFER_DESIGN.md) (on `task/FILES` until merged). Stages 0 (pictures) and 1 (single-packet files) are implemented and reviewed; device check and merge remain.

### Kilo, one at a time, offline

| Task | Scope | Owned paths | Validation |
|---|---|---|---|
| K1 | Cancel wording and the disabled attach button's missing explanation (stage 1 leftovers) | `app/ui` | `:app:testDebugUnitTest` |
| K2 | Inbox batch derived from the response cap and packet limit | `android-runtime` transport, its test | `:android-runtime:testDebugUnitTest` |
| K3 | Transfer state machine, pure Kotlin, against a fake engine: states, cancel before offer, peer limits, window bound | `files/**/transfer/**` | `:files:test` |
| K4 | One limit calculation extended for TACR and large values, boundary tests at 256 KiB, 1 MiB and one other | `files/**/FileLimits*` | `:files:test` |
| K5 | Transfer progress, cancel and limit-with-cause UI against existing ports | `app/ui` | `:app:testDebugUnitTest` |
| K6 | Picture sync image preparation: resize to 512 px, re-encode, metadata removed, image-bomb refusal | one new file and test | unit tests |
| K7 | First-pass review of each coordinator or Claude diff, and draft updates to the product and protocol documents | read only, then `docs/**` | coordinator check |

### Coordinator

- Check the TACR `v0.1.0-alpha.2` API against its public source (retry, resume, progress, dropped failure events) and write the engine port that K3 and K5 build on.
- Shared interfaces, build files, TACR pin, contracts, Room migrations, integration and merges.
- Device and live tests, inventories, cleanup, APKs and reports.
- Picture sync trust wiring (verified, unblocked contacts only; a user-set picture always wins; confirm before sending an older picture).
- Review and correct every Kilo diff.

### Needs Claude (ask before starting)

| Request | Why not Kilo | Size (estimate) | If it waits |
|---|---|---|---|
| C1: TACR engine adapter in `android-runtime` with restart, resume, cancel, custody and storage, plus the foreground service | Broad stateful durability work across shared packages, on a prerelease library | one worker, about 400-600k tokens | No files above one packet |
| C2: independent security and durability review of the integrated stage 2 | The design requires an independent review before merge; a free first pass is not enough | one reviewer, about 150-250k tokens | Stage 2 stays on its branch, unmerged |

The security review already owed for route repair (SEC gate) is separate and still open.
