# NET · Implement ARQS adapter


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Transport worker / transport reviewer. Allowed files: `android-runtime/src/{main,test}/kotlin/us/voidpoint/arqs/chat/runtime/transport/**`. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, or deployment. Publication follows the Git publication policy in AGENTS.md.

**Canonical references** · Technical Specification: Transport / enrollment contract. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Map enrollment, link and mailbox outcomes; stable UUID on lost response, wrong origin and wrong peer links, quota/TTL/oversize and transient errors. Use the pinned client with in-process HTTP fixtures for mapping, retry and cancellation. Produce the adapter for `TransportPort` v1 and construction/enrollment code in this package. Leave measured server budgets to NETQ. No app acceptance or crypto policy. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · With the library environment in [build.md](../build.md), run `./gradlew --offline --no-daemon --max-workers=4 -ParqsMaven="$CHAT_MAVEN" :android-runtime:testDebugUnitTest :app:assembleDebug`. Require named transport tests for serialization, explicit ACK, endpoint/mode mismatch, uncertainty, duplicate and sanitized error mapping. HTTP fixtures stay in process on loopback and must be closed after tests.

## Correction assignment

Resume at `ff4a20bd6993a0b4267abe3e4948c49ea360b1df` in `/home/obtuse/git-worktrees/arqs-chat-NET`. Keep the original file ownership and frozen `TransportPort`.

- Explicitly send `AckStatus.RECEIVED` from `ackReceived`. The pinned client defaults to `HANDLED` and the existing test expects that incorrect value. Verify that polling never sends an ACK.
- Bind the canonical HTTPS origin and credential in production construction and enrollment. Keep plaintext loopback behind explicit test-only construction. Redact config diagnostics and return sanitized typed enrollment failures. Preserve cancellation. Catch expected operational exceptions and keep fatal errors visible.
- Handle arbitrary upstream JSON headers without failing a mapped batch or converting non-string values to protocol strings. Non-string required headers must remain invalid for downstream classification. Verify mixed deliveries survive a structured unknown header. Keep poll node-scoped.
- Validate link offers and returned link shape against what this adapter knows, including active state, local endpoint and bidirectional mode. Keep expected-peer matching in the caller when that endpoint is not carried by the port. Never present an unrelated or revoked link as a usable match. Validate echoed submit packet identity before reporting acceptance.
- Treat a lost or unreadable mutating response as uncertain. Prove that a lost-response fixture receives the first request and that caller retry sends exactly the same body and packet UUID. Add cancellation, quota/oversize, wrong-origin, credential redaction, link and mixed-mailbox regression tests. The review reproduced failed batch mapping with a structured header and cleartext credential output from config stringification. Run the full validation above and report the resulting local commit.

## Focused follow-up at bc11dc2

The explicit ACK, string-only headers, credential redaction and echoed packet identity checks landed. Tighten the remaining failure boundaries within the same transport package:

- Malformed URI syntax and invalid host/port must yield a sanitized typed enrollment failure. Canonicalize or consistently reject aliases, require production HTTPS explicitly in the pinned client, and restrict the loopback enrollment factory as well as loopback transport construction. Reject wrong local endpoints and self-links before requests that can mutate link state.
- For writes and enrollment, treat a lost, unreadable, oversized or malformed success response as uncertain. Distinguish a definite HTTP rejection from a successful mutation whose response could not be verified. Catch only expected client failures and preserve cancellation and fatal errors.
- Cover malformed origins, non-loopback fixture enrollment, wrong local endpoints, and unreadable mutation/registration responses with offline regressions. The existing explicit ACK, mixed-header, loss/retry and cancellation tests must still pass.
