# Shared interface v1

The Kotlin sources in `contract/src/main/kotlin/us/voidpoint/arqs/chat/contract/` define the Compose-facing API and models. `ScenarioEngine` lives in Gradle test fixtures and provides deterministic state injection, idempotent sends, retry, bounded paging, cancellation and monotonic receipt scenarios. Its methods for real artifact exchange return unsupported. Add UI-specific scenarios in tests through the fixture inputs and state setters.

`core/src/main/kotlin/us/voidpoint/arqs/chat/core/ports/` owns the Chat codec and carrier interfaces. Actual E2EE operations use the pinned upstream APIs. The acceptance package owns the shared Room/E2EE transaction proof.

## Application wire format

Context is `us.voidpoint.arqs.chat`. See the [Messaging Protocol](../technical/ARQS_Chat_Messaging_Protocol_V1.md) for Chat event semantics and upstream carrier mapping. Emit UTF-8, compact JSON without BOM or trailing data, with fields in the order shown in the checked-in `contract/src/test/resources/fixtures/chat-v1/` fixtures. Emit optional `reply_to` after text when present. Use lowercase canonical UUIDs, UTC instants emitted by `Instant.toString()`, escape quotes, backslashes and JSON control characters, and preserve all other Unicode scalar values. Reject invalid UTF-8 and unpaired surrogates. Decoder accepts harmless reorder/spacing, rejects duplicate keys at every depth and enforces caller byte and nesting limits before materializing unbounded content. Profile revision is a nonnegative signed-64-bit integer and names are at most 256 UTF-8 bytes. Retain original encoded bytes for resubmission. Wire encoding fixes neither deployed packet budget nor local retry policy. Independent codec fixture comparison is required before interop qualification.

Paired artifact v1 follows the [pairing specification](../technical/ARQS_Chat_Pairing_and_Identity_Specification.md). Use the bounded single text representation for QR, paste and file. `Command.ApprovePairing` carries the session, review handle and optional replacement only: it is the user's one informed, explicit confirmation of the fingerprint. `ChatEngine.confirmedPairings` lists successful pairings until `Command.AcknowledgePairing`. Route-only remains blocked pending independent review of exact trust checks and cleanup. Do not revise the upstream cryptographic protocol.

## Runtime seams

Carrier submit has a caller-supplied stable packet UUID, pinned from/to endpoints and original bytes. Map accepted/duplicate independently from application receipts. Poll is node-wide; the transport adapter never ACKs automatically. Link and ACK calls expose typed carrier outcomes. Own enrollment registration/adoption and credential boundaries in the ARQS adapter. Keep secure persistence and lifecycle coordination in their assigned packages.

Use synchronous app DAO writes under the upstream shared SQLite transaction runner. A thrown app failure rolls back the library replay marker with app effects. Downstream IN requires DB and PAIR to publish their actual seam and cross-package test proof before IN can start.
