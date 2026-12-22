# WIRE · Implement Chat event codec


Use the [registry](README.md) for the execution base and prerequisites and [AGENTS.md](../../../AGENTS.md) for worktree, Git and reporting rules.

**Ownership** · Bounded worker / protocol reviewer. Allowed files: `core/src/{main,test}/kotlin/us/voidpoint/arqs/chat/core/wire/**` and `core/src/test/resources/chat-wire/**`. Own corresponding package tests. Shared dependency, contract, schema or interface changes outside ownership require coordinator review. Consume and produce the v1 interfaces in [the shared contract](../contract.md), subject to the accepted FND revision. No unrelated implementation, deployment, or pushes.

**Canonical references** · Messaging Protocol: Protected payload model and Size and delivery constraints. Find the named documents in the [canonical index](../../README.md). Read the [freeze record](../README.md) for blocking decisions.

**Deliverables and acceptance** · Strict bounded fixtures for each event, wrong version, invalid UTF-8, duplicate keys, oversize, Unicode and upper boundary. Compare to committed foundation fixtures and add an independently constructed fixture for reply-to. Consume `ChatCodec` v1. Exception-free decode of bounded malformed input is required. No transport or encryption logic. Review the exact diff and reproduce targeted tests before recording acceptance.

**Validation** · With the SDK environment in [build.md](../build.md), run `./gradlew --offline --no-daemon --max-workers=4 :contract:test :core:test`. Require report entries for the success and negative cases above and zero failures. Factory/implementation belongs to the wire package.
