# NET · Implement ARQS adapter


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Transport worker / transport reviewer. Allowed files: `android-runtime/src/{main,test}/kotlin/us/voidpoint/arqs/chat/runtime/transport/**`. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, deployment, or pushes.

**Canonical references** · Technical Specification: Transport / enrollment contract. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Map enrollment, link and mailbox outcomes; stable UUID on lost response, wrong origin and wrong peer links, quota/TTL/oversize and transient errors. Use the pinned client with in-process HTTP fixtures for mapping, retry and cancellation. Produce the adapter for `TransportPort` v1 and construction/enrollment code in this package. Leave measured server budgets to NETQ. No app acceptance or crypto policy. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · With the library environment in [build.md](../build.md), run `./gradlew --offline --no-daemon --max-workers=4 -ParqsMaven="$CHAT_MAVEN" :android-runtime:testDebugUnitTest :app:assembleDebug`. Require named transport tests for serialization, explicit ACK, endpoint/mode mismatch, uncertainty, duplicate and sanitized error mapping. HTTP fixtures stay in process on loopback and must be closed after tests.
