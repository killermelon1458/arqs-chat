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
