# ARQS Chat — Architectural Direction

> **Planning document from before the app existed.** Kept for its reasons and limits. The app has since gained groups, files, photos, video, audio and [Fix link](../implementation/FIX_LINK_DESIGN.md). What it does now is in the [README](../../README.md).

**Date:** December 21, 2026  
**Status:** Agreed direction for an engineering proof of concept; not a technical specification.

## 1. Objective

Build a small, usable Android messaging application that demonstrates independently authenticated, end-to-end encrypted communication over ARQS. The application should be extensible enough to evolve into a transport-independent messenger without committing development effort to that larger system before it is needed.

The guiding principle is **generalize the boundaries, not the features**. Build cleanly separated components, implement only the capabilities required by the current milestone, and allow actual future requirements to guide further abstraction.

## 2. Architectural boundaries

The application should have the following distinct responsibilities. These are conceptual boundaries, not prescribed packages, interfaces, or implementation contracts.

- **User interface:** Conversation list, conversation view, message composition, pairing, identity verification, settings, and relevant delivery or connection status. Prefer a small native frontend and reuse suitable UI components where doing so genuinely reduces work.
- **Messaging engine:** Own conversations, message identities and types, outgoing and incoming message processing, persistence, delivery state, and retry or deduplication behavior. It should not depend on ARQS-specific routing identifiers as its canonical contact or message identity.
- **Encryption and identity:** Integrate the owner's existing E2EE library rather than implementing a new cryptographic system. Keep cryptographic identities and message protection independent of routing and message transport. Exact integration details are deferred to technical planning.
- **Transport:** Carry encrypted application payloads between peers. ARQS is the only transport to be implemented initially. Keep ARQS-specific connection, routing, linking and delivery behavior within the relevant integration boundary rather than spreading it through the application.
- **Message content handling:** Give different message types a clear way to be represented, processed and displayed without making text, files or future media synonymous with the entire messaging system. Introduce only the concrete content handlers needed at each milestone.

These boundaries need not become separate repositories or elaborate plugin systems. Ordinary modules or well-separated code are sufficient where they provide the necessary isolation.

## 3. Pairing and security model

ARQS linking establishes communication routing; it does not establish cryptographic trust. The relay must not be required to authenticate the human identity or encryption keys of a contact.

The initial UI must support the owner's explicit out-of-band pairing workflow: a QR code by default, with an equivalent transferable pairing string for remote pairing. A pairing artifact may carry both an ARQS linking code and public cryptographic identity information, but the two serve independent purposes. Both peers must authenticate the other's identity out of band, and verified identities must be retained locally without silent key substitution.

Pairing may be ARQS-specific in the first implementation. The resulting cryptographic contact identity must not be inherently tied to ARQS, so a future transport could communicate with the same verified peer without establishing a different identity merely because its route changed.

The precise key lifecycle, wire format, verification procedure, library APIs, and security and recovery behavior require a separate technical design and review before implementation. This document does not claim to establish those contracts.

## 4. Development sequence

### Milestone 1 — Text over ARQS

Deliver the smallest practical end-to-end messaging experience: link a peer, exchange and verify identities, send and receive text messages, retain conversation history, and expose meaningful delivery and failure states. Validate the E2EE integration and reliable delivery behavior on actual devices, including appropriate background and reconnect scenarios.

The immediate success criterion is an engineering proof of concept that exercises ARQS as a real messaging transport. Do not build alternative transports, a generic transport coordinator, or advanced messaging features in this milestone.

### Milestone 2 — File messages using TACR

The next intended content type is files, using the owner's TACR transfer/reconstruction system. Build on the existing messaging and identity model rather than creating a separate file-sharing application.

File-specific transfer state, progress, cancellation, recovery and security requirements can be developed when this milestone begins. Do not design the complete file-transfer protocol during the text milestone. The text milestone should merely avoid assumptions that make non-text content impossible to add cleanly.

### Milestone 3 — Audio, subject to scope

Voice memos are a natural extension of file messages: record audio, transfer it as protected file content, and provide native playback in the conversation.

Real-time voice calls or audio streams are a separate, optional future capability. They have materially different latency, connectivity and session requirements, and should not be treated as simply another file message. Decide whether to pursue them only after text and file transport have been demonstrated.

## 5. Potential future transport evolution

The long-term direction may include direct internet peer-to-peer communication, LAN connections, Bluetooth, and an automatic transport selection or fallback mechanism. ARQS could potentially provide rendezvous/signaling for establishing a direct connection, and continue serving as a fallback route where appropriate.

None of these capabilities is required for the initial prototype. The exact transport interface, delivery semantics, switching policies, concurrent paths, signaling and discovery behavior must be based on actual requirements and evaluated implementations rather than speculative contracts.

The architectural goal is to preserve the same conversation, verified peer identity and cryptographic protection as the underlying transport changes. Future transport changes should not require rewriting the entire frontend or messaging engine.

### V1 single-route policy (2026-12-24)

"One active route per contact" and "one active server" are V1 policy, not permanent architecture. Later versions may use LAN or direct peer-to-peer transport, a different ARQS server per chat, and several routes per chat for failover or throughput. None of that is built now: no extra transports, failover, transport selection or speculative abstraction, and no refactoring of working code for it. When V1 choices cost about the same, take the one that keeps this possible:

- identity, trust, encryption, message IDs and history stay independent of route and server;
- a route keeps its server reference, and storage can hold several route and server rows;
- repair revokes only the specific link being replaced, never "all other routes"; block, disconnect and remove still revoke everything for that contact;
- new single-route assumptions stay in as few places as practical.

A V1 decision that would make this expensive to add later is raised with the owner before it is committed to.

## 6. Scope and resource discipline

- Build for ARQS now. Do not implement hypothetical transport adapters, plugin registries, generalized infrastructure, or alternate encryption providers merely to demonstrate extensibility.
- Reuse existing owner libraries and proven components where they fit; avoid inheriting a full third-party messaging backend or importing a large frontend merely to remove most of it.
- Establish only the boundaries necessary to keep current implementation details reasonably contained. Prefer simple, testable code over speculative abstraction.
- Keep the initial UI focused on messaging, explicit linking, contact identity, and essential diagnostic information. Defer contacts discovery, groups, public directories, advanced customization and other nonessential features.
- Spend development tokens on validating correctness, security, durability and actual device behavior rather than feature completeness or architectural polish.
- Revisit boundaries as real implementations expose limitations. Do not treat initial abstractions as frozen contracts.

## 7. What this document deliberately leaves open

Technology and dependency choices beyond the existing ARQS and E2EE integrations; concrete message schemas and transport contracts; cryptographic protocol details; database design; file transfer integration details; operating-system background execution strategy; transport selection algorithms; and the implementation of future audio capabilities.

Those decisions belong in later, milestone-specific technical plans. This direction authorizes neither implementation nor publication by itself.

**Decision:** Build an extensible, modular ARQS-only text messenger first. Add TACR file messages next. Expand only when a concrete requirement justifies the work.
