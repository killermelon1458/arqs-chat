# ARQS Chat — Group Messaging Design and Implementation Handoff

Date: 2026-12-28  
Status: Approved by the owner on 2026-12-28 as the group chat plan, with the changes listed below already written into the text.  
Origin: ChatGPT handoff from the owner's earlier plan, revised by the Claude app agent.  
Audience: ARQS Chat engineering coordinator, CLI coding agents and independent reviewers.  
Repository: `killermelon1458/arqs-chat`

## Owner-approved changes to the original handoff

1. **Leaving does not end the group.** After setup, `group.end.v1` removes only its sender. The others carry on. Blocking or removing a member means the local user leaves, after a warning.
2. **An invitation waits when members are not paired yet.** Nothing is declined automatically. The invitee sees who to pair with, for up to seven days.
3. **The creator can suggest a group name** in the invitation. Later renames stay on each person's own phone.
4. **Text only in this version.** Files come next and are not part of this release.
5. **Three jobs instead of eight**, then one independent Codex review (section 12).
6. **Work starts from the current working branch, not `main`** (section 2).

To support these, the app agent added three protected fields: `kind` in `group.end.v1`, and optional `name` and `member_names` in `group.invite.v1`. Report any problem with them before freezing the wire format.

## 1. Objective and scope

Add small, private group conversations to ARQS Chat using the existing independently verified pairwise E2EE relationships and existing messaging pipeline. The group is an application-level conversation, not an ARQS link, endpoint, server-side resource or new cryptographic relationship.

This is the first group-messaging version (group protocol 1), not a redefinition of the original one-to-one product baseline. Preserve existing one-to-one behavior, storage, UI and interoperability. Do not require an ARQS or E2EE library change.

Required in this feature:

- Groups of 3–16 distinct identities, including the local identity. Every participant must have explicitly trusted pairwise relationships with all other participants before accepting; an invitation can wait while they pair.
- Explicit invitations, unanimous acceptance, decline, cancellation, incomplete-setup recovery, and local leave.
- Ordinary group text, text replies, persistent history, search, drafts, unread counts, mute, delivery/read evidence and manual retry.
- Independent encryption, transport submission and delivery accounting for each recipient.
- Correct behavior across application termination, delayed and reordered events, route failures, key changes, contact blocking and deletion.
- Operation through the existing single configured ARQS server; no reliance on ARQS-specific identifiers in the group protocol.

Not in this implementation: group attachments, voice notes, live calls, group encryption keys, group key rotation, message forwarding or history synchronization, adding members to an existing group, public groups, discovery, automatic pairing, multi-device identity synchronization, administrative roles, group moderation, typing/presence, shared group pictures or shared renaming after creation. Keep extension points narrow; do not build these future features in advance.

The 16-member cap is an initial engineering choice, not a cryptographic or ARQS limit. It bounds UI, invitation fan-out and durable queue work. Changing it requires reviewing quotas, performance and interop.

## 2. Source of truth and baseline inspection

Start from `task/SECFIX`, not `main`. On 2026-12-28 `main` lacked 102 commits that are on `task/SECFIX` (0.22.0, `0017d4b`), including pause and resume, chunked transfers, the security fixes and the video player. The original handoff inspected `main`, so check its statements about code against the working branch. That branch already has database version 5 and advertises `file1`, `avatar1`, `tacr1`, `pause1` and `wifi1`. Record the exact base revision.

Read these existing sources, in their current versions:

- `AGENTS.md`, `docs/implementation/tasks/README.md`, `docs/implementation/build.md`, `docs/implementation/contract.md`.
- `docs/architecture/USER_CONTROLLED_IDENTITY_TRUST.md`.
- `docs/technical/ARQS_Chat_Messaging_Protocol_V1.md`, `docs/technical/ARQS_Chat_V1_Technical_Specification.md`, pairing specification, product requirements, and UI/engine contract.
- `core/src/main/kotlin/us/voidpoint/arqs/chat/core/ports/ChatWire.kt`, the actual strict ChatCodec implementation and fixtures, runtime storage, inbound, outbound, lifecycle and engine components, and their tests.
- `contract/src/main/kotlin/us/voidpoint/arqs/chat/contract/ChatEngine.kt` and `Command.kt`, the scenario engine and actual Compose integration.
- Current PAIR, IN, OUT, LIFE, RT, INT and WIREUP acceptance and release-blocker records. Consult the pinned upstream source only where needed to verify a seam.

The inspected public source already contains feature advertisements in ChatContent.Profile and ChatContent.Features, a ChatEvent with UUID and creation instant, typed codec results, and a conversation and message API designed around one contact. It also has a binary file frame extension. Do not design against the older planning documents alone: the actual implementation has evolved. This feature extends the contracts and persistence model deliberately, rather than pretending that a group is a single ContactId or shoehorning a group ID into fields intended for one peer.

Use the current pinned dependencies, offline build environment and repository resource/branch/device policies. Do not start an unauthorized worker or change the existing Kilo pause. No live server modification, deployment, release or paid execution is authorized by this design document.

## 3. Architecture and trust

### 3.1 Existing relationships remain authoritative

Each party has a local cryptographic identity, verified contacts and E2EE relationships. A group records full cryptographic identity fingerprints, not display names, contact UUIDs, route IDs, node IDs, link IDs or account identifiers.

A group invitation cannot establish, repair or replace trust. It is not a pairing artifact and must not create contacts. The application never asks the user to trust an unknown identity merely because another member recommends it.

For every group operation, apply the existing E2EE authentication, replay, app deduplication, contact permission and exact route-binding checks. An authenticated packet identifies only its actual sender and intended recipient. A member's assertion that someone else has accepted is not that person's approval.

When receiving an invitation, check that every other identity is locally known, verified, active in the sense of cryptographic trust, and unblocked. If one is not, keep the invitation waiting as section 5 describes. A route may be temporarily unavailable without invalidating trust. Repeat the trust check on approval, activation and each applicable send/receive transition.

No programmatic claim about real-world identity or physical proximity is added. The trust model is exactly that of existing user-approved pairwise relationships.

### 3.2 Pairwise fan-out

