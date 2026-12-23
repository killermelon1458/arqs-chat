# Development resource allocation

**Purpose:** Select the least costly reliable way to deliver each authorized task. This is a recommendation, not paid-agent authorization.

Compare implementation complexity, security and durability sensitivity, availability of pinned references, dependency knowledge, likely review/rework, prior worker performance, and downstream blocking. Include the cost of review and correction, not just the first implementation. Do not require an unsuccessful free-agent trial when the evidence already supports escalation.

## Current task allocation

Snapshot: 2026-12-23. The [task registry](tasks/README.md) remains authoritative for readiness and progress.

| Task | Current state | Recommended resource | Rationale and gate |
|---|---|---|---|
| FND | Accepted | None | Foundation interfaces and build pins are accepted; no current implementation work. |
| WIRE | Accepted | None | Accepted after protocol corrections and combined validation. |
| NET | Accepted | None | Accepted after transport/security corrections and combined validation. |
| DB | Accepted | None | Accepted after durability corrections and Room fixture validation. |
| NETQ | Review | Independent transport reviewer; no implementation worker | The coordinator's bounded harness is committed and offline-validated. The live server and protected cleanup inventory are involved, so do not substitute self-review or run the live gate before independent sign-off. If no qualified no-cost reviewer is available, recommend an owner-approved Claude/Codex review; do not incur its cost without approval. |
| PAIR | In progress | **Claude implementation is recommended, pending owner approval** | Large, stateful E2EE trust/replacement and ARQS route work; the independent audit found multiple high/medium defects after a passing Kilo test run. A capable implementation agent plus a separate security/durability reviewer is likely to reduce expected rework. The preserved draft and a self-contained handoff are linked from the registry. Do not repeat a free-agent attempt as a prerequisite. |
| IN | Blocked on PAIR and transaction proof | Claude/Codex after prerequisites | Shared transaction/ACK ordering, crash recovery, deduplication and custody are high-consequence durability work. Freeze the exact contract first; independent durability review remains mandatory. |
| OUT | Blocked on PAIR and bounded retry policy | Direct Copilot for a narrow policy decision; Claude/Codex for the full durable workflow | Immutable bytes/UUID retries, late receipts and history retention create substantial state-space. Do not delegate an underspecified retry policy to a free worker; define limits and acceptance before choosing the implementer. |
| LIFE | Blocked on PAIR, IN and OUT | Claude/Codex after prerequisites | Cross-cutting contact, route, generation, cleanup and history behavior benefits from a capable state-machine implementer and independent review. |
| RT | Blocked on LIFE and Android/privacy gates | Android-capable Claude/Codex after prerequisites | Process lifecycle, background scheduling, backup/notification privacy and device behavior need focused Android expertise and a separate privacy reviewer. |
| INT | Blocked on RT, NETQ and device authorization | Direct coordinator/Copilot for qualification orchestration; independent security and device reviewers | This is an evidence/qualification task, not a reason to create a parallel implementation. Live and device actions remain authorization-gated. |
| UI | Blocked on owner activation and Compose pins | Claude after explicit activation | Existing ownership is already Claude; UI/accessibility is a distinct lane. No production UI work until the registry gate is cleared. |
| WIREUP | Blocked on UI and INT | Direct coordinator/Copilot; independent app/security review | Production composition must prove real dependencies and absence of fakes. The coordinator owns integration; escalate only if the scope expands beyond bounded wiring. |

### Availability and allocation evidence

- Two recent isolated noninteractive requests for `kilo/kilo-auto/free` failed before model execution with “Model not found” / “Kilo Gateway is unavailable for this account.” Kilo Auto Free is therefore not a usable assumption for immediate assignments; no repeated probe is required.
- Earlier Kilo PAIR work produced a large draft and passing tests, but independent review found several high/medium integration, trust-preservation and route-binding defects. The mismatch between test success and acceptance is a concrete reason to escalate PAIR rather than spend more free-agent iterations.
- The current NETQ branch is a focused, coordinator-owned test change. Its implementation is complete; independent transport review, not more implementation, is the next gate.
- As of this snapshot there is no separate backend implementation task in `Ready`: NETQ is in `Review`, PAIR is `In progress`, and downstream packages are blocked by prerequisites. Continue documentation and review preparation, but do not start blocked code to simulate parallel progress.

## Escalation controls

1. Keep paid work at recommendation/handoff stage until the owner explicitly approves the agent and cost.
2. Before an approved external assignment, provide its relevant task-page and canonical-spec sections, exact base/head and existing worktree state, pinned API references, current defects, negative cases, exact offline validation and independent-review requirements.
3. Keep the assigned worktree and dependency repositories isolated/read-only as required. Never overwrite staged or unstaged work while transferring ownership.
4. Preserve task status and prerequisites until review, reproducible validation and integration are recorded. An agent's completion report is not acceptance.
