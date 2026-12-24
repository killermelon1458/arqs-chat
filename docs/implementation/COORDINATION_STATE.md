# Coordination state

Snapshot for the next coordinator. Reconciled 2026-12-24 from Git, task pages, protected logs and the previous Copilot session. The [task registry](tasks/README.md) stays authoritative for readiness; this page records what is in flight and where documents lag behind evidence. Rewrite it at each handoff.

## Coordinator

Claude Code took over from GitHub Copilot (usage allowance exhausted). Owner direction: reconcile and report; **start no new implementation without owner direction**. Still in force: no push, merge, deploy, unauthorized live operation or new paid-agent run.

## Owner decisions, 2026-12-24

- Commit the policy consolidation and this handoff to local `main`.
- Retry budget is five per transport packet; up to 18 automatic submissions per logical message is acceptable under the approved timing, triggering and rate limits.
- Silent message loss after transport ACK is not an accepted delivery guarantee. No application delivery receipt before durable application acceptance.
- Run a fresh independent review of IN at `8151b0b` (no code changes), then coordinator offline validation.
- NETQ: reconcile records with actual live operations, preserve both cleanup records where recoverable, document gaps, run offline validation and the two authorized size probes.
- Reevaluate R3-R5 dependencies; R3 belongs with contact publication and recovery, not final wiring.
- Freeze and allocate OUT.
- Publish `main`, `task/IN`, `task/NETQ` to the public repository after a secrets and privacy check; no force-push; do not present unaccepted branches as releases.
- Temporarily, until the promotional usage reset, Claude implementation and review workers need no individual approval. No additional billing. Validation, security review and worktree isolation still apply.

## Git

- Local `main` is `460e85d`, 50 commits ahead of `origin/main` (`0a63a31`). `task/IN` and `task/NETQ` exist only on this machine.
- `origin/task/PAIR` matches local; `origin/task/PAIR-instant` (`5fd909f`) is 13 behind local, whose head is in `main`.
- Every other task and coordinator branch except IN and NETQ is contained in `main`. All worktrees were clean.
- Uncommitted on `main`: the outbound-policy consolidation (12 documents), this page and its registry link. Never stage `.codex/` or `plan/` (old untracked content).

## In flight

| Item | State | Next step |
| --- | --- | --- |
| Outbound policy documents | Edited, uncommitted; `git diff --check` and relative links pass. Matches the owner's recorded answers | Commit, then set OUT's base |
| IN | `task/IN` `8151b0b` (on `3d9fef9`, base `9040181`); merges cleanly. Worker reports 261 tests (3/45/213); XML in the worktree agrees. Not reproduced, correction not re-reviewed | Independent review and offline gate |
| NETQ | `task/NETQ` `a5bc951`; static review found no significant issues. Conflicts with `main` in `net-qualification.md` | Offline rerun; packet-boundary probes; reconcile record |
| OUT | Policy approved; registry still says Blocked; no worktree or code | Freeze assignment after policy commit; choose executor |

PAIR and PAIR-R12: development-accepted, integrated at `1d7fbd3` (226 tests). R1, R2, I5 cleared for development only. Open: R3, R4, R5, final security acceptance. Route-only stays disabled. I1-I3, I6-I8 have no recorded completion; I4 is partly in IN (unaccepted), rest in PAIR-R3 and WIREUP.

## NETQ live history

The registry, `build.md` checkpoint text and `main`'s `net-qualification.md` say or imply no live resources. That is out of date:

1. Run `20261222T212953Z-810d0c3f`: two identities; failed at the final authorization assertion; cleanup recorded complete.
2. Run `authfollowup-20261222T234029Z`: corrected harness passed; cleanup recorded complete, nothing outstanding.

The inventory file now holds only run 2; run 1 was replaced and survives in `$HOME/logs/arqs-chat/NETQ/coordination.log` and the session export. The branch record still says the correction was not rerun live. The two owner-authorized packet-size probes (262,144 and 262,145 bytes) have not run.

## Open points from the IN worker (for review and owner)

- Packet endpoints are not compared with the contact route, but the technical specification requires route binding verification after authentication. Treat as a possible IN defect.
- Unauthorized messages left on the server could fill each poll batch and starve other contacts.
- A pairing-deferred message is ACKed, then lost if the contact is not published within 24 hours.
- OUT must match: receipt intent `recipientIdentityId` is the peer receiving the receipt; outgoing rows store recipient = peer, sender = local identity.
- A revision-0 profile name cannot replace a different pairing-derived name.
- WIREUP must call `reprocessDeferred()` at startup and after contact publication.

## Other discrepancies

- `PAIR_CLAUDE_HANDOFF.md` and `resource-allocation.md` still show OUT blocked on policy; the handoff also shows IN as awaiting paid approval.
- R3 depends on WIREUP contact publication, and R4/R5 depend on R3, so all three release blockers sit behind the last package (UI and INT first).
- The retry budget was consolidated as five retries per packet attempt, so one message can reach 18 automatic submissions (initial plus two post-expiry attempts, six each). Owner approved the numbers; the per-attempt reading was the coordinator's.
- `.codex/` notes and `/home/obtuse` paths in older task text are historical.

## Evidence

- Session export `/tmp/arqs-copilot-session.md` (not durable). Checkpoints: `~/.copilot/session-state/c8471b55-06e4-492b-b917-3faa841dc65c/checkpoints/`.
- Logs: `$HOME/logs/arqs-chat/{IN,NETQ,PAIR-R12}/`.
- Toolchain: JDK `~/.local/share/arqs-chat/jdk-21`, SDK `~/Android/Sdk`, Maven `.arqs-maven` in the main checkout; `--max-workers=1`, one Gradle run at a time.
