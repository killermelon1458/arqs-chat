# PAIR-R3 · Recover ownerless and unpublished trust

**Prerequisite** · PAIR-R12 and PAIR development integration (both accepted). Contact publication is part of this package, not a prerequisite from WIREUP.

**Ownership** · `android-runtime/src/{main,test}/kotlin/us/voidpoint/arqs/chat/runtime/{pairing,security,contacts}/**`, including a headless contact/conversation publication service (I1, the runtime part of I4). WIREUP only invokes it, and also calls IN's `reprocessDeferred()` after publication. IN owns inbound authorization. Use existing DAOs; OUT holds `runtime/storage/` edits, so report any storage, schema or contract need.

**Scope** · Resolve review finding R3. Recover paired-but-unpublished identity sessions so publication can complete after process death. Expose a safe, explicit user-approved way to resolve ownerless/ambiguous trust by authorized replacement or revocation; never infer that PAIR owns an unclaimed relationship and never revoke ambiguous trust automatically. Preserve history attribution and exact identity binding.

**Acceptance** · Simulate a crash after E2EE pairing commits but before contact publication; restart and recover the same identity/session, publish exactly one contact/conversation, and avoid silently replacing trust. Exercise ownerless trust, explicit replacement/revocation choices, cancellation, restart and unavailable protected keys. Inbound messages are accepted only for a published, unblocked contact. Publication must happen before route retry.

**Validation** · Focused PAIR recovery and publication tests (the IN gating integration test follows IN acceptance) plus the full offline gate for the integrated base. Record exact commands, results, ownership and any quarantine/recovery limits. Independent durability review required.

## Independent review of `0116522` (2026-12-24): correction required

The coordinator's gate passed on the merge with `main` (contract 3, core 92, runtime 275), but acceptance waits on:

- **Blocking** · A disconnected contact can regain a route through re-verification of a route that had no row (LIFE-R3).
- **IN interaction** · After continuity or same-identity re-pair retires a route, IN permanently rejects the peer until the new route is promoted.

Both are in correction. **Owner decision:** publication now precedes route retry, so `discardPending` is refused after any route attempt, while the pairing specification and product requirements offer discarding after route failure. Amend the specification or add a safe un-publish.

**Follow-ups** · Rebind retires a route without scheduling link cleanup; a kept same-endpoint route is usable before the new session verifies it; a removed contact with a newer unpublished approval can be republished; OUT offers retry on old-identity rows that `retry` rejects.

## Development acceptance (2026-12-24)

Re-check of `ad0757c66584938d5ab1d4e893ec456d2e7fb991` closed the findings by inspection; the coordinator gate passed (contract 3, core 92, runtime 283). Integrated at `651d02d7064786256e61a2ffbdb5932552da31ca`. The correction round was coordinator-extended into `acceptance`, `core/lifecycle` and `runtime/lifecycle`.

**Constraints for later work** · Completed `RouteSessions` rows in `cleanup_task` are now security evidence; generic cleanup must keep them. PAIR-R5 must override the disable only on explicit user action. A rowless verified route could be re-verified after switching server away and back.
