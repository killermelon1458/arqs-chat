# NETQ · Qualify ARQS server behavior

NET is accepted. The owner authorized ordinary qualification against the shared development/testing service `https://arqs.voidpoint.us`; do not provision another server. The [build instructions](../build.md) define the standing authorization, protected cleanup inventory, scope, and coordinator-run live command. The [registry](README.md) supplies the immutable execution base and handoff rules. Transport worker with independent transport review.

Own only qualification tests under `android-runtime/src/test/kotlin/us/voidpoint/arqs/chat/runtime/qualification/net/` and sanitized result documentation in `docs/implementation/net-qualification.md`. Verify public enrollment, endpoint/link mode and expiry, duplicate after lost response, packet accounting at boundary and one over, TTL expiry, cleanup and error categories. Compare outputs to the pinned API contracts and preserve actual observed unknowns. Live operations are coordinator-run; implementation workers must not enroll identities or access the live service. Use only dedicated, clearly named server-created test identities and routes—never personal, production, or unrelated identities. Do not modify the adapter or broaden server access.

Use the library-profile baseline in [build.md](../build.md) for offline validation. The coordinator-run live command and safe fixture setup are recorded in [build.md](../build.md). In addition to packet TTL expiry, measure the owner-approved seven-day (604,800 s) requested TTL, per-server supported TTL bounds/configuration, and the server-reported `expires_at`. Test same packet ID + byte-identical request returning duplicate while retained, conflicting content rejection, and the post-expiry behavior that requires a new packet ID; record actual deployed version/limits and never assume the pinned reference configuration applies. Reconcile results with the [authoritative outbound retry policy](../../technical/ARQS_Chat_V1_Technical_Specification.md#v1-outbound-delivery-policy). Pass requires measured results for each case or an explicit incomplete state, verified cleanup, and reviewer sign-off. Stop and escalate if a supported cleanup operation is missing or any mutation could affect resources outside the recorded inventory.

## Independent transport review (2026-12-24)

An independent read-only code review examined `task/NETQ` at `a5bc95111914c4ba58deb7e1aeab16378098e0b0` against execution base `8234436b1abc4d3685ca4ae340d27b34d2712d13`. It found no significant issues in the reviewed changes and confirmed the expected base ancestry and clean submitted worktree. The reviewer did not run live-server/device tests or access external services. It could not rerun offline NETQ tests because its execution environment lacked `javac`; Gateway's pinned JDK was independently checked and provides `javac 21.0.9`, so coordinator offline validation remains available.

This review is not NETQ acceptance. Boundary probes and the corrected authorization harness remain unrerun; the actual server version/limits remain unverified. Coordinator offline validation and any authorized live qualification must use the documented pinned environment and protected cleanup inventory. No live resource was created by this review.

## Live runs (2026-12-24)

Two further runs completed the 262,144 and 262,145-byte probes; both bodies are rejected with HTTP 400. All runs are cleaned up. The record, missing first-run evidence and unmeasured cases are in [net-qualification.md](../net-qualification.md). Branch head `161f2b5`; harness change independently reviewed, no blocking defect.

## Completed measurements (2026-12-24)

Run `cases-20261224T223019Z` at `c31a1e8` measured the remaining cases and cleaned up. Results: [net-qualification.md](../net-qualification.md). Independent sign-off on `0a8f83f`: accept, no blocking defect; its wording corrections are applied. NETQ is accepted for its measurements only.