A single logical message sent to a group of N members has N-1 independently encrypted recipient deliveries. Each uses that recipient's established E2EE relationship and appropriate route; encryption and transport attempt IDs are recipient-specific. Group identity and semantic metadata exist solely inside protected application payloads. The same immutable logical group message bytes and UUID are used for all recipients.

Do not forward traffic through another member, copy another recipient's ciphertext, create a shared group key, or use one member as a relay. ARQS only sees ordinary encrypted packets on existing links. It can observe routing, packet sizes, traffic timing and correlations; this design does not provide metadata anonymity. Recipients can retain or disclose messages as with any encrypted messenger.

The original sender's immediate E2EE authentication is sufficient for this design. There is no transferable proof of authorship for relayed copies and no distributed consensus or Byzantine agreement. A malicious member may withhold messages, send different content with the same logical ID to different recipients, or claim contradictory decisions. Each recipient enforces only the evidence it receives directly and does not claim global consistency.

## 4. Group identity and descriptor

Every creation generates a cryptographically random UUIDv4 nonce. Define the immutable descriptor:

- creator: full 32-byte identity fingerprint, represented as exactly 64 lowercase ASCII hexadecimal characters.
- nonce: canonical lowercase hyphenated UUIDv4.
- members: sorted ascending by ASCII fingerprint, unique, 3–16 entries, includes creator.

Group ID is 64 lowercase hexadecimal characters encoding SHA-256 of the exact following ASCII bytes, with LF line breaks, including the last LF:

```text
arqs-chat/group/v1
<creator>
<nonce>
<member_1>
<member_2>
...
<member_N>
```

The angle-bracket notation denotes substitution, not literal delimiters. There is no whitespace, BOM, CR, separator beyond LF, or sorting by local name. Validate the descriptor and recompute the ID; reject any mismatch. This is domain-separated application naming, not key derivation or authentication. No secret material is needed. The nonce permits multiple conversations with identical membership and prevents old invitations/approvals from applying to a new conversation.

The descriptor must not change after creation. Members who leave stay in the descriptor and are recorded separately as having left. All packets referencing it must bind to the same group ID. Persist the descriptor or a permanent rejection/tombstone record independent of conversation history. Never reuse an old group ID. A local conversation UUID is separate from the group ID and remains stable on the installation. Do not transmit local IDs.

Deterministic reference vector (synthetic fingerprints, not actual key material): creator = `1111111111111111111111111111111111111111111111111111111111111111`; nonce = `12345678-1234-4567-89ab-123456789abc`; members in order are `1111111111111111111111111111111111111111111111111111111111111111`, `2222222222222222222222222222222222222222222222222222222222222222`, `3333333333333333333333333333333333333333333333333333333333333333`. Expected group ID: `68de689b81dfe9e2e932f03cff6070bc56ebc5491c750df13f74b88db248f84b`. This vector is independently computed from the ASCII serialization above; implementation must reproduce it and include independently authored additional fixtures.

The creator may suggest a name (nonempty, at most 128 UTF-8 bytes, cleaned like contact names). It travels in the invitation, is not part of the descriptor or group ID, and becomes each member's starting title. The first accepted invitation for a group ID sets it. Without one, derive the title from local contact labels, excluding self. Anyone can rename the group locally, or clear their name to restore the starting title. Renaming does not send a packet. Group labels and membership display clearly distinguish local label, peer display name and pinned fingerprint.

## 5. Capability and creation prerequisites

Advertise `group1` via the existing authenticated features mechanism; do not invent a new capability exchange. Absence, unknown capability or explicit lack of group1 means the contact is not yet known to support this feature. Show an actionable explanation and use existing authenticated profile/feature refresh paths. An advertised capability does not prove trust or that all peers are mutually paired.

Creator selects contacts that are verified, unblocked and known to advertise group1. The creator's own identity is implied. Routes may be missing or offline; show setup waiting and do not automatically enroll, switch server, repair routes or pair. Each invitee also validates its own other participants, including capability. If group1 support is merely unknown for an otherwise eligible member, allow a pending eligibility state while waiting for authenticated feature information rather than misrepresenting that peer as incompatible. If a current advertisement lacks group1, keep waiting and say that person needs to update the app. Never assume support solely from the sender's assertion.

Before sending any invitations, persist the descriptor, creation state, own affirmative decision and all per-recipient invitation intents atomically. The creator's explicit Create action is its affirmative decision. The creation action has a durable idempotency key; a double tap or restart must not spawn duplicate groups. Creating a second group deliberately creates a new nonce.

**Waiting to pair.** If an invitee is not paired with a proposed member, or has blocked them, the invitation stays open and Accept is unavailable. Show what is missing, for example "Pair with Sam to join", with a button that opens the ordinary pairing screen. Recheck when a contact is paired, unblocked or updated, matching the full fingerprint. Send no vote until the user accepts or declines. The creator sees only "Waiting for Alex", plus a general reminder that all members must be paired with each other. The seven-day limit applies.

An unpaired member is only a fingerprint to the invitee, so the invitation may carry `member_names`. The creator fills it only with the names those members published themselves, never with its own nicknames. Show such a name as coming from the creator and unconfirmed. It never creates a contact, prefills trust or replaces a local label.

No name or fingerprint of a third party is disclosed beyond the intended, independently trusted group participants; show actual proposed membership before creation or approval. An invite sent to a peer reveals the other proposed member fingerprints to that peer even if they have not joined. Invite all selected participants directly; never send unsolicited pairing material or reveal local nicknames, local photos or the specific reason another person declined.

## 6. Group formation protocol

### 6.1 Basic exchange

Use a creator-originated proposal and directly authenticated decisions:

1. A creates group A/B/C, locally accepts and sends an encrypted proposal separately to B and C.
2. B and C independently inspect the complete descriptor. If eligible, each sees one pending invitation with creator and all proposed members, plus optional known status information.
3. B explicitly accepts. Its acceptance event is sent directly to both A and C. C's acceptance is likewise sent directly to both A and B.
4. A recipient records the authenticated creator proposal and its own explicit approval, plus one direct affirmative decision from each other noncreator member. It becomes locally active only when all are present and local trust requirements still hold.
5. The creator follows the identical evidence rule except that creation supplies its own proposal/approval.

