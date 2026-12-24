# Implementation task registry

Incoming coordinators: read the [coordination state](../COORDINATION_STATE.md) for in-flight work and known discrepancies.

This registry controls readiness and records progress. A prerequisite counts only after review, reproducible validation and integration onto the approved local baseline. The coordinator updates rows using the accepted commit, claims and delivery evidence. Allowed states are Planned, Blocked, Ready, In progress, Review and Accepted. Current executor choices and escalation recommendations are in the [resource allocation assessment](../resource-allocation.md); recommendations do not authorize paid work.

Accepted foundation (FND) revision: **`9e808f70a8b8e04e6f1965050ae34e4bf7187a79`**. WIRE and NET submissions started from **`382b0e300cb7db64cbbb9013bf1bfa5f7cd7b881`**, which contains FND and both task documents. The correction bases are the submitted branch heads recorded below. Before marking another row Ready, record the exact execution base and verify that each accepted prerequisite is an ancestor.

| ID | Direct prerequisites | Status / blocker | Implementation and review |
| --- | --- | --- | --- |
| [FND](FND.md) | Owner Gate B authorization | Accepted · revision above | Coordinator |
| [WIRE](WIRE.md) | FND | Accepted · `b5d2cd4298e44a05c29cd2bd287660966e5ecdf2` | Free/local worker; protocol review |
| [NET](NET.md) | FND | Accepted · `793acd634a0026cb9a7ec28f01a5943ab84fdd68` | Free/local worker; independent transport review |
| [DB](DB.md) | FND | Accepted · `5e49b1e4908df9126f7a2e4f67ceb6380b3aebff` | Persistence worker; independent durability review |
| [NETQ](NETQ.md) | NET | Accepted (measurements) · `01e6604c217579bc4abb86f0b02635990656f958`, integrated at `38f7f7f1d62b8637a9a06e65a68e14fcd2422f8f` | Independent sign-off; live run and offline gate (3 contract, 94 core, 336 runtime, 1 live test skipped) |
| [PAIR](PAIR.md) | DB, NET | Accepted (development) · integrated revision `1d7fbd3574375613e43f222e63c3f8dd5f819cd6` | Owner-authorized development acceptance, R1/R2/I5 corrections, shared seams and offline gate are integrated; final security acceptance and R3-R5 remain release gates. See the [complete review](../PAIR_INDEPENDENT_REVIEW_865572.md) and [release blockers](../PAIR_RELEASE_BLOCKERS.md) |
| [PAIR-R12](PAIR-R12.md) | PAIR development submission | Accepted · correction `ffe2a0b823350199be647cbbcc392bbf739445bd`, integrated at `1d7fbd3574375613e43f222e63c3f8dd5f819cd6` | R1/R2 corrected with regressions; blocked-contact enforcement and targeted review completed |
| [PAIR-R3](PAIR-R3.md) | PAIR-R12 | Accepted (development) · `ad0757c66584938d5ab1d4e893ec456d2e7fb991`, integrated at `651d02d7064786256e61a2ffbdb5932552da31ca` | Independent review; coordinator gate (3 contract, 92 core, 283 runtime) |
| [PAIR-R4](PAIR-R4.md) | PAIR-R12, PAIR-R3 | Accepted (development) · `c237e68265de8c5f208409f0b38c15d7b72c0a95`, integrated at `ccf732ab86a1b1c8e658c2970f828d5f14a74048` | Independent review; coordinator gate (3 contract, 92 core, 293 runtime); release clearance waits on the lost-key case |
| [PAIR-R5](PAIR-R5.md) | PAIR-R12, PAIR-R3 | Planned · mandatory V1 release gate; wire-shape design may start now | Claude worker; separate security review; keep route-only disabled until qualification |
| [IN](IN.md) | WIRE, DB, NET, PAIR | Accepted (development) · `432aa753b9d2a1cab0ab7a138adee8a1210cc586`, integrated at `012e6017e8a8f9f41572e7760f5033a77c4cc45f` | Independent review and coordinator gate passed (3 contract, 49 core, 229 runtime); release blockers IN-R1 and IN-R2 remain |
| [OUT](OUT.md) | WIRE, DB, NET, PAIR | Accepted (development) · `a6c0da22e327971415c7a41edb6dd238e674b47f`, integrated at `fa79a12a59663e368a1ef88cb6693486f9510b51` | Independent review; coordinator gate on the merged tree (3 contract, 86 core, 238 runtime) |
| [LIFE](LIFE.md) | PAIR, IN, OUT | Accepted (development) · `c008d2479b71679efde6f7003f383d167dcc6dd6`, integrated at `ad71b72b8177d56882be7d1f864bccd2d0be4eff` | Independent review; coordinator gate (3 contract, 92 core, 259 runtime); conditions LIFE-R1 to R3 open |
| [RT](RT.md) | LIFE | Accepted (development) · `0745271f02c05301a342911e5c9caf27a71d4541`, integrated at `cd237c048987cef4ba56fd00953eb7af5ea35fdd` | Independent review; coordinator gate on the merged tree (3 contract, 94 core, 323 runtime); no device case run |
| [INT](INT.md) | RT, NETQ | Blocked · device authorization | Coordinator; independent security and device review |
| [UI](UI.md) | FND | Blocked · owner UI activation and Compose build pins | Claude; UI and accessibility review |
| [WIREUP](WIREUP.md) | UI, INT | Blocked · prerequisites | Coordinator; independent app and security review |

