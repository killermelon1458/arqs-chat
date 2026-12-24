# ARQS Chat — V1 Product Requirements

**Date:** 2026-12-21  
**Status:** Owner-directed V1 planning baseline; no implementation or release authorization.  
**Product name:** ARQS Chat. Descriptor: end-to-end encrypted messaging.

## Purpose and scope

A small, usable native Android, one-to-one, encrypted text messenger demonstrating real ARQS communication. The application has its own visual identity, taking interaction and ergonomics inspiration from familiar Android messaging applications (including Google Messages). No phone number, public user directory, central username account, group messaging or plaintext compatibility is required. ARQS is the sole implemented transport in V1; the application identity is independent of transport. The earlier [architectural direction](../architecture/ARQS_Chat_Architectural_Direction.md) and [reuse audit](../architecture/ARQS_Chat_Pairing_Reuse_Audit.md) remain supporting context; this planning set resolves the V1 scope.

## Required product behavior

Android 8.0 (API 26) is the preferred minimum for V1, matching both library baselines. Preserve this target unless a concrete dependency, security, or functionality constraint justifies raising it; document that tradeoff. The owner's Galaxy S7 running Android 8 is a candidate test device, subject to actual device compatibility.

### First use and profile
- Create a persistent, locally generated cryptographic identity. Require a nonempty display name, not a unique username; allow an optional local-only profile picture. No telephone number or external account is required. The display name is not authentication.
- Configure one public ARQS server, prefilled with the owner's public test server address (exact HTTPS origin is an outstanding configuration input; do not guess). Allow changing the configured address in Settings. Public enrollment occurs automatically once the user confirms the server. A recoverable network/enrollment failure does not create another cryptographic identity.
- Future private-server enrollment may require an eight-digit provision code in addition to the server address. V1 does not expose that form, implement the unbuilt protocol, or treat provision codes as contact link codes.
- Store credentials and security state privately. No identity import/export, identity migration, multi-device account or history backup/restore in V1. Reinstallation/key loss is not transparent recovery.
- Users can edit their display name and optional local picture. Display-name changes propagate to existing contacts over authenticated encrypted messages when routes are available. Local nickname overrides take precedence and never propagate. Own and contact pictures are local-only in V1; changing them does not enqueue a profile image or disclose image data to peers.

### Contact identity and naming
- Multiple verified contacts are supported with one configured server and at most one active ARQS route per contact in V1. Contacts are not identified by names, servers, endpoint IDs or link IDs.
- Display the peer's supplied name initially. Duplicate supplied names are allowed. Disambiguate all conflicting automatic labels using a short prefix of the peer's cryptographic identity fingerprint; extend the prefix as needed. A local nickname is optional and must be unique among effective local labels. Compare consistently (case-insensitive, trimmed, normalized comparison; preserve chosen spelling for display). Recalculate automatic labels when names/overrides change, including a collision caused by a remote rename. Do not silently overwrite a nickname. Full fingerprints are accessible for verification; a display suffix is not authentication.
- Contact pictures default to initials/placeholder; users may choose, replace or clear a picture from their own device for each contact. Own optional picture is local presentation only. Use a reasonable, resource-bounded local image size/format limit chosen during engineering; no requirement for automatic downscaling of arbitrary images in V1. No pictures in pairing artifacts, profile packets or other peer synchronization.

### Pairing
- New chat is the default combined two-way invitation/response flow, using QR, equivalent copy/paste string, or saved/imported text pairing artifact. Each person explicitly and informedly approves the other's cryptographic identity. The user may establish human identity trust through direct QR exchange after confirming the intended person's device, an external communication channel they independently choose to trust, or independent full-fingerprint comparison. Keep fingerprint comparison available, but do not require it solely because an artifact was received remotely. Receiving or importing an artifact never establishes trust. No ARQS authentication substitutes for the user's trust decision.
- Advanced options allow identity-only pairing and later adding/repairing an ARQS route to a verified contact. A trusted contact without an active route is retained as a conversation with an explicit not-connected state.
- A short-lived invitation can be closed/reopened or explicitly cancelled. On ARQS link failure or server mismatch, offer retaining the locally approved identity without a route or discarding the local pending pairing. Do not claim both devices have completed pairing or discarded state without evidence. No automatic change of server or trust.
- Existing same-identity contacts resolve to the same conversation. A key change requires full explicit re-verification; no silent replacement or history merge.