The creator's proposal is the creator's affirmative decision. A third party cannot create a valid proposal for the creator, and another member's decision cannot stand in for the creator proposal.

Each invitation has one durable UI entry keyed by group ID. An authenticated decision arriving before the proposal may be staged in bounded storage, but it must not present itself as a creator invitation, create a usable conversation or establish approval. Promote staged decisions only once the creator proposal has been directly authenticated and the descriptor matches. If there is no proposal by the local staging expiry, discard staged content with bounded accounting; preserve required dedup/rejection evidence.

A recipient may see "B has accepted" while still waiting for C. Do not label the group ready on the strength of only the creator's assertion, or claim that every remote device has activated. Local activation is non-simultaneous; there is no global commit or consensus protocol.

### 6.2 Declining and cancelling

A decline is final for that group ID. Before explicit acceptance, the user can decline the invitation. The app never declines by itself. Do not send a network response to an untrusted or blocked sender. A user who wants to participate later must receive a new creation ID.

Any decline received directly from a listed member terminates that local setup. Upon receiving a decline, the creator durably cancels its own pending group and sends an end with kind "cancel" to the other members, without relaying the reason or asserting a decision on behalf of the decliner. A user-initiated decline may also be sent directly to other verified, eligible members where possible; all recipients still authenticate the actual decision-maker.

Before activation, the creator can cancel and a noncreator who has accepted can withdraw. Both use `group.end.v1` with kind "cancel", sent to all other eligible participants. After activation, everyone including the creator can only leave, with kind "leave". The creator has no special power over an active group.

Persist terminal state before scheduling any termination notifications. Terminal state cannot be resurrected by late proposals, votes, replays or retries. A contradictory decision, or an end of either kind, received after local activation means only that its sender has left. It never rewrites history or revokes pairwise trust.

How an end is applied:

| Local state | kind "cancel" | kind "leave" |
| --- | --- | --- |
| Setup pending | End the local setup. If the local user had created or accepted it, send "cancel" to the others. | Record that the sender left and keep the setup. It proves the sender had activated, so it also counts as that sender's acceptance. Activate when the rest arrives. |
| Active | Record that the sender left. | Record that the sender left. |

This difference matters because phones do not activate at the same moment. Without it, someone leaving early could end the setup of a member whose votes are still on the way.

There is no guarantee a decline, cancellation or leave reaches offline participants. They may continue to see stale local state until they receive authenticated evidence; UI must not claim remote termination. Local setup expires rather than remaining pending indefinitely.

### 6.3 Timing and recovery

Use a seven-day local setup deadline measured from creation or first durable receipt of a valid creator proposal. Do not use the remote created_at field as proof of freshness. Pre-proposal staged decisions expire after seven days from local first custody. Duplicate packets do not refresh deadlines. A temporary unreliable clock must not incorrectly expire sessions; use existing durable scheduling/clock handling and expose degraded state.

On local expiry, mark the setup terminal and, if the local user had created or accepted it, queue a bounded authenticated end with kind "cancel" (to eligible peers). No group existence recurrence, no silent automatic restart, no reusing nonce. Users can explicitly create a new group. An already active group has no expiry.

Persist all state transitions, decisions, outgoing control intents and relevant dedup bookkeeping durably. Process death after a user decision cannot cause the application to prompt for a contradictory decision or forget who has accepted. Resume from stored evidence without re-running pairing. Clock or storage failures must preserve uncertain state and must not manufacture consent.

### 6.4 Queue bounds

Initial limits per installation: at most 32 pending group setups and 8 pending setups created by any one remote identity; at most 32 distinct pre-proposal group IDs, at most one stored decision per member per ID, and at most 256 KiB total staged group control payload bytes. Enforce these and stricter existing storage/receive limits before allocation or custody acceptance. A single group-control payload may not exceed 16 KiB UTF-8. Count all associated staged data, not only the newest rows. Refuse excess safely; do not silently evict accepted evidence, reset deadlines or abandon pending accepted work. Surface meaningful local quota feedback. Terminal tombstones are retained under the existing identity-scoped durable dedup policy; define safe retention/compaction before any pruning.

Active groups do not have an arbitrary separate history quota in this design; use the app's existing storage controls. All processing must remain bounded and paginated.

## 7. Protected application wire extension

Reuse existing ChatEvent outer JSON and codec rules:

```json
{"v":1,"type":"group.invite.v1","id":"<canonical UUID>","created_at":"<UTC Instant>","content":{}}
```

This is illustrative; the actual content below is required. Encoding must use existing compact UTF-8, canonical UUID, Instant and string rules. Known fields have exact types, no coercion, duplicate keys, explicit null for an omitted optional field, malformed UTF-8 or unpaired surrogates. Preserve harmless extension handling consistent with existing WIRE behavior. Enforce bounded bytes, depth, work and member cardinality before unsafe allocations. Use existing envelope and carrier headers without group-specific outer metadata.

New types and content fields (listed in canonical emitter order):

- **group.invite.v1**: group_id (64 lowercase hex), creator (fingerprint), nonce (UUIDv4), members (sorted fingerprint array), optional name (string), optional member_names (array of objects with member then name, at most one per member, each name at most 128 UTF-8 bytes). Only creator may send it. Validate recipient and sender membership; descriptor hash must match. Other fields cannot change the descriptor.
- **group.vote.v1**: group_id, creator, nonce, members, decision (exact string "accept" or "decline"). The descriptor is repeated so early decisions can be validated/staged. Only a noncreator member may vote. Sender is determined from the E2EE envelope, never a supplied voter field. Accept/decline is immutable per member per group; contradiction follows section 6.2. Same decision may be received idempotently even under a new event UUID, without duplicate UI effects.
- **group.end.v1**: group_id, kind (exact string "cancel" or "leave"). Only an authenticated listed member can send it, and it is final for that sender in that group. Apply it as the table in section 6.2 says. If no descriptor is known, do not create arbitrary permanent group records from unsolicited end events; use the bounded early-event custody policy or reject final classification. Sender must be revalidated against the eventual descriptor before applying staged ends. An end is not a remote deletion command.
- **group.text.v1**: group_id, text (same semantics and budget policy as text.v1), optional reply_to (object containing sender fingerprint then message_id UUID). Sender must be a member other than self and the intended local recipient must be a member. Group is an immutable namespace. The reply target must resolve within this group; unknown or deleted targets show placeholder and never resolve into a direct conversation or another group.
- **group.receipt.delivered.v1** and **group.receipt.read.v1**: group_id, for_message_id (UUID). Only for a group text whose actual intended recipient is the authenticated sender of the receipt, and original message author is the local identity. Read implies delivered, with existing preference and monotonic semantics.
- **group.control_ack.v1**: group_id, for_event_id (UUID). Confirms durable processing or durable staging of a valid invitation, decision or end. It does NOT signify group membership approval, successful activation or a text delivery. Accept only from an original intended control recipient and for the exact group/control event. No ACK of ACK, no receipts of receipts, no control ACK to malformed, unauthenticated, unauthorized or rejected unstaged events.

