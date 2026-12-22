# Implementation task registry

This registry controls readiness and records progress. A prerequisite counts only after review, reproducible validation and integration onto the approved local baseline. The coordinator updates rows using the accepted commit, claims and delivery evidence. Allowed states are Planned, Blocked, Ready, In progress, Review and Accepted.

Foundation revision: **`900bc09625bc4b417bac9647cc0662ddfe9d08d4`**. Ready rows start from the published task-prompt revision, which contains this foundation and the task registry. For an authorized task without a preset prompt, the coordinator records the current approved main revision at claim. For later rows, the coordinator records a base containing all accepted prerequisites before marking Ready.

| ID | Direct prerequisites | Status / blocker | Implementation and review |
| --- | --- | --- | --- |
| [FND](FND.md) | Owner Gate B authorization | Accepted foundation | Coordinator |
| [WIRE](WIRE.md) | FND | Ready · foundation revision above | Free/local worker; protocol review |
| [NET](NET.md) | FND | Ready · foundation revision above | Free/local worker; independent transport review |
| [DB](DB.md) | FND | Blocked · Room compiler/DAO fixture lane still needs verified commands | Persistence worker; independent durability review |
| [NETQ](NETQ.md) | NET | Blocked · NET and authorized disposable server | Transport worker; independent transport review |
| [PAIR](PAIR.md) | DB, NET | Blocked · prerequisites and route-only design review | Security integration worker; independent capable review |
| [IN](IN.md) | WIRE, DB, NET, PAIR | Blocked · prerequisites and transaction proof | Durability worker; independent capable review |
| [OUT](OUT.md) | WIRE, DB, NET, PAIR | Blocked · prerequisites and bounded retry policy | Engine worker; independent capable review |
| [LIFE](LIFE.md) | PAIR, IN, OUT | Blocked · prerequisites | Engine worker; independent capable review |
| [RT](RT.md) | LIFE | Blocked · prerequisites | Android worker; Android privacy review |
| [INT](INT.md) | RT, NETQ | Blocked · prerequisites plus device authorization | Coordinator; independent security and device review |
| [UI](UI.md) | FND | Blocked · owner UI activation and Compose build pins | Claude; UI and accessibility review |
| [WIREUP](WIREUP.md) | UI, INT | Blocked · prerequisites | Coordinator; independent app and security review |

## Claim and execute

Follow [AGENTS.md](../../../AGENTS.md). WIRE and NET can run concurrently because their file ownership is disjoint. Run from the main project directory with `TASK` set to the authorized task ID and `BASE` set to that row's immutable execution base.

```bash
git worktree add -b "task/${TASK}" "../arqs-chat-${TASK}" "$BASE"
git -C "../arqs-chat-${TASK}" status --short --branch
```

Leave an existing branch/worktree with its current owner. Record claims and evidence here on the coordinating branch using task ID, worker, base, head, validation result and accepted integration commit. No task claims yet. WIRE and NET consume the frozen core ports and may proceed without tests on a live ARQS server. UI may start against the accepted fake before headless integration finishes after its own blockers clear.