## Coordinator worktree workflow

Follow [AGENTS.md](../../../AGENTS.md). The coordinator verifies readiness and creates the worktree before assigning the worker. Set `TASK` to the task ID and `BASE` to its verified execution base.

```bash
git worktree add -b "task/${TASK}" "$HOME/git-worktrees/arqs-chat-${TASK}" "$BASE"
git -C "$HOME/git-worktrees/arqs-chat-${TASK}" status --short --branch
```

Preserve worker worktrees and branches while under review. After acceptance, verify that the worker checkout is clean, the branch tip is preserved in local integration and the combined suite passes. Check for untracked or ignored user artifacts before removing the worktree. Use ordinary `git worktree remove` after these checks.

Record the worker, base, submitted head, actual validation and accepted integration revision here. WIRE and NET corrections can proceed concurrently. Downstream prerequisites remain unsatisfied during review.

## WIRE and NET submission review

Both submitted branch tips descend directly from the recorded base and change only their assigned paths. Independent combined validation of the unmodified submissions passed 23 WIRE, 11 NET and 3 contract tests and assembled the Android APK in a disposable review checkout. Five additional targeted tests failed. WIRE accepted malformed reply UUID and empty outbound text and rejected a legal numeric extension. NET exposed a synthetic credential in config diagnostics and returned a whole-poll failure for a supported delivery with a structured extension header. Comparing NET's explicit ACK test against the pinned client's default and the carrier mapping revealed the incorrect `handled` ACK. See the correction scopes in the task pages before resuming either branch.


## DB handoff

DB execution base is `1f125110e6d079cce488f6553d80f6f96d04364e`. The coordinator prepared branch `task/DB` at the standard location. KSP 2.3.15 and Room 2.7.2 generated the test DAO, and API 26 Robolectric passed the rollback smoke test. The locked clean library build passed the 3 contract tests, the Room smoke test and APK assembly. The scaffold-only profile also assembled. No SDK or toolchain was installed. DB can proceed concurrently with both corrections.


## Second submission review

The combined clean offline check of the three submitted revisions passed 76 tests and APK assembly. WIRE still needed numeric extension parsing and thread-safe charset conversion. NET and DB follow-ups are scoped in their task pages. DB's lockfile adds KSP configuration coverage without changing module coordinates. Independent offline lock regeneration produced the same file, so the coordinator approved that generated delta for DB integration. Three further regression checks failed: malformed enrollment URI handling, quarantine byte accounting, and retention of terminal custody markers. Worker test counts establish the baseline only. Prioritize the remaining regressions before accepting revisions.


WIRE was integrated after the coordinator completed the partial Kilo patch and verified numeric extension parsing, effective nesting bounds and concurrent charset conversion. Combined validation on the integrated revision passed 34 codec tests, 3 contract tests, the API 26 Room fixture and APK assembly. The WIRE worktree was clean and removed after verifying the accepted branch and files are preserved on main.

Direct Auto Free qualification completed on the narrow NET malformed-URI correction at `4481d14`. The non-interactive command exited 0 under the existing permission configuration. The earlier WIRE attempt timed out with a partial edit; the qualification did not establish reliable completion of larger tasks.

The larger NET attempt exited on an existing external-directory permission denial. The self-contained retry and the DB quarantine pilot timed out without tracked changes. The coordinator completed the remaining known defects directly and independently validated both packages.


## NET and DB acceptance

NET correction tip `f0c25e3` enforces HTTPS, local endpoint binding, uniform ACK and typed uncertainty, including malformed success responses and cancelled polls. DB correction tip `af44b65` closes identity-scope, custody and late-result gaps. The KSP lock change is the previously reproduced generated delta. Clean integrated validation passed 86 tests and assembled the API 26 APK. Removed worktrees after confirming clean status and preserved commits.