All events have independent random UUIDs except that one logical fan-out event retains the same UUID and immutable bytes for every recipient and retry. Timestamps are advisory and do not establish identity, consent, membership or expiry. No sender identity field on text is required; use authenticated E2EE metadata. Duplicate and conflict rules follow existing app event semantics, with group-specific semantic validation as well.

The group-control ACK reuses the durable receipt-intent pattern. It enables the existing outbound bounded retry policy for substantive control events without inventing an indefinite polling or retry protocol. When early events are durably staged, ACK means custody of that event, not application of its decision. Lost ACK may be re-armed on confirmed duplicates with existing suppression. ACK events themselves use existing receipt send/retry behavior, without waiting for a further application ACK.

Unknown group types must follow the existing unsupported authenticated application disposition, not render as direct text. Old clients continue to interoperate for direct messaging; the capability gate prevents intentional group sends to them. Preserve old fixtures and packet encoding byte for byte.

Coordinator must freeze these schemas, add canonical JSON fixtures and independent deterministic group ID vectors, and obtain a focused protocol review before interop use. If current codec/receipt infrastructure requires a different internal shape, preserve wire semantics and have the coordinator explicitly update this specification before changing externally visible bytes.

## 8. Active messaging and delivery

### 8.1 Admission and fan-out

Sending requires a locally active group, a valid local identity, at least one other member who has not left, all of those members still cryptographically trusted and unblocked, and a nonempty text fitting the actual protected packet budget for every intended recipient. Temporary lack of route does not make a member untrusted. Do not silently reduce membership when a route is unavailable. Members who left are not recipients.

Store a single logical outgoing message plus a fixed recipient set (all other members who have not left at that moment) and one independently tracked outbound intent per recipient atomically, before returning accepted to the UI. All recipients use the same protected application bytes and message UUID, with separate E2EE envelope IDs/ARQS packet IDs and independently captured relationship/route evidence. If preparation for one recipient fails after admission, retain its explicit failed/waiting state, not a second visible message. No network operations inside a database transaction. A route repair or explicit retry obeys the direct-message generation and resealing rules; no silent retargeting.

Reuse the accepted OUT policy for each intended recipient, including packet TTL, exact-request uncertain retry, persisted budgets, authenticated communication-triggered recovery, manual retry and evidence monotonicity. Apply the aggregate rate cap across direct and group traffic, not once per member or group. Group messages remain durable until each delivery is confirmed or abandoned; abandon one delivery does not imply abandonment of others. No global group retry loop, no server accepted result masquerading as group delivery. Existing policy may have changed: take its current authoritative defaults at implementation base, not historical values.

A server-accepted packet for B cannot satisfy C's outbox. Authenticated communication from B can trigger only B's eligible retries. A delivery/read receipt from B can settle only B's original delivery. Retrying failed recipients must not resend confirmed ones.

### 8.2 Reception

After ordinary E2EE authentication and route/contact gating, verify group membership, descriptor, group state, and sender-specific eligibility. Never create a group from text alone. A text received by a locally pending group may legitimately be sent by an already-active peer. Once its creator proposal is authenticated, the local user has approved and the sender's direct affirmative evidence is present (creator proposal counts), retain the text as bounded deferred custody until local activation; do not show it or send a delivery receipt yet.

If a text precedes proposal or sender vote, use the existing bounded deferred-custody machinery where safe and authenticated, keyed by group and sender; do not create visible history or send an application delivery receipt based on missing evidence. Local user consent remains required before any text becomes visible. Reprocess pending data on proposal, vote, activation and restart. No forwarding, soliciting missing history from peers, or auto-creating contacts. A text that was already on its way when its sender left may still be shown, without a receipt. If group setup ends, data expires or quota prevents custody, use the existing durable loss/rejection policy and user-visible diagnostics where applicable. Do not silently ACK and lose eligible content.

The existing IN atomic boundary remains mandatory: app acceptance/dedup, visible message and durable receipt intent commit together with E2EE acceptance/replay evidence, or use the already-verified custody/recovery seam. Do not ACK server custody before its required durable disposition. Do not mark group text delivered until committed accepted history (or proven committed duplicate). No app receipt for unauthenticated or rejected membership traffic. Uniform carrier ACK semantics remain unchanged.

### 8.3 Identity and ordering

Message identity is local identity + authenticated sender identity + logical UUID, consistent with existing dedup. The immutable payload includes group ID; same sender/UUID with different group or content is a conflict, never another message. Two different senders may use the same UUID without collision. Conversation-relative message/reply lookup includes sender identity; no lookup solely by UUID or incoming/outgoing direction in a group.

Store sender fingerprint permanently on history, along with local acceptance sequence and sender timestamp. Display chronological sender time with deterministic tie-breaking (sender fingerprint then UUID), using existing clock sanity/display policy and stable local ordering/pagination seams. A late arrival must not break paging, erase unseen messages or move read evidence backward. No claim of total ordering across devices. Use local accepted time for unread/notification scheduling, not an arbitrary remote timestamp. If current engine's durable paging is local order rather than sender time, preserve it and document/test the actual stable ordering strategy rather than changing direct-message ordering globally.

