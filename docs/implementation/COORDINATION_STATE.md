# Coordination state

Snapshot for the next coordinator. Reconciled 2026-12-24 from Git, task pages, protected logs and the previous Copilot session. The [task registry](tasks/README.md) stays authoritative for readiness; this page records what is in flight and where documents lag behind evidence. Rewrite it at each handoff.

## Coordinator

Claude Code, since GitHub Copilot's allowance ran out. Publication follows the standing policy in `AGENTS.md`. No merge of unaccepted work, deploy, release, force-push or additional billing.

## Owner decisions, 2026-12-24

- Retry budget is five per transport packet; up to 18 automatic submissions per logical message is acceptable under the approved limits.
- Silent message loss after transport ACK is not an accepted delivery guarantee. No application delivery receipt before durable acceptance.
- R3 belongs with contact publication and recovery; R4 and R5 follow their real technical prerequisites.
- Until the promotional usage reset, Claude workers need no per-worker approval (see `resource-allocation.md`).

## In flight

| Item | State | Next step |
| --- | --- | --- |
| IN | Accepted (development), integrated at `012e601`; release blockers IN-R1, IN-R2 | Owner decisions in `tasks/IN.md` |
| OUT | Accepted (development), integrated at `fa79a12` | Wiring obligations in `tasks/OUT.md` |
| NETQ | `task/NETQ` `161f2b5`; offline gate 234 tests, 1 gated skip, at `fdd9951`; live probes done | Remaining cases in `net-qualification.md` |
| PAIR-R3 | Accepted (development), integrated at `651d02d` | PAIR-R4 is Ready |
| LIFE | Accepted (development), integrated at `ad71b72`; LIFE-R1 to R3 open | R3 integration must close LIFE-R1 and address R3 |
| RT | Accepted (development), integrated at `cd237c0` | Seams in `tasks/RT.md`; no device case run |
| PAIR-R4 | Accepted (development), integrated at `ccf732a`; lost-key case open | Owner decision on confirmed-missing keys |
| PAIR-R5 | Planned; design proposed in `PAIR_R5_DESIGN.md` | Owner decisions, then review; code after R3 |

PAIR and PAIR-R12: development-accepted at `1d7fbd3`. R1, R2, I5 cleared for development only. R3-R5 and final security acceptance open; route-only disabled.

Gradle runs are serialized with `flock $HOME/.gradle/arqs-chat.lock`.

## Carry-forward points

- IN review findings and owner decisions: `tasks/IN.md`.
- OUT must match: receipt intent `recipientIdentityId` is the peer receiving the receipt; outgoing rows store recipient = peer, sender = local identity.
- WIREUP must call `reprocessDeferred()` at startup and after contact publication.
- A revision-0 profile name cannot replace a different pairing-derived name.

## Other discrepancies

- `PAIR_CLAUDE_HANDOFF.md` and the older `resource-allocation.md` rows predate the OUT freeze and IN review.
- `.codex/` notes and `/home/obtuse` paths in older task text are historical.

## Evidence

- Session export `/tmp/arqs-copilot-session.md` (not durable). Checkpoints: `~/.copilot/session-state/c8471b55-06e4-492b-b917-3faa841dc65c/checkpoints/`.
- Logs: `$HOME/logs/arqs-chat/{IN,NETQ,PAIR-R12}/`.
- Toolchain: JDK `~/.local/share/arqs-chat/jdk-21`, SDK `~/Android/Sdk`, Maven `.arqs-maven` in the main checkout; `--max-workers=1`, one Gradle run at a time.
