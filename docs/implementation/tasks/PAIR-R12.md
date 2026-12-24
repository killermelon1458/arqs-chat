# PAIR-R12 · Preserve trust on discard and reject blocked contacts

**Prerequisite** · PAIR development submission `865572aa604af35ba65fc41a791228e71d62c054`; owner authorizes this bounded correction before integration.

**Ownership** · PAIR-owned `android-runtime/src/{main,test}/kotlin/us/voidpoint/arqs/chat/runtime/{pairing,security}/**`. Shared contract and DAO changes are coordinator-owned. Do not modify task/PAIR-instant or task/PAIR worktrees.

**Scope** · Correct review findings R1 and R2 together. Discarding an old identity-only or route-pending session must not revoke trust/route still referenced by a published contact. A stale/cancelled approval record must not later infer ownership of a relationship another session created. Preserve relationship claims through cancellation and include all relevant approval records in contested-ownership checks. Enforce blocked-contact restrictions inside PAIR import/approval rather than relying on callers.

**Acceptance** · Add regressions for R1's published contact and route-pending contact; reproduce R2's approval-intent crash, second-session pairing/publication, then both discards and prove the relationship remains active. Add a blocked-contact test proving import/approval cannot establish or restore trust. Keep explicit approval, user-selected trust methods, replacement authorization, exact wrapper/E2EE binding and route-only fail-closed behavior unchanged. Do not revoke ambiguous or borrowed trust.

**Validation** · Run focused pairing cleanup, coordinator, trust and route-only tests first. The coordinator runs the complete offline contract/core/runtime suite and debug APK build after integration. Record exact commands, test counts, XML results and commit. Obtain targeted independent review of R1/R2/I5 before integration.