### 8.4 Delivery display

Maintain independent evidence for every fixed recipient: queued/sending, server accepted, peer accepted, read, waiting/failed or abandoned. Read implies delivered. Failure is separate from evidence and cannot downgrade confirmed delivery.

Group bubbles show a concise aggregate: e.g. "Delivered to 2 of 3", "Read by 1 of 3", "1 failed", or equivalent accessible indicators. Full delivered/read check styling is reserved for every intended recipient reaching that evidence level. A disabled read-receipt preference results in absent read evidence, not a forced read or inferred read from activity. Details expose one row per intended recipient with current label, evidence and actionable failure/retry status. The number of recipients of a sent message never shrinks, even if one is offline or later leaves. Show undelivered copies to someone who left as "Left before it arrived", with no retry.

## 9. Membership change, lifecycle and deletion

### 9.1 Immutable roster

Members can leave, but nobody can be added to an existing group and nobody can remove someone else. To change membership otherwise, create a new group with a fresh nonce and the chosen roster; establish unanimous consent again. Historical groups remain separate. Offer "Create new group with these members" to preselect known contacts, but require a fresh confirmation. New participants never receive old history automatically. No shared predecessor field or history merging is needed initially. Old recipients can keep or locally delete their copies.

### 9.2 Leaving

Any participant can explicitly leave, and the group continues for the rest. For the person leaving: persist local terminal state, stop new sends and unsent automatic text work, then durably schedule group.end.v1 with kind "leave" to every eligible other member. Already accepted relay packets may still arrive at their destinations; no remote recall or erasure promise. For those who receive it: record that the sender left, stop pending text work to that member only, show a line such as "Sam left" in the chat, and keep the group active. When no other member remains, the group becomes read-only. History is always preserved. Group-control delivery may continue after terminal state so the end itself can be delivered. Leaving must not revoke any shared E2EE relationship, remove an ARQS route, unlink other contacts or delete a server endpoint. Groups borrow existing trust and transport; they own neither.

If a peer cannot currently be contacted, keep bounded terminal notification work and show its pending/failed status where useful. Never send to a blocked/revoked identity merely to announce termination. No guarantee of simultaneous termination across devices.

### 9.3 Trust and route changes

- Missing/disconnected route, server switch, or an offline peer: retain group membership and history; use existing route recovery and per-recipient failure/retry rules. A temporary transport failure alone never forces group recreation or E2EE replacement.
- **Local user blocks or removes a member.** Warn first, naming the groups they will leave. If they confirm, they leave those groups: read-only locally, with "leave" sent to the members who are still eligible and never to the blocked person. Pending setups that include that person end with "cancel" if the local user had created or accepted them; otherwise they wait or can be declined. Never reveal the block or its reason. The blocked person is not told and may keep sending; the app refuses those messages. Unblocking does not rejoin a group.
- **A member's cryptographic identity is replaced**, for example after they reset their phone. Record the old identity as gone from the group on this device and keep the group with the others. The new identity is not a member. Including that person again needs a new group. The app must never substitute an identity by itself.
- If a relationship is temporarily unavailable rather than actually revoked, suspend affected work and report unavailable state instead of final closure. A verified repair that preserves the same pinned identity may resume eligible work under existing generation and explicit retry policy, not silently switch destinations.
- Local identity loss/reset: follow current app security lifecycle. No attempt to recover group membership under a different local identity automatically.

Enforce trust/group state/generation at admission, before sealing, after asynchronous operations and on final local acceptance. Ordering of lifecycle mutations and queue claims must prevent a stale worker from initiating new sends once blocking/closure is committed; acknowledge limits for a request already in flight. Concurrent leave, send, route repair, contact changes and inbound processing require targeted race tests.

### 9.4 Local deletion

Deleting an individual message or clearing group history is local only, with durable dedup/tombstones. Existing local deletion/abandon rules apply to pending outgoing work; do not use deletion to revoke trust or erase recipients' copies. A "delete group conversation" confirmation must distinguish clearing history from leaving and deleting local history. Retain group terminal/decision records essential to prevent old invitation resurrection, and retain enough receipt/event evidence to prevent duplicate work. Never implicitly leave merely because mute, search, archive or navigation closes a screen.

## 10. Persistence and integration seams

Coordinator owns modifications to shared Room schema, engine contract, wire model and existing task package interfaces. Inspect current schema and migrations before assigning code. Preserve installed one-to-one histories and credentials; do not reset or use destructive migration.

Conceptual storage (not mandated SQL names):

- Group descriptor: group ID unique, creator, nonce, fixed members, local conversation ID, state, creation/custody times, local deadline and optional local label.
- Membership: one row per group/fingerprint, local contact association when available, direct decision evidence, immutable expected member identity, and whether and how that member left. Keep evidence if contact is removed; no identity substitution by FK update.
- Durable pending/staged events and control receive/ACK mappings, subject to section 6 limits and existing custody policy.
- Group message: logical event reference, original group ID, authenticated sender, immutable payload or digest, ordering/history data.
- Recipient delivery: unique message/sender/recipient or control-event/recipient key, independent outbox/attempt/receipt mapping, retry and terminal state.
- Terminal/tombstone records and explicit local exit/closure reason, independent of the visible history.

Prefer extending existing conversation/message/outbox tables with properly constrained group associations; use new relationship tables where one-to-many is genuinely needed. Keep direct conversations single-contact; represent conversation kind explicitly, with mutually exclusive direct/group targets. If migration is simpler with separate group tables initially, provide a unified engine view without duplicating cryptography or transport implementation.

Reuse existing exact-byte WIRE, E2EE/Room shared transaction, OUT attempts and IN authenticated custody. Create group-specific application handlers and membership coordinator, not a second poller, ARQS client, scheduler, crypto engine, global event bus or framework. Do not independently change upstream libraries or dependency pins. No group-specific secrets require storage beyond ordinary application data; protect group history according to existing app-private, backup, logging and notification rules. Never log member lists, raw artifacts, plaintext, ciphertext, credentials or private identifiers in normal production diagnostics. Tests use synthetic data.

## 11. Engine/UI requirements