### Daily messaging
- Main screen: ARQS Chat heading, conversation list, settings/overflow action, bottom-centered search and New chat controls; conversation rows show contact image/name, latest message or draft, time and unread state.
- Conversation: back, contact image/name, message bubbles, chronological history, composer/send, reply to a message by logical message UUID, time grouping, readable delivery states. Text works with native partial selection/copy handles on both incoming and outgoing messages; whole-message copy also available. Selection, scrolling and context actions coexist.
- Persistent drafts, conversation/message search, unread counts, local message deletion, mute per conversation, retry failed message, and meaningful empty/loading/offline/error states. Local deletions do not erase remote copies.
- Text is encrypted only; no compatibility mode for unencrypted legacy clients. No arbitrary short character cap: enforce a tested encoded packet budget and E2EE limits; preserve oversize drafts with useful error feedback. Text includes multiline and Unicode.
- Delivery states: queued/sending, one check for server acceptance, two checks for remote authenticated durable acceptance, accent-colored two checks when read. Read receipts enabled globally by default, user-disableable; machine delivery receipts always emitted for accepted user messages. No receipts for receipts. Failure remains in history with red circled alert, tappable failure explanation and explicit retry after terminal failure. Automatic retry only for eligible temporary failures; the original logical message ID survives retries. ARQS packet expiry never deletes logical message history, and only an authenticated application delivery receipt confirms recipient delivery; follow the [approved V1 outbound delivery policy](../technical/ARQS_Chat_V1_Technical_Specification.md#v1-outbound-delivery-policy).

### Contact lifecycle and server switching
- Disconnect: revoke ARQS link, retain verified identity/history; reconnect same verified contact without making a new conversation. Stop pending automatic sends and preserve history.
- Block: promptly reject future communication from the identity locally, revoke associated links, stop pending sends; unblock only by explicit user action; no implicit re-trust. Retain enough state to enforce block.
- Delete conversation/history: local only, does not automatically revoke trust/route; confirm destructive action. Remove contact: remove the usable relationship, revoke server link and local trust, confirm history disposition. Persist pending server cleanup if offline; avoid intentional server resource leaks. Distinct explicit actions, no misleading local-only unlink.
- Server change is deliberate: keep history and cryptographic identity, retire old active routes, attempt authorized cleanup of old server resources, show unavailable routes until repaired. Do not silently send old queued messages over a new route; failed messages require explicit retry.

### Background, privacy, settings
- Best-effort background reception and notifications using supported Android mechanisms; immediate foreground polling/catch-up and reconnect. Explain background limitations at onboarding and make accessible in Settings; no guarantee of instant closed-app notification or elaborate workarounds. No permanent foreground notification by default.
- Notification content choices: sender + message (default), sender only, generic; obey system permissions and lock-screen privacy. Per-contact mute does not change receipt semantics.
- System/light/dark theme, accent color, Android text scaling/accessibility. Local names/images; global read receipt setting. No speculative settings.

## V1 exclusions and later direction
General user attachments, image messaging, TACR, real-time calling, voice memos, alternative transports, automatic transport selection/failover, concurrent server configurations, profile syncing between one's own devices, private enrollment, account directory, typing/presence, editing, remote deletion, reactions, pinned chats, groups and per-chat themes are not mandatory V1 scope. **Scope refinement:** text, machine/human receipts and display-name synchronization are the V1 wire baseline; local pictures are not binary network content. Simple directly sendable file attachments are optional only if engineering review finds negligible incremental effort and no material impact on required text/identity/reliability work; this is not a mandatory feature or authorization to expand the baseline protocol. If included later, direct packets for small files must fit the actual protected packet budget; TACR for larger files remains future work. Profile-picture synchronization is deferred until file sending exists, then must use the verified encrypted file path and respect the direct-send budget until chunking exists. Future automatic downscaling may fit avatars within practical display/transfer bounds; not required now. Future affordances for files/images/mic/calls are planned in UI but hidden/collapse until functional. No dead controls or hypothetical transport implementations.

## Exit criteria
Two real Android installations pair out of band, link through one ARQS server, exchange encrypted text, display authenticated receipts and retain history after restart, with two or more contacts on one endpoint, offline/reconnect, link revocation and retry tested. Verify privacy, selection, identity preservation, best-effort background behaviors and accessibility. See [validation](../planning/ARQS_Chat_V1_Validation_Plan.md).

This is a specification, not an assignment. Supporting specifications define wire/engine/UX contracts; unresolved compatibility checks are recorded in technical planning.
