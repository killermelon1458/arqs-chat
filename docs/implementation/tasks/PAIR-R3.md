# PAIR-R3 · Recover ownerless and unpublished trust

**Prerequisite** · PAIR-R12 and PAIR development integration; coordinate with WIREUP contact publication and IN inbound gating.

**Ownership** · PAIR-owned pairing/security runtime and tests for recovery/ownership; WIREUP owns application contact/conversation publication, and IN owns inbound contact authorization. Shared schema or contract changes require coordinator approval.

**Scope** · Resolve review finding R3. Recover paired-but-unpublished identity sessions so publication can complete after process death. Expose a safe, explicit user-approved way to resolve ownerless/ambiguous trust by authorized replacement or revocation; never infer that PAIR owns an unclaimed relationship and never revoke ambiguous trust automatically. Preserve history attribution and exact identity binding.

**Acceptance** · Simulate a crash after E2EE pairing commits but before contact publication; restart and recover the same identity/session, publish exactly one contact/conversation, and avoid silently replacing trust. Exercise ownerless trust, explicit replacement/revocation choices, cancellation, restart and unavailable protected keys. Inbound messages are accepted only for a published, unblocked contact. Publication must happen before route retry.

**Validation** · Focused PAIR recovery and WIREUP/IN integration tests plus the full offline gate for the integrated base. Record exact commands, results, ownership and any quarantine/recovery limits. Independent durability review required.