Evolve the Compose-facing contract under coordinator ownership. Do not expose database internals, packet IDs, keys or ciphertext to Compose. Provide explicit conversation kind, group details, member status, pending invitations, stable sender-qualified message keys, and per-recipient delivery summaries. Prefer extending present engine flows/actions with strongly typed group variants over another independent state store. ScenarioEngine must model group behavior for deterministic UI tests.

Required user journey:

1. In New chat, retain the original direct/pairing path and add a Create group action.
2. Member selection uses existing contacts with eligibility explanations, includes self implicitly, shows all proposed participants and the count. No invitation to unknown people.
3. Creation shows a durable setup screen with accepted/waiting/declined/expired/route-unavailable states, an optional group name, cancellation and explicit retry for eligible failures. Pending groups can be reopened after restart. Avoid fabricated online status.
4. Invitees get a single group invitation entry/notification per ID. Show creator, members resolved through local contacts and appropriate status; explicit Accept or Decline. When someone is not paired yet, show who, with a button to the ordinary pairing screen (section 5). Never pair automatically.
5. Activated group appears in the existing conversation list and message screen. Incoming messages display their sender identity label/avatar (existing local/contact policy), outgoing messages show per-recipient evidence, and replies identify author and target. Use native selectable text, existing composer, search, drafts, mute and accessibility patterns.
6. Group details display all members, full fingerprints through existing contact details, delivery info access, local rename, create-new-group, leave and clear/delete history. Members who left are shown as such.
7. Closed groups remain readable with a clear reason/state; no active composer. Suspended groups show recoverable trust/route status, not "deleted".

No mandatory UI redesign or speculative disabled controls for files/calls. If current binary attachment controls are exposed in direct chats, hide them for groups until a group attachment extension is accepted. Group notifications use existing privacy settings and group mute; delivery receipt behavior does not depend on opening the group or on mute.

## 12. Coordination and implementation sequencing

This document is a design handoff, not a worker claim. The coordinator creates a parent feature entry and bounded tasks in the authoritative task registry after inspecting the latest checkout. Use worktrees, narrow ownership, exact bases, independent reviews and normal publication per AGENTS.md. Do not alter unrelated current work or unblock existing release gates to accelerate groups. Gate feature availability and group1 advertisement off until integrated behavior is qualified.

Three jobs, each in a fresh session, each ending with a pushed branch and a short report:

1. **Foundation and membership.** Inspect the current messaging code. Freeze wire formats, group ID, engine contract and database migration. Build the codec, `group1` behind a feature gate, storage, creation, invitation, waiting to pair, votes, cancellation, expiry and restart recovery. No user text yet. Covers sections 4 to 7 and 10.
2. **Messages and lifecycle.** Sending to each member with separate delivery tracking and retries, receiving, held messages, receipts, replies, leaving, blocking, removal and identity replacement, with race and restart tests. Covers sections 8 and 9.
3. **Screens and full testing.** All of section 11, the acceptance matrix in section 13, migration from an installed older version, and a test build for the owner. Keep `group1` unadvertised in ordinary builds until the gate below passes.

The coordinator does the work itself. Kilo stays paused, and starting any Claude worker needs the owner's approval. Prefer small independently testable commits, and push each one. After job 3, Codex reviews file transfer and groups together, once. Fix what it finds that blocks release, then turn groups on. Release needs the owner's approval. Record actual validation and residual limitations, not only a pass count.

## 13. Acceptance matrix (minimum)

### Protocol and compatibility
- Known descriptor hash vector, permutations normalized at creator vs noncanonical inbound order rejected; wrong ID, creator/nonce, duplicate/invalid fingerprint, too few/many members, malformed and over-budget payloads, invalid reply references and unknown versions.
- Multiple groups with identical roster distinct IDs; different initiators/new nonce yield distinct IDs; direct conversation and old wire fixtures unchanged.
- Group1 capability missing/unknown/false/known, advertisement disabled before full support; old app continues direct messaging.

### Trust and group state
- Three real E2EE identities with all pairwise relationships; creator and each invitee approve; each client activates only with all direct votes.
- Missing peer relationship, blocked identity, revoked trust, missing capability, forged sender/member/creator, mismatched descriptor, false claim of another member's approval: never activate or silently pair. A missing pairing keeps the invitation waiting, and pairing the right fingerprint makes Accept available.
- Votes before invite, duplicate/out-of-order proposals/votes/ends, malicious contradictory decisions, one member declines, creator cancels, a member withdraws, a member leaves while another is still waiting for votes, expired setup, delayed packets after terminal state, replay after deletion.
- One recipient activates ahead of another; waiting recipient eventually accepts eligible held text or reports durable loss according to policy; cannot display before explicit local approval and group activation.
- Process termination between each transaction and send/ACK, repeated creation request, concurrent acceptance/decline, storage/clock failures and staged-data quotas.

### Delivery and custody
- Send one text to two or more recipients: one history row, distinct sealed deliveries and packet IDs, same protected logical UUID/content. Verify one recipient cannot decrypt another recipient's envelope under the existing library behavior.
- One offline peer, partial server acceptance, failed/uncertain send and expiry, retries only on affected recipients, durable per-recipient budget across restart, shared aggregate rate cap across groups/direct chats.
- Receipt from wrong member/nonmember, wrong group or unknown message, replay and out-of-order read/delivery with read disabled. No incorrect aggregate status.
- Identical sender+UUID content replay in same group is idempotent; same sender+UUID with changed content or group rejects; different senders' equal UUIDs remain distinct. Reply and history lookup cannot cross namespace.
- Rollback app persistence and receipt intent with E2EE acceptance; crash/reopen around custody ACK; bounded staging with explicit loss diagnostics. No silent drop of acknowledged eligible data.

### Lifecycle and UI
- One member of four leaves: the other three keep sending to each other and never to that member. Down to one member: read-only. Block and removal warn, then leave. A replaced identity never joins by itself.
- Block/remove/replace/leave while sends and inbound work are in flight; no stale new sends or resurrection of a group the user left; history preserved; terminal notifications still work for eligible peers.
- Route-only outage/repair/server change never replaces group trust; existing route safeguards; leaving or deleting group cannot revoke direct relationship/link or interrupt another group.
- New roster/new group leaves old history isolated; local group rename/mute/delete not transmitted as identity or membership change.
- Group creation/invitation/activation UI, persisted pending states, local label updates, sender-qualified reply selection, partial delivery details, search, pagination, accessibility, notifications/preview privacy, and legacy direct UI.

