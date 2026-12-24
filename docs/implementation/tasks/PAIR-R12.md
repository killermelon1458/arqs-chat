# PAIR-R12 · Preserve trust on discard and reject blocked contacts

**Prerequisite** · PAIR development submission `865572aa604af35ba65fc41a791228e71d62c054`; owner authorizes this bounded correction before integration.

**Ownership** · PAIR-owned `android-runtime/src/{main,test}/kotlin/us/voidpoint/arqs/chat/runtime/{pairing,security}/**`. Shared contract and DAO changes are coordinator-owned. Do not modify task/PAIR-instant or task/PAIR worktrees.

**Scope** · Correct review findings R1 and R2 together. Discarding an old identity-only or route-pending session must not revoke trust/route still referenced by a published contact. A stale/cancelled approval record must not later infer ownership of a relationship another session created. Preserve relationship claims through cancellation and include all relevant approval records in contested-ownership checks. Enforce blocked-contact restrictions inside PAIR import/approval rather than relying on callers.

**Acceptance** · Add regressions for R1's published contact and route-pending contact; reproduce R2's approval-intent crash, second-session pairing/publication, then both discards and prove the relationship remains active. Add a blocked-contact test proving import/approval cannot establish or restore trust. Keep explicit approval, user-selected trust methods, replacement authorization, exact wrapper/E2EE binding and route-only fail-closed behavior unchanged. Do not revoke ambiguous or borrowed trust.

**Validation** · Run focused pairing cleanup, coordinator, trust and route-only tests first. The coordinator runs the complete offline contract/core/runtime suite and debug APK build after integration. Record exact commands, test counts, XML results and commit. Obtain targeted independent review of R1/R2/I5 before integration.

## Coordinator validation record

- **Correction commit:** `ffe2a0b823350199be647cbbcc392bbf739445bd`, based on `865572aa604af35ba65fc41a791228e71d62c054`.
- **Targeted independent review:** no significant issues found in R1/R2/I5 changes.
- **PAIR tests:** all pairing package suites passed, 136 tests, zero failures/errors/skips. Command: `./gradlew --offline --no-daemon --max-workers=1 -ParqsMaven="$CHAT_MAVEN" :android-runtime:testDebugUnitTest --tests 'us.voidpoint.arqs.chat.runtime.pairing.*'`.
- **Integrated candidate:** full contract/core/runtime and debug APK gate passed: 3 contract, 34 core, 189 runtime (226 total), zero failures/errors/skips; APK 4,577,231 bytes. Command: `./gradlew --offline --no-daemon --max-workers=1 -ParqsMaven="$CHAT_MAVEN" --rerun-tasks :contract:test :core:test :android-runtime:testDebugUnitTest :app:assembleDebug`.
- **Persistent logs:** `$HOME/logs/arqs-chat/PAIR-R12/focused-002.log` and `integrated-full-001.log`; both are outside Git.
- **Integrated revision:** `1d7fbd3574375613e43f222e63c3f8dd5f819cd6`; the coordinator fast-forwarded the validated candidate to local `main`.
- **Current boundary:** route-only remains disabled. Final security/durability acceptance is outstanding; R3-R5 remain tracked release blockers.
