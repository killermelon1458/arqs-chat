# PAIR-R4 · Quarantine permanently unreadable sessions

**Prerequisite** · PAIR-R12 integrated and PAIR-R3 accepted. The R3 dependency is only to avoid two packages editing session recovery at once; R4 needs nothing from UI, INT or WIREUP.

**Ownership** · PAIR session store/recovery and tests in `android-runtime/src/{main,test}/kotlin/us/voidpoint/arqs/chat/runtime/{pairing,security}/**`. Shared schema/interface changes require coordinator approval.

**Scope** · Resolve review finding R4 as a bounded persistence/recovery correction. Distinguish temporarily unavailable key/protector/storage from permanently corrupt or undecodable session rows. A permanent unreadable row must not indefinitely make unrelated relationships `Unknown`, block unrelated cleanup, or turn the entire pending scan into a false empty list. Provide explicit, user-visible quarantine while preserving relationship ownership evidence and avoiding artifact disclosure.

**Acceptance** · Test transient unwrap failure and recovery without row mutation; permanent corruption is surfaced and quarantined with an auditable reason; other sessions remain readable, pairable and cleanable; quarantined ownership claims remain contested until safely resolved; retry is idempotent and no session artifact/link code is logged or exposed. Do not silently delete rows or infer absence.

**Release gate** · Required before V1 release. Independent durability review and reproducible restart/failure tests required.

## Development acceptance (2026-12-24)

Review of `c237e68265de8c5f208409f0b38c15d7b72c0a95`: no blocking findings, by inspection. Coordinator gate passed (contract 3, core 92, runtime 293). Integrated at `ccf732ab86a1b1c8e658c2970f828d5f14a74048`.

**Open before release** · (F1) A lost Keystore key reports as temporary at the pinned E2EE, so such a row can never be quarantined; it needs a persisted confirmed-missing rule or an explicit user override. (F2) A link recorded only in a quarantined row is never revoked, and `retainedLinkIds` is not surfaced (UI, WIREUP). Also: the quarantine record is unauthenticated plaintext; if the Android protector wraps session rows, each save creates a Keystore key that nothing deletes (WIREUP).