### Final gate
Run the current documented offline full test/build command with pinned Maven checksums and correct JDK/SDK. Historical command shape is:

```bash
./gradlew --offline --no-daemon --max-workers=1 -ParqsMaven="$CHAT_MAVEN" --rerun-tasks :contract:test :core:test :android-runtime:testDebugUnitTest :app:assembleDebug
```

Use actual current tasks if changed. Report counts, failures, skips and build outcome; do not claim device or real server coverage from JVM tests. Exercise actual Room migration from an installed prior schema, including preserved direct histories and pending outbox. Use at least three independent test identities for multi-party engine validation, and at least three independent app installations/accounts on physical devices or explicitly approved emulator/device combinations for end-to-end group qualification. Test real authorized ARQS routing, offline member, app restart, group rejection/leave, no unexpected new links and cleanup of disposable identities/queued packets with the existing inventory policy. Preserve the owner's existing data, device-screen rules and test-server resource boundaries.

Record separate development acceptance, independent security/durability findings, interoperability and release readiness. Existing app release blockers remain independently applicable.

## 14. Future extensions

- Group files and voice messages: reuse the same immutable descriptor, author-qualified event IDs and per-recipient delivery state. Existing binary file frames currently assume direct conversations; add explicit authenticated group context and transfer accounting before enabling group attachments. Respect the no-compression/no-resizing product rule and actual packet/storage budgets. Do not ship an attachment feature that silently sends a direct file as group content.
- TACR/chunked transfer: design separately, preserve pairwise authorization and per-recipient custody without storing unnecessary duplicate plaintext copies.
- LAN/Bluetooth/multiple servers: carry the same group payload semantics and authenticated identities over another verified transport. Routing changes must not change the descriptor.
- Mutable groups or efficient shared encryption: independently specified future protocols with membership epochs, removal semantics and key management if needed. Do not retrofit a group shared secret to this initial protocol casually.
- Real-time voice/video: separate feature. Pairwise audio in a three-member group produces six directed streams when all speak; ARQS queued delivery is not a low-latency media transport. No real-time guarantee in this design.

## 15. Non-goals and user-visible guarantees

The app can guarantee its own cryptographic validation, independent recipient encryption, local member consent checks, authenticated local evidence and durable behavior within documented limits, once implemented and validated. It cannot guarantee real-world identity without the user's trust decision, universal receipt, simultaneous group activation/termination, shared history consistency, availability, secrecy from a participating recipient or a metadata-invisible relay. Communicate these limitations plainly; do not invent programmatic proof of human trust or consensus.

Initial decisions deliberately favor simplicity and reuse: small rosters fixed at creation, a fresh ID for each creation, direct votes, a suggested starting name with local renaming, bounded setup, per-recipient retries, groups that shrink but never grow, and no history forwarding. The coordinator may refine internal storage/implementation details; changes to wire semantics, consent requirements, privacy, durability guarantees or user-visible scope require explicit review and documentation.

## 16. Implementation record

This copy in the repository is the working version of the plan.

### Stage 3: foundation and membership (2026-12-29)

Base: `task/SECFIX` at `c03b796` (0.23.0). Branch: `task/GROUPS`. Not reviewed, not merged, no APK.

**Reference vector.** The group ID in section 4 was reproduced with `sha256sum` and by the code. A second vector, also computed with `sha256sum`, is in `GroupWireTest`.

**Frozen.** The seven wire types and field order of section 7 (`ChatCodec`, fixtures in `GroupWireTest`), the engine contract additions (`ChatEngine.kt`, `Command.kt`) and database version 6 (`MIGRATION_5_6`). Version 6 has not shipped, so stage 4 may still extend that migration.

**Where the plan and the code differ.** None of these changes a wire byte, consent, privacy or who receives a message.

| Plan | Code | What was done |
| --- | --- | --- |
| Section 2: database version 5 | Correct, but `ChatDatabase.VERSION` still said 4 (unused) | Now 6 |
| Section 5: routes may be missing | The outbox cannot hold an item for a contact without a route | `group_outbound` records what is owed; the outbox takes it when a route exists |
| Section 10: prefer extending conversation tables | `conversation` belongs to exactly one contact | Separate group tables |
| `member_names`: at most 128 bytes each | A published name may be 256 bytes | Longer names are shortened in the invitation |
| Section 6.4: refuse excess safely | Replay protection consumes a refused envelope; it is not offered again | Counted in `Diagnostics.refusedGroupEvents`; the sender's setup expires |
| `group.end.v1` carries no descriptor | An end may arrive before the proposal | Stored as an early event and checked against the roster when the proposal arrives |

The three added protected fields (`kind`, `name`, `member_names`) work as written.

**Internal choices.** Besides the limits of section 6.4: at most 8 early group IDs from one sender, and 32 remembered control events per member and group. An event nobody acknowledges is given up after 14 days. Nothing but an acknowledgement is sent to a contact that has not advertised `group1`.

**Gate.** `RuntimeDependencies.groups` is false, and nothing in the app sets it. While false, `group1` is not advertised, group commands are refused and received group events have no effect. Stage 5 adds the switch for the test build.

**Upgrade check.** On the Android 11 emulator the stage 3 debug build was installed over 0.23.0: schema 5 became 6, the integrity check passed and the group tables were added. That installation had never been set up, so keeping existing rows is covered only by `MigrationTest`.

**Left for stage 4.**

- Messages, receipts, replies and per-recipient delivery. Received `group.text.v1` and group receipts have no effect yet.
- `LeaveGroup` (refused as unsupported), and section 9.3: warnings and ends on block or removal, identity replacement. A blocked or untrusted member already stops activation and is sent nothing.
- Groups of a replaced local identity are kept in the database but not shown.
- Message identity: an outgoing group message needs one history row for several recipients, while `message` is keyed by recipient, sender and ID.

