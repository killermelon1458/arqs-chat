# Development resource allocation

**Purpose:** record who does the remaining work. The policy is in [AGENTS.md](../../AGENTS.md#development-resource-allocation); the [task registry](tasks/README.md) remains authoritative for readiness and progress. A recommendation here is not authorization.

## Policy (owner, 2026-12-25)

Claude usage is being conserved. The temporary authorization of 2026-12-24 for Claude workers has ended. Kilo Auto Free does implementation, tests, documents and first-pass reviews; the coordinator does small fixes, integration, device and live work; any Claude or other paid worker needs the owner's approval for that specific task.

## Kilo availability

Confirmed 2026-12-25 on Gateway: `kilo --version` 7.11.3; one `kilo run -m kilo/kilo-auto/free` probe returned normally. Earlier "Model not found" and "unavailable for this account" errors may have come from a bug in a recent Kilo release.

## Remaining work

Plan approved by the owner on 2026-12-25, with changes. Stages 0 and 1 of the [file transfer design](FILE_TRANSFER_DESIGN.md) are merged; its recommendations D1-D8 are accepted.

Order: K1, K2; **picture sync** (K6 and its wiring), because it sends one packet; then TACR preparation (API check, K3, K4, standalone device test, `poll()` report to TACR); then ask for C1a. Publish a short report with each APK and one when asking. Nothing unreviewed merges to `main`.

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
- Picture sync trust wiring (verified, unblocked contacts only; the user's chosen picture for a contact wins; metadata removed; confirm once before an existing picture is shared).
- Standalone TACR device test and the `poll()` event-loss report for the TACR project.
- Review and correct every Kilo diff.

### Needs Claude: not approved

Ask again only after the TACR API check, K3, K4 and a standalone TACR test on the S21 and tablet (pinned library, generated file, local transfer, process killed partway, resumed, SHA-256 compared; no server or app integration). Give updated estimates for each and say what Kilo has covered.

| Request | Content |
|---|---|
| C1a | A complete durable transfer that survives restarts |
| C1b | Pause, cancel, background transfer and the remaining edge cases |
| C2 | Independent security and durability review of the TACR integration |

If picture sync trust or storage rules need a stronger review than Kilo can give, ask for that part alone. The security review owed for route repair (SEC gate) is separate and still open.