Earlier Auto Free exit 124 came from the coordinator's GNU `timeout` wrappers (WIRE 480 s, DB 360 s, NET retry 300 s). The 360 s NET attempt exited 1 before its deadline because non-interactive Kilo rejected `external_directory (/home/obtuse/git/arqs-chat/*)` when the worker entered the main checkout. Existing narrow Maven and documentation permissions remain. Use self-contained prompts and pass Maven only to Gradle. PAIR became the only ready implementation package. NETQ still requires live-qualification authorization.


## PAIR checkpoint

Owner decision 2026-12-22: authorize a coordinator-owned Room session table for durable PAIR recovery. Commit `8a99a781979f7bf68f108859803a461bec0b885e` adds `pairing_session(id, protectedPayload BLOB)` to the unreleased schema v1 and exposes `ChatStore.pairingSessionDao()`. PAIR must store only `KeyProtector`-protected payloads with session-ID-bound associated data; no plaintext artifacts or link codes. Coordinator validation passed the two named storage tests, three schema tests, API 26 Robolectric, and APK assembly offline. Kilo's first extended PAIR run stopped at model length with four uncommitted files and no tests or commit; that work is preserved and the same session resumed against the approved Room seam. Keep PAIR in progress pending complete validation and independent review.

Kilo Auto Free ran directly in `/home/obtuse/git-worktrees/arqs-chat-PAIR` from `c39db79` with a 720 s wrapper. Exit 0 left only two uncommitted adapter files and no tests. The coordinator fixed compilation and required explicit initialization and context-checked loads in `33968b1`. A single-fixture follow-up under a 420 s wrapper exited 0 and committed the API 26 adapter fixture at `129855a`. The coordinator reproduced the one passing fixture test from a forced offline rerun. Both runs used existing permissions. Preserve the unmerged worktree. This history describes the draft now checkpointed below; current ownership and remaining acceptance gates are recorded in the following assignment entry.

Owner selected an interactive GPT-6.2 Sol Instant workflow on 2026-12-23. The preserved implementation and tests are committed as unfinished checkpoint `2c2ee43664ff3ab34a5c2b8ad39babbc1fb26199`; audit documentation is available in follow-up commit `eba34043b8a02ee88e1857104b02c177f9941630`. `task/PAIR` remains at that follow-up commit; `task/PAIR-instant` advanced to `a8d22faaa5eaf767cd5a06c33709a4ecae37d15a` for qualification. The Instant worktree is `/home/malachi/git-worktrees/arqs-chat-PAIR-instant`. The checkpoint remains unfinished and unaccepted.

## PAIR Steps 1–2 qualification

On 2026-12-24, the coordinator fast-forwarded only the Instant worktree to `a8d22faaa5eaf767cd5a06c33709a4ecae37d15a` (six implementation commits after plan commit `24804fc20f07bab08ed112eb9dd171871b313634`). No implementation changes were made during qualification. The checksum-verified offline Maven input passed; focused runtime tests passed 37 `PairingCoordinatorTest` and 34 `PairingArtifactTest` cases. The full command `./gradlew --offline --no-daemon --max-workers=1 -ParqsMaven="$CHAT_MAVEN" :contract:test :core:test :android-runtime:testDebugUnitTest :app:assembleDebug` passed 3 contract, 34 core and 123 runtime tests (160 total; zero failures/errors/skips) and assembled `app-debug-unsigned.apk` (4,534,875 bytes). The focused command was `./gradlew --offline --no-daemon --max-workers=1 -ParqsMaven="$CHAT_MAVEN" :android-runtime:testDebugUnitTest --tests '*PairingCoordinatorTest' --tests '*PairingArtifactTest'`. Logs are outside Git at `$HOME/logs/arqs-chat/PAIR-instant/qualification-a8d22fa-focused.log` and `$HOME/logs/arqs-chat/PAIR-instant/qualification-a8d22fa-full.log`.

Independent review: Step 1 is independently ready for acceptance as a safety-containment slice: route-only approval with a matching fingerprint is directly tested to remain `Review`/`Pending`, local route rows do not promote, borrowed repair trust survives discard, and newly owned trust is revoked. The ownership value uses the existing protected payload with unchanged AAD/schema; absent legacy values safely map to `Unknown`. There is no explicit legacy-payload fixture, but no compatibility break was found. Step 2 adds pre-tree structural/depth/work checks, escaped duplicate-key detection, strict UTF-8, canonical unpadded Base64URL and JSON primitive-type validation. It is not ready for acceptance against the pairing specification: the codec accepts arbitrary fingerprint strings, while the specification requires a full 32-byte fingerprint; existing round-trip fixtures use only 16 bytes. Coordinator import currently rejects mismatches against the E2EE fingerprint, so this is a codec/spec gap rather than a demonstrated trust bypass. Step 2 remains unaccepted pending correction and independent capable review.