**Left for stage 5.** Screens, invitation notifications, `ScenarioEngine` and demo group behaviour, the test-build switch, and an update on a real device over an installation with history and queued messages.

**Limitations.** Records of control events are kept like message deduplication records and are not pruned. Clock handling was changed after this stage; see below.

### Stage 4: messages and lifecycle (2026-12-29)

Branch: `task/GROUPS`, after stage 3. Not reviewed, not merged, no APK. Groups are still off.

**What works, through the engine only.** Sending with one delivery per member, receiving, held texts, delivery and read receipts, replies, drafts, search, mute, local deletion, leaving, and the effects of block, removal and identity replacement. No screens yet.

**How it is built.**

- Group messages are rows of `message`, so history, search, deletion records and duplicate handling are the direct ones. `group_message` adds the quoted author and, only while a copy still has no outbox item, the bytes. `group_delivery` holds one row for each intended recipient.
- Each copy is an ordinary outbox item on the direct conversation with that member. Retries, packet lifetime, early resend, the rate cap and confirmation rules are therefore the direct ones.
- Database version 6 was extended: `group_message`, `group_delivery` and `group_event.isText`. A version 6 installed from the stage 3 build cannot be updated in place; no such build was given out.

**Choices where the plan left room, or differs from the code.** None changes a wire byte, consent or who receives a message.

- Paging stays in local arrival order, as for direct messages (section 8.3 allows this). Sender time is not used to reorder.
- Held texts are kept in the group tables, not in the deferred-custody machinery: at most 32 from one sender for one group, 128 and 1 MiB in all, for 7 days. Excess, expiry and an ended setup are counted in `Diagnostics.refusedGroupEvents`, except after the user declines.
- A copy that cannot be sent because there is no route to that member fails and waits for the user's retry, as a direct message would be refused. A missing link or an offline member is waited out.
- A block or removal is committed first and the groups are left right after. If the process dies in between, the next maintenance pass does it.
- When no other member remains the group stays `Active` with `canSend` false.

**Left for stage 5.** As listed under stage 3, and:

- Screens for all of the above, including the aggregate delivery line (from `Message.deliveries`), the "left the group" line (`Message.notice`), and the warning naming the groups a block or removal will leave.
- Notifications for group messages. Group conversations are skipped by the message notifications now; lines with a `notice` must not notify.
- Deciding how a finished group is taken off the conversation list. Clearing its history leaves the entry.
- Showing whether a "leave" or "cancel" notice has reached the others.

**Limitations.** Only Robolectric tests with a simulated relay. Nothing was run between real devices.

### Stage 5: screens and device testing (2026-12-29)

Branch: `task/GROUPS`. Not reviewed, not merged. Groups are on only in a build made with `-Pgroups` (see the build instructions).

**Added.** Group screens (new group, chat, details), group rows in the chat list and in search, warnings before block or removal, notifications for invitations and group messages, deleting a finished group from the list, and stopping playback when the app is swiped away.

**Real devices (Galaxy S7, Android 8; Tab S6, Android 12; Galaxy S21, Android 14), each paired with the other two.** Group creation, acceptance by both invitees, activation, messages from all three, a reply, delivery and read status per member, a message to a member whose app was not running, leaving, and messages afterwards. All passed. The playback tests, including swipe-away while playing and while paused, passed on all three. Test contacts and groups were removed; the tablet kept its one earlier contact.

**Not tested on devices.** The screens were exercised only by the Robolectric tests; the device steps drive the engine. More than three members, block or removal inside a group, and identity replacement are covered only by the simulated relay.

### After stage 6: test build 0.25.1 (2026-12-29, `ed2695c`)

The device run of the final build found that after two people remove each other and pair again, the queued own-name item kept the removed contact's conversation. Its path was refused, so neither name nor features arrived again, and groups stayed unavailable. The item now moves to the new conversation. Devices that held such items recovered after an in-place update. The whole three device group run then passed, including the group screens on the S7 and S21.

### Corrections after Codex's review of 0.25.1 (2026-12-29, 0.25.2)

Decisions made later now apply to work prepared earlier. The outbox asks, at the last step before preparing a packet, whether the item may still go (`OutboundStore.dispatch`): nothing of a group is sent while groups are switched off (it is kept), and no copy or receipt goes to a member who left, or in a group that ended. A request already handed to the network may finish.

- A message is marked read by its row, since two members can use the same message ID.
- A vote or held text past its seven days is not used even if no upkeep ran.
- The per-member event limit does not stop the leave, decline or cancel that ends that member's part.
- A second, different text with the ID of a held one is ignored.
- **Wall clock.** Nothing is expired for good while the wall clock has moved against the time the device has been running (`ClockGuard`), until it has stayed so for a day or moved back.

**Known limits.**
- A text already on its way when its sender left may still be shown, without a receipt (§8.2).
- A clock that is already wrong when the device starts is not noticed. A change of more than 15 minutes, including a correction, delays expiry by up to a day.
- A member running 0.25.1 can still send a read receipt for a file it has only been offered; the sender shows it as read once the file has arrived.
- A download paused because storage ran out is shown as paused and is resumed by the user.
- A linked contact with a modified client can block an inbox (finding 8). The app reports it and loses nothing, but only a server change removes it. The owner accepted this for the first release; it is on the ARQS backlog.
- Not addressed: Codex findings 1 and 18, the remainder of 24, and lifetime limits on repeated chunks.

**Tested (test build 0.25.2, `62893fe`).** 911 tests with groups on and again with groups off (1 skipped, the live NetQ test). S7, S21 and Tab S6 updated in place from 0.25.1 against the live server: the three-device group test, a 40 MiB file paused and resumed, one cancelled and one stopped by a block. Not reviewed or merged.

### Corrections after Codex's check of 0.25.2 (0.26.0)

- A receipt for a group message that was deleted here is still recognized as the group's, through the deletion record. It is held while groups are off, and says which group it belongs to when they are on.
- A doubt about the wall clock outlasts a restart of the device; the clock must then stay settled for a day. A clock that goes wrong while the device is off is still not noticed.
- The inbox is reported as stuck only after the same single delivery failed three times in a row.
