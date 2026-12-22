# DB · Implement durable tables and DAOs

Use the [registry](README.md) for the execution base and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules. The Room tooling and API 26 fixture are part of the coordinator baseline. WIRE and NET are independent of this assignment.

**Ownership** · Persistence worker with independent durability review. Own `android-runtime/src/{main,test}/kotlin/us/voidpoint/arqs/chat/runtime/storage/**` and `android-runtime/schemas/**`. Leave build files, locks, fixture probe, shared contracts and upstream E2EE tables with their owners.

**Deliverables** · Use Room 2.7.2 and start at schema version 1. Implement the app-owned tables and synchronous DAOs in [Persistent conceptual model](../../technical/ARQS_Chat_V1_Technical_Specification.md#persistent-conceptual-model), including stable local IDs, identity-scoped message dedup, tombstones, durable outbox and receipt intent, replay lookup and bounded quarantine bookkeeping. Distinguish credential references from credential material. Export and commit the generated schema and document its constraints and exposed DAO transaction seam. There is no prior app schema to migrate. Keep schema validation reproducible and prohibit destructive fallback.

**Boundary** · Keep receipt and quarantine rows transaction-friendly so the IN worker can use the actual upstream E2EE transaction runner. DB alone does not execute that runner or wire any engine, network, crypto or UI behavior. Use synthetic fixtures. Escalate a required deviation from the shared transaction seam and stop before changing interfaces owned elsewhere.

**Acceptance** · API 26 JVM fixture coverage must show reopen/persistence, unique dedup across racing inserts with collision handling, rollback across multi-row app writes, tombstone preservation, monotonic evidence, stable local ordering, and quarantine capacity/expiry bookkeeping. State any limits deferred to IN or OUT and distinguish the fixture from physical-device behavior.

**Validation** · Set `ANDROID_HOME` and `CHAT_MAVEN` as in [build.md](../build.md). Verify the pinned Maven manifest, then run:

```bash
./gradlew --offline --no-daemon --max-workers=4 -ParqsMaven="$CHAT_MAVEN" :android-runtime:testDebugUnitTest :app:assembleDebug
```

Require named storage tests in the XML reports with zero failures, generated Room code and a version-1 schema export. Check that only the assigned paths changed and report the database/DAO entry points for the IN package.

## Focused follow-up at 1d3a550

Keep the Room seam, tooling and ownership above. The shared lockfile delta adds KSP configuration coverage with the same module coordinates and is held for coordinator verification. Leave it unchanged during this correction.

- Align persisted message, dedup and tombstone keys with local identity, authenticated sender and logical message ID. The current dedup marker stores local order zero and the message/tombstone lookups use a narrower scope. Record the actual inserted order atomically. Cover the same sender and message ID across two local identities and deletion in only one scope.
- Quarantine admission must count actual envelope bytes and reject inconsistent lengths or ineligible time bounds. Preserve required terminal/custody records across expiry, duplicate admission and capacity pressure. Remove automatic deletion of terminal rows during admission and expose an explicit policy-controlled cleanup seam for IN. Keep cryptographic state and acceptance policy out of DB.
- Make terminal outbox outcomes sticky under late results. Keep evidence monotonic and prevent older attempts or stale observations from requeuing or replacing newer state. Add rollback, duplicate and late-result regressions. Regenerate the unreleased version-1 schema rather than adding a pre-release migration.
