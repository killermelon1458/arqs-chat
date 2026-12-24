# Development resource allocation

**Purpose:** Select the least costly reliable way to deliver each authorized task. This is a recommendation, not paid-agent authorization.

Compare implementation complexity, security and durability sensitivity, availability of pinned references, dependency knowledge, likely review/rework, prior worker performance, and downstream blocking. Include the cost of review and correction, not just the first implementation. Do not require an unsuccessful free-agent trial when the evidence already supports escalation.

## Current task allocation

Snapshot: 2026-12-24. The [task registry](tasks/README.md) remains authoritative for readiness and progress.

| Task | Current state | Recommended resource | Rationale and gate |
|---|---|---|---|
| FND | Accepted | None | Foundation interfaces and build pins are accepted; no current implementation work. |
| WIRE | Accepted | None | Accepted after protocol corrections and combined validation. |
| NET | Accepted | None | Accepted after transport/security corrections and combined validation. |
| DB | Accepted | None | Accepted after durability corrections and Room fixture validation. |
| NETQ | Review | Independent transport reviewer; no implementation worker | The coordinator's bounded harness is committed and offline-validated. The live server and protected cleanup inventory are involved, so do not substitute self-review or run the live gate before independent sign-off. If no qualified no-cost reviewer is available, recommend an owner-approved Claude/Codex review; do not incur its cost without approval. |
| PAIR | Development accepted by owner at `865572aa604af35ba65fc41a791228e71d62c054`; immediate corrections/integration pending | Coordinator direct implementation in isolated `task/PAIR-R12`; prior Claude sessions are complete, and no new paid use is authorized | The complete independent review and 223-test evidence are recorded. R1/R2 are corrected together with regressions, blocked-contact policy is enforced inside PAIR, and targeted independent review passed. The full integrated offline gate remains pending. R3–R5 remain separate recovery, durability and release tasks; final security acceptance is outstanding. |
| IN | Blocked on PAIR and transaction proof | Claude/Codex after prerequisites | Shared transaction/ACK ordering, crash recovery, deduplication and custody are high-consequence durability work. Freeze the exact contract first; independent durability review remains mandatory. |
| OUT | Blocked on PAIR and bounded retry policy | Direct Copilot for a narrow policy decision; Claude/Codex for the full durable workflow | Immutable bytes/UUID retries, late receipts and history retention create substantial state-space. Do not delegate an underspecified retry policy to a free worker; define limits and acceptance before choosing the implementer. |
| LIFE | Blocked on PAIR, IN and OUT | Claude/Codex after prerequisites | Cross-cutting contact, route, generation, cleanup and history behavior benefits from a capable state-machine implementer and independent review. |
| RT | Blocked on LIFE and Android/privacy gates | Android-capable Claude/Codex after prerequisites | Process lifecycle, background scheduling, backup/notification privacy and device behavior need focused Android expertise and a separate privacy reviewer. |
| INT | Blocked on RT, NETQ and device authorization | Direct coordinator/Copilot for qualification orchestration; independent security and device reviewers | This is an evidence/qualification task, not a reason to create a parallel implementation. Live and device actions remain authorization-gated. |
| UI | Blocked on owner activation and Compose pins | Claude after explicit activation | Existing ownership is already Claude; UI/accessibility is a distinct lane. No production UI work until the registry gate is cleared. |
| WIREUP | Blocked on UI and INT | Direct coordinator/Copilot; independent app/security review | Production composition must prove real dependencies and absence of fakes. The coordinator owns integration; escalate only if the scope expands beyond bounded wiring. |

### Availability and allocation evidence

- Two recent isolated noninteractive requests for `kilo/kilo-auto/free` failed before model execution with “Model not found” / “Kilo Gateway is unavailable for this account.” Kilo Auto Free is therefore not a usable assumption for immediate assignments; no repeated probe is required.
- Earlier Kilo PAIR work produced a large draft and passing tests, but independent review found integration, trust-preservation and route-binding defects. The later Instant implementation and Claude review sessions are complete, not active workers.
- The owner has authorized PAIR development acceptance at 865572; use the [complete report](PAIR_INDEPENDENT_REVIEW_865572.md) and [release blockers](PAIR_RELEASE_BLOCKERS.md) rather than repeating the audit. Do not incur new paid-agent charges without explicit authorization.
- The current NETQ branch is a focused, coordinator-owned test change. Its implementation is complete; independent transport review, not more implementation, is the next gate.
- As of this snapshot there is no separate backend implementation task in `Ready`: NETQ is in `Review`, PAIR is `In progress`, and downstream packages are blocked by prerequisites. Continue documentation and review preparation, but do not start blocked code to simulate parallel progress.

## Escalation controls

1. Keep paid work at recommendation/handoff stage until the owner explicitly approves the agent and cost.
2. Before an approved external assignment, provide its relevant task-page and canonical-spec sections, exact base/head and existing worktree state, pinned API references, current defects, negative cases, exact offline validation and independent-review requirements.
3. Keep the assigned worktree and dependency repositories isolated/read-only as required. Never overwrite staged or unstaged work while transferring ownership.
4. Preserve task status and prerequisites until review, reproducible validation and integration are recorded. An agent's completion report is not acceptance.