The Step 2 finding above applied to the `a8d22f...` revision and was superseded by the fingerprint-correction qualification below.

Previously documented work remains deferred: exact wrapper re-binding (Step 3), typed protected-session failures (Step 4), retry after paired/partial outcomes and replacement reconciliation (Steps 5–6), transport-backed link orchestration and generations (Steps 7–9), authenticated route-only repair and cleanup (Steps 10–11). No failures were observed in the requested test runs.

## PAIR fingerprint correction qualification

On 2026-12-24, only `/home/malachi/git-worktrees/arqs-chat-PAIR-instant` was fast-forwarded to `5fd909fc793ad1b0fb540814a418886b6fc7792f`. The preserved `task/PAIR` worktree and branch remain clean at `eba34043b8a02ee88e1857104b02c177f9941630`; no implementation edits, merge or push occurred.

The correction requires any present wrapper fingerprint to be exactly 64 lowercase ASCII hexadecimal characters on both encode and decode, without normalization. This matches the pairing specification's full 32-byte fingerprint and pinned E2EE `IdentityId.toHex()` representation (`Hex.encode`, lowercase). `ChatE2ee.fingerprintHex()` and inspected peer identity callers use that representation; shortened route fixtures were updated to full 32-byte values. A nullable fingerprint remains representable for existing partial-route artifacts; route completeness and authenticated binding remain later-step requirements.

Validation on the pinned Gateway toolchain passed with no compilation failures, test failures, errors or skips: focused `PairingArtifactTest` 36/36; contract 3/3; core 34/34; runtime 125/125 (including `PairingArtifactTest` 36/36); 162 tests total. The debug APK assembled at `app/build/outputs/apk/debug/app-debug-unsigned.apk` (4,589,458 bytes). Contract/core were forced to execute after the combined command initially reported those unchanged tasks up-to-date. Logs are outside Git at `$HOME/logs/arqs-chat/PAIR-instant/qualification-5fd909f-focused.log`, `qualification-5fd909f-contract-core.log`, and `qualification-5fd909f-full.log`.

At that time, Steps 1–2 were recorded complete and PAIR remained unaccepted pending Steps 3–12 and independent capable security/durability review. That status was superseded by the owner-authorized development acceptance at `865572aa`; the current gate is recorded below. The historical handoff and deferred findings remain in [PAIR_CLAUDE_HANDOFF.md](../PAIR_CLAUDE_HANDOFF.md).

## PAIR independent review and development acceptance

The owner authorized development acceptance for `task/PAIR-instant` at `865572aa604af35ba65fc41a791228e71d62c054`, based on Claude's independent review and independently reproduced offline validation: contract 3, core 34, runtime 186 (223 total), no failures/errors/skips, debug APK 4,575,559 bytes. The full review, including R1–R5, I1–I8 and acceptable V1 constraints, is recorded in [PAIR_INDEPENDENT_REVIEW_865572.md](../PAIR_INDEPENDENT_REVIEW_865572.md).

Development acceptance permits downstream planning but is not final security acceptance and does not itself unblock prerequisites. Integrate the submission only after the R1/R2 correction, blocked-contact enforcement, approved shared contract/DAO seams, documentation reconciliation and complete offline gate pass. The current explicit release blockers are in [PAIR_RELEASE_BLOCKERS.md](../PAIR_RELEASE_BLOCKERS.md); task requirements and assignments are in [PAIR_INTEGRATION_ASSIGNMENTS.md](../PAIR_INTEGRATION_ASSIGNMENTS.md).

## NETQ checkpoint

Owner authorization on 2026-12-22 covers routine, bounded NETQ qualification against `https://arqs.voidpoint.us`; no separate service is to be provisioned. The standing scope and cleanup rules are in `docs/implementation/build.md`. The pinned client's supported identity deletion reports endpoints, links, routes, link codes, packets and deliveries deleted; live runs must reconcile those counts against the private inventory at `$HOME/logs/arqs-chat/NETQ/cleanup-inventory.json`. That inventory exists with directory mode `0700` and file mode `0600`; no live resources have been created. A read-only health request returned `status=ok`; no server version was provided. NETQ runs in `/home/malachi/git-worktrees/arqs-chat-NETQ` from `8234436b1abc4d3685ca4ae340d27b34d2712d13`. Kilo implements gated qualification only; the coordinator owns live enrollment, inventory updates, cleanup and evidence. Keep NETQ in progress until independent review, reproducible tests and verified cleanup.
