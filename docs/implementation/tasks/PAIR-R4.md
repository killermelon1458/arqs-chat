# PAIR-R4 · Quarantine permanently unreadable sessions

**Prerequisite** · PAIR-R12 integrated and PAIR-R3 accepted. The R3 dependency is only to avoid two packages editing session recovery at once; R4 needs nothing from UI, INT or WIREUP.

**Ownership** · PAIR session store/recovery and tests in `android-runtime/src/{main,test}/kotlin/us/voidpoint/arqs/chat/runtime/{pairing,security}/**`. Shared schema/interface changes require coordinator approval.

**Scope** · Resolve review finding R4 as a bounded persistence/recovery correction. Distinguish temporarily unavailable key/protector/storage from permanently corrupt or undecodable session rows. A permanent unreadable row must not indefinitely make unrelated relationships `Unknown`, block unrelated cleanup, or turn the entire pending scan into a false empty list. Provide explicit, user-visible quarantine while preserving relationship ownership evidence and avoiding artifact disclosure.

**Acceptance** · Test transient unwrap failure and recovery without row mutation; permanent corruption is surfaced and quarantined with an auditable reason; other sessions remain readable, pairable and cleanable; quarantined ownership claims remain contested until safely resolved; retry is idempotent and no session artifact/link code is logged or exposed. Do not silently delete rows or infer absence.

**Release gate** · Required before V1 release. Independent durability review and reproducible restart/failure tests required.
