# Development resource allocation

**Purpose:** Select the least costly reliable way to deliver each authorized task. This is a recommendation, not paid-agent authorization.

Compare implementation complexity, security and durability sensitivity, availability of pinned references, dependency knowledge, likely review/rework, prior worker performance, and downstream blocking. Include the cost of review and correction, not just the first implementation. Do not require an unsuccessful free-agent trial when the evidence already supports escalation.

## Current task allocation

Snapshot: 2026-12-24, after PAIR-R12 integration. The [task registry](tasks/README.md) remains authoritative for readiness and progress.

| Task | Current state | Recommended resource | Rationale and gate |
|---|---|---|---|
| FND | Accepted | None | Foundation interfaces and build pins are accepted; no current implementation work. |
| WIRE | Accepted | None | Accepted after protocol corrections and combined validation. |
| NET | Accepted | None | Accepted after transport/security corrections and combined validation. |
| DB | Accepted | None | Accepted after durability corrections and Room fixture validation. |
| NETQ | Review · independent code review found no significant issues; coordinator offline rerun and live probes pending | No additional implementation worker; coordinator validation after IN's serialized Gradle gate | The review could not run tests in its environment, but Gateway's pinned JDK provides `javac 21.0.9`. Use the no-cost code-review result, then coordinator validation and existing cleanup policy; no paid reviewer or new server resources are needed at this point. |
| PAIR | Development accepted and integrated at `1d7fbd3574375613e43f222e63c3f8dd5f819cd6` | No immediate implementation worker; direct coordinator correction completed | R1/R2 regressions and I5 blocked-contact enforcement passed targeted review and the 226-test integrated offline gate. R3-R5 remain release blockers; final security acceptance is outstanding. |
| IN | In progress · `task/IN`, base `90401819fb211beb5632a482960c1dec2c7f376b` | Fresh Claude implementation session; coordinator review and independent durability review after completion | Transaction/ACK ordering, crash recovery, deduplication and bounded custody are high-consequence durability work. The self-contained assignment is in `tasks/IN.md`; logs are protected under `$HOME/logs/arqs-chat/IN/`; keep validation serialized. |
| OUT | Blocked on bounded retry/TTL policy | Direct coordinator for the policy decision; Claude/Codex for the full durable workflow | Immutable bytes/UUID retries, late receipts and history retention create substantial state-space. Freeze numeric limits and acceptance before implementation allocation; independent capable review remains mandatory. |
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
- IN is the first downstream implementation package now Ready; its prerequisites WIRE, NET, DB and integrated PAIR are verified ancestors of the recorded base. The owner authorized a fresh Claude implementation session. OUT remains blocked by the unfrozen retry/TTL policy. PAIR-R3/R4/R5 remain constrained by their registered release prerequisites and ownership boundaries.

## Escalation controls

1. Keep paid work at recommendation/handoff stage until the owner explicitly approves the agent and cost.
2. Before an approved external assignment, provide its relevant task-page and canonical-spec sections, exact base/head and existing worktree state, pinned API references, current defects, negative cases, exact offline validation and independent-review requirements.
3. Keep the assigned worktree and dependency repositories isolated/read-only as required. Never overwrite staged or unstaged work while transferring ownership.
4. Preserve task status and prerequisites until review, reproducible validation and integration are recorded. An agent's completion report is not acceptance.

## Temporary authorization (2026-12-24)

Until the promotional Claude usage reset (date not stated by the owner), the coordinator may start Claude implementation and review workers from included usage without per-worker approval. No additional billing is authorized. Validation, independent security review and worktree isolation are unchanged; at most two implementation workers run at once, and Gradle runs are serialized with `flock $HOME/.gradle/arqs-chat.lock`. This section supersedes the per-run approval rule and the OUT and IN rows above until the reset.
