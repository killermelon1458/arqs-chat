# Coordination state

Handoff snapshot for the next coordinator, rewritten 2026-12-24 after RT integration. The [task registry](tasks/README.md) is authoritative for readiness and revisions; [release blockers](PAIR_RELEASE_BLOCKERS.md) and each task page hold review results.

## Coordinator

Claude Code, since GitHub Copilot's allowance ran out. Publication follows the Git policy in `AGENTS.md`. No merge of unaccepted work, deploy, release, force-push or additional billing. Claude workers need no per-worker approval until the promotional usage reset (`resource-allocation.md`, whose older rows are out of date).

## State

- Development-accepted and on `main`: FND, WIRE, NET, DB, PAIR, PAIR-R12, PAIR-R3, PAIR-R4, PAIR-R5 (gate off), IN, OUT, LIFE, RT, NETQ (measurements only), IN-FIX, UI (fake engine), INT offline device cases. None is security or release accepted. Engines are not wired into the app.
- In progress: two-phone live cases (`task/INT-LIVE`), WIREUP, R5 option D, KEY-R1 design. Then reboot cases (neither phone is restart-confirmed).
- Owner decisions of 2026-12-24 (second set): R5 option D; one app-owned Keystore key for session rows (design and review first); never block screenshots; keep the 60 s early-resend age; refused replaced-route messages are visible losses; single route/server is V1 policy only (see the architectural direction). Priority: a working V1 proof of concept. Nothing is waiting on the owner.

## Method

One worker per task in its own worktree, separate read-only reviewer, coordinator reruns the full gate on the merged tree, then integrates and pushes. At most two implementation workers. Serialize Gradle: `flock $HOME/.gradle/arqs-chat.lock ./gradlew --offline --no-daemon --max-workers=1 -ParqsMaven="$CHAT_MAVEN" ...` with JDK `~/.local/share/arqs-chat/jdk-21`, SDK `~/Android/Sdk`, Maven `.arqs-maven` in the main checkout. Logs: `$HOME/logs/arqs-chat/`. Task and `coordinator/*` worktrees under `$HOME/git-worktrees/` are preserved.

## Current assignment

Agent Exchange `projects/arqs-chat/implementation-orchestration/followups/2026-12-24-owner-decisions-and-next-work.md` at `dd49b5c` (owner-triggered). It records the owner's answers to all open decisions; they are now in the canonical documents. Publish reports under that job's `responses/`.

Order: record decisions; signed test build and smoke test on both phones; UI; IN-FIX; PAIR-R4 lost-key quarantine; PAIR-R5 design, review, implementation; INT cases that are not blocked.

Device notes: build and run steps are in `build.md`. The S7 screen times out after 15 s; send `input keyevent KEYCODE_WAKEUP` during UI tests. Install with `--user 0` (the S21 has a second profile).

Devices (only these): `8e760c22` Galaxy S7, Android 8.0 (API 26); `R5CR3050Z7T` Galaxy S21, Android 14 (API 34). Allowed actions and prohibitions are in the assignment. Emulators are allowed; none is installed.

## WIREUP and integration obligations

See the acceptance sections of `tasks/IN.md`, `OUT.md`, `LIFE.md`, `PAIR-R3.md`, `PAIR-R4.md` and `RT.md`: notably a credential store, `ChatRuntimeOwner` in the app, `AndroidE2ee.load`, UI for quarantined rows and deferred losses, and a `Retry-After` source.

## History

Predecessor checkpoints: `~/.copilot/session-state/c8471b55-06e4-492b-b917-3faa841dc65c/checkpoints/`. `.codex/` notes and `/home/obtuse` paths in old task text are historical.

## Android 8/9 cannot reach the server (2026-12-24, physical device + live server)

`https://arqs.voidpoint.us` accepts TLS 1.3 only (TLS 1.2 gets `protocol_version`, checked with `openssl s_client`). Android has no platform TLS 1.3 before API 29, so the S7 (API 26) fails every HTTPS request with `SSLHandshakeException`, which the transport reports as `Temporary`. The S21 (API 34) reaches `/health` through both `HttpsURLConnection` and `ARQSClient`. min SDK is 26. Owner decision pending: allow TLS 1.2 on the server, bundle Conscrypt in the app, or raise min SDK to 29. First two-phone run `20261225T014109Z-361ee7a8`: 0 passed, 2 failed at setup, 10 skipped; server cleanup complete, both identities deleted.

## Checkpoint 2026-12-24 (usage limit reached)

- **Live server, one device (S21, not two-device evidence):** `task/INT-LIVE` `ce80024`, run `20261225T015357Z-31b31ab4-one-device`: 12 passed, 0 failed, 0 skipped; server cleanup complete; test package uninstalled. Two-phone run still blocked by the TLS finding above. Harness not yet integrated; its single-device change had no separate review.
- **PAIR-R5 option D:** `task/PAIR-R5-D` `b7ad485`, independent review accepts for development. Next: merge, rerun full gate, integrate. Record as open: `ContactPublisher.rebind` retires a different-endpoint route without revoking its link; route-only responder revocation can stale the offerer's repair (security review item); replaced-route loss is not shown until WIREUP surfaces `deferredStatus()`.
- **KEY-R1:** design `task/KEY-R1-design` `ebcbe87` approved for implementation (start after R5-D merges). Owner choices pending: one action for all affected rows; keep legacy read fallback; leave old per-row keys; accept a persistently ambiguous key blocking pairing in V1.
- **WIREUP:** `task/WIREUP`, partial; worker told to commit, push and stop. Not reviewed or gated.
- **Owner decision pending:** TLS 1.2 on the server, Conscrypt in the app, or min SDK 29.
