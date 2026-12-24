# WIRE · Implement Chat event codec


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Bounded worker / protocol reviewer. Allowed files: `core/src/{main,test}/kotlin/us/voidpoint/arqs/chat/core/wire/**` and `core/src/test/resources/chat-wire/**`. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, or deployment. Publication follows the Git publication policy in AGENTS.md.

**Canonical references** · Messaging Protocol: Protected payload model and Size and delivery constraints. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Strict bounded fixtures for each event, wrong version, invalid UTF-8, duplicate keys, oversize, Unicode and upper boundary. Compare to committed foundation fixtures and add an independently constructed fixture for reply-to. Consume `ChatCodec` v1. Exception-free decode of bounded malformed input is required. No transport or encryption logic. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · With the SDK environment in [build.md](../build.md), run `./gradlew --offline --no-daemon --max-workers=4 :contract:test :core:test`. Require report entries for the success and negative cases above and zero failures. Factory/implementation belongs to the wire package.

## Correction assignment

Resume at `0fe343413bf408bd2b7b7f46a8da4aee896be34a` in `/home/obtuse/git-worktrees/arqs-chat-WIRE`. Keep the original file ownership and public API.

- Use a parser and UTF-8 conversion that are safe for concurrent codec calls. The singleton Java charset encoder and decoder have mutable conversion state. Keep byte and depth limits effective before materialization. Bound encode output as it is constructed, and enforce a safe nesting ceiling even for a caller that supplies a very large limit. Handle expected input errors without catching fatal JVM errors.
- Validate outbound values with the same invariants as decode. Reject empty text, negative profile revision, invalid names and unpaired surrogates. Reject a present noncanonical or invalid reply UUID. Distinguish absent and null.
- Parse JSON numbers using ASCII digits and complete JSON syntax. Allow valid fractions and exponents in ignorable fields. Continue to reject them for fields requiring integer tokens. Keep all existing canonical bytes and compare them directly to the foundation fixture files.
- Add regression tests for the findings above, including shared-instance concurrent calls, nested duplicate keys, byte and nesting boundaries, and valid numeric extensions. The review reproduced unexpected acceptance of invalid outbound text and invalid reply UUID, and unexpected rejection of a valid numeric extension. Run the full validation above and report the resulting local commit.

The 4eccef9 follow-up completed outbound validation and invalid reply UUID rejection. Remaining correction scope is numeric extensions, thread safety, expected errors and work bounds.
