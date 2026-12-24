# Coordination state

Handoff snapshot for the next coordinator, rewritten 2026-12-24 after RT integration. The [task registry](tasks/README.md) is authoritative for readiness and revisions; [release blockers](PAIR_RELEASE_BLOCKERS.md) and each task page hold review results.

## Coordinator

Claude Code, since GitHub Copilot's allowance ran out. Publication follows the Git policy in `AGENTS.md`. No merge of unaccepted work, deploy, release, force-push or additional billing. Claude workers need no per-worker approval until the promotional usage reset (`resource-allocation.md`, whose older rows are out of date).

## State

- Development-accepted and on `main`: FND, WIRE, NET, DB, PAIR, PAIR-R12, PAIR-R3, PAIR-R4, IN, OUT, LIFE, RT, NETQ (measurements only). None is security or release accepted. No device case has run, and the engines are not yet wired into the app.
- NETQ follow-up: `ArqsTransport` labels the server's HTTP 400 size rejection `Invalid`, not `Oversize`.
- PAIR-R5: design proposed, not approved. INT, UI, WIREUP: blocked.

## Method

One worker per task in its own worktree, separate read-only reviewer, coordinator reruns the full gate on the merged tree, then integrates and pushes. At most two implementation workers. Serialize Gradle: `flock $HOME/.gradle/arqs-chat.lock ./gradlew --offline --no-daemon --max-workers=1 -ParqsMaven="$CHAT_MAVEN" ...` with JDK `~/.local/share/arqs-chat/jdk-21`, SDK `~/Android/Sdk`, Maven `.arqs-maven` in the main checkout. Logs: `$HOME/logs/arqs-chat/`. Task and `coordinator/*` worktrees under `$HOME/git-worktrees/` are preserved.

## Waiting on the owner

| Topic | Question | Recommendation | Where |
| --- | --- | --- | --- |
| Inbound loss | Extend 24 h deferral to at least the 7-day TTL? | Yes | `tasks/IN.md` |
| Inbound loss | One resend before expiry after hearing from the recipient? | Yes | `tasks/IN.md` |
| Inbound loss | Quota or clock refusal: drop but show it? | Yes for V1 | `tasks/IN.md` |
| Inbound loss | App custody for unpublished peers? | Yes, per-contact cap, 7 days | `tasks/IN.md` |
| Inbound | Pending route: keep holding unacknowledged? | Yes | `tasks/IN.md` |
| ARQS | Request an inbox cursor or defer operation? | Yes, follow-up | IN-R2 |
| Route repair | Seven design decisions | See table | `PAIR_R5_DESIGN.md` |
| Pairing spec | Discard after a route attempt is now refused | Amend spec | `tasks/PAIR-R3.md` |
| Lost key | Allow explicit quarantine after repeated confirmed failures? | Yes | `tasks/PAIR-R4.md` |
| Activation | UI work and Compose pins; devices for INT | Owner's call | registry |

## WIREUP and integration obligations

See the acceptance sections of `tasks/IN.md`, `OUT.md`, `LIFE.md`, `PAIR-R3.md`, `PAIR-R4.md` and `RT.md`: notably a credential store, `ChatRuntimeOwner` in the app, `AndroidE2ee.load`, UI for quarantined rows and deferred losses, and a `Retry-After` source.

## History

Predecessor checkpoints: `~/.copilot/session-state/c8471b55-06e4-492b-b917-3faa841dc65c/checkpoints/`. `.codex/` notes and `/home/obtuse` paths in old task text are historical.
