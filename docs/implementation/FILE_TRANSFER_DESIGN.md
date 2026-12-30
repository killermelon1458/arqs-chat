# File transfer design

**Date:** 2026-12-25. **Status:** implemented since 0.6.0 and changed several times since, above all by 1 MB packets (0.26.0). This is the original design; the [changelog](../../CHANGELOG.md) has the later changes.

**Sources:** Agent Exchange `followups/2026-12-24-owner-test-feedback-and-file-transfer.md` part B (`5e9f171`), amended and overridden by `2026-12-25-file-size-limits-and-pictures.md` (`6d06983`) and the owner's later removal of the total test traffic cap. Code at `8cbf49c`. Dependencies: ARQS `471ddc7e0ecd86b745294072cc308d239f19f47d`, E2EE `8c83d1ae19816c28aa39c059b15addfeae95ae92`, TACR `v0.1.0-alpha.2`.

## 1. Summary

- No fixed file size. One calculation derives every limit from the packet limit, exact overhead, TACR's `Capacity` functions, memory and free storage.
- A file that fits one packet travels in one E2EE envelope. Anything larger uses TACR, one TACR frame per envelope.
- Every frame and all file metadata are sealed with the existing E2EE library for the verified contact. Chunks are read, sealed and sent one at a time.
- The receiver drives the flow with a small request window, so the server never holds more than a few megabytes per receiver and text stays responsive.
- File logic sits above a small packet port, not above ARQS.

## 2. TACR dependency

| Item | Value |
| --- | --- |
| Repository | `https://github.com/killermelon1458/tacr` (public) |
| Revision | tag `v0.1.0-alpha.2`, commit `2212f446a8f1f0f892ca005c1cae2a39f7fe67df`, prerelease |
| Artifact | `tacr:tacr-kotlin:0.1.0-alpha.2`, Java 8 bytecode, depends only on `kotlin-stdlib` 2.2.10 |
| License | Apache-2.0 |
| Checkout | None under `$HOME/git` on Gateway. The owner's source checkout is on obtuse. `$HOME/tacr-bench` on Gateway holds only a benchmark that uses the same jar. |

SHA-256 of the published release assets, downloaded and checked on 2026-12-25 against the release's `SHA256SUMS` and GitHub's asset digests:

```
546e8411695e685211d3d8d04952ada465b5d1e3ad008b0ee3ed83a2e5aefbba  tacr-kotlin-0.1.0-alpha.2-maven-repo.tar.gz
88d6bc2d36958df667860e198ed2e2d84833a9c68b73dfa3f0fefd7a40546e73  tacr-kotlin-0.1.0-alpha.2.jar
95ec058f6a9756b4e7aa00a89426a671a2cf81c8cf3fdbdb92bcede202314529  tacr-kotlin-0.1.0-alpha.2.pom
d8ac887a92393e79e8cc93ce0ca008a13e85135c910b868dbc5bc6c23c1cce3b  tacr-kotlin-0.1.0-alpha.2.module
e871820e5094bcbe2c281f34cb3748a6852d963960c7d20236c06d4e9948f395  tacr-kotlin-0.1.0-alpha.2-sources.jar
```

**Pinning, the same way as ARQS and E2EE.** Download the release tarball, verify it, and copy its `repo/tacr/` tree into `$CHAT_MAVEN/tacr/`. Commit `gradle/tacr-artifacts.sha256` (jar, pom, module) and check it with `sha256sum -c` in the build instructions. Add `includeGroup("tacr")` to the existing `exclusiveContent` repository in `settings.gradle.kts`, and refresh dependency locks. Never copy TACR source into this repository or build from a TACR checkout. The library is used read-only.

### Library problems to report

1. **Lost failure events in `poll()`.** `nextData` builds a local event list and drops it, so `SOURCE_CHANGED`, fatal I/O or an I/O pause found while sending is never returned. The app must read `status(key)` after every `poll()` for a sender. `resume()` also discards its events.
2. `cancel` and `expire` send nothing to the peer (documented). The app needs its own cancel event.
3. Pending offers do not survive a restart (documented). The app keeps its own offer record.
4. `FileDestination.create` makes a sparse file and reserves no space. A free-space check at accept time guarantees nothing.
5. Prerelease, unfrozen wire format, never verified on Android (stated by TACR). Android qualification is part of stage 2.

None blocks the design.

## 3. Versioned content and old builds

Control events use the existing strict JSON codec (`v: 1`) with new types:

| Type | Content | Direction |
| --- | --- | --- |
| `file.offer.v1` | `transfer_id`, `name`, `media_type`, `size` (decimal Long) | sender |
| `file.accept.v1` | `transfer_id`, `max_frame` (largest TACR frame the receiver will take) | receiver |
| `file.cancel.v1` | `transfer_id`, `reason` (closed set) | either |

File bytes use a binary application payload, to avoid a second Base64 layer:

```
00 41 43 46   magic "\0ACF"
01            frame version
kk            kind: 01 single-packet file, 02 TACR frame
kind 01:      u16 metadata length, metadata JSON (transfer_id, name, media_type, size, sha256, created_at, purpose), file bytes
kind 02:      one TACR frame (its 16-byte transfer ID is the app transfer_id)
```

Parsing is strict: unknown version or kind, lengths that do not match, or extra bytes are rejected. `transfer_id` is a canonical random UUID, and is also the history message ID. A record is scoped by local identity, authenticated sender and relationship, never by the ID alone.

**Older builds** (protocol as of `8cbf49c`) reject all of these cleanly. New JSON types decode as `Unsupported`, binary frames as `Invalid`. Both paths commit the replay record, acknowledge the packet and change nothing. No receipt is sent. Only builds containing stage 1 can exchange single-packet files, and only builds containing stage 2 can exchange larger files.

**Capability.** `profile.v1` gains an ignorable field `features: ["file1", "tacr1", "avatar1"]`, which old builds ignore. The send control is enabled only for contacts that advertised the feature.

- Features are stored per contact identity from any authenticated profile, **also when the name decision is `NoOp` or `Stale`**.
- After an upgrade, each new build sends its profile under a bumped own revision. When features are **first learned** from a contact, it bumps the revision and sends its own profile again, because that contact may have ignored the earlier one while still on an old build. This happens once per contact identity, so two new builds cannot loop.
- `profile.v1` requires a non-empty name. With no own name set, the same list is sent as a `features.v1` control event instead, which old builds ignore. No placeholder name is invented.

## 4. Limits: one calculation

One class, `FileLimits`, in the file module. Inputs:

1. **Packet limit** `L`. A `PacketLimitSource` with the named default `262_144`, replaceable by a server-reported value ([proposal](../technical/ARQS_LIMITS_PROPOSAL.md)). No probing.
2. **Exact overhead** (below).
3. TACR `Capacity.maxChunks`, `maxObjectLength(B, C)` and `fits`. The formula is never copied.
4. Memory budget (largest frame and chunk count this device will handle).
5. Free storage minus the reserve, on the receiver, and on the sender if it must copy the source.

It returns the limit and which input caused it. Sizes are `Long` everywhere.

### Exact overhead

ARQS counts `len(json)` of compact `{"headers":H,"body":b64,"data":{},"meta":{}}` in UTF-8 and rejects only values above `L` (`payload_size_bytes`, `send_packet`). With our six required headers and an empty body this is `J = 231`. The body is `4 * ceil(E / 3)` characters for an envelope of `E` bytes.

For an application payload of `P` bytes (`P >= 65536`), the pinned E2EE encoding with context `us.voidpoint.arqs.chat` gives:

| Layer | Size |
| --- | --- |
| inner CBOR message (9 fields, 4 IDs, context, profile) | `P + 183` |
| COSE_Sign1 with Ed25519 signature | `P + 261` |
| HPKE `enc` (32) and tag (16) | `P + 309` |
| outer envelope (version, profile, recipient ID) | `E = P + 367` |

CBOR length heads are 2 bytes shorter below 65,536, so the code computes them rather than using the constant. A test must seal real payloads with the pinned library at the boundaries and require that `E` and the serialized packet equal the formula. A library or context change then fails the build instead of shifting the limit silently.

Derived values:

- `Pmax` = largest `P` with `231 + 4 * ceil(E(P) / 3) <= L`
- **single-packet file limit** = `Pmax - 8 - metadata length` (depends on the actual name and type)
- **TACR frame budget** `B = Pmax - 6`, chunk size `C = B - 36`
- **TACR file limit** = `maxObjectLength(B, C)`

| `L` | `Pmax` (accounted bytes) | single packet, before metadata | `B` | `C` | max chunks | largest file |
| --- | --- | --- | --- | --- | --- | --- |
| 262,144 | 196,067 (262,143) | 196,059 | 196,061 | 196,025 | 6,124 | 1,200,457,100 (1.2 GB) |
| 1,048,576 | 785,891 (1,048,575) | 785,883 | 785,885 | 785,849 | 24,556 | 19,297,308,044 (19.3 GB) |
| 7,600,000 | 5,699,459 (7,599,999) | 5,699,451 | 5,699,453 | 5,699,417 | 178,105 | 1.015 TB |

These are calculated from the pinned sources, not yet measured. They match the estimates in the amendment. The 256 KiB limit is the source default; the deployed value is confirmed by the live single-byte boundary test.

**Defaults since 0.26.0:** packets of 1 MiB and 1,200 sends a minute. The live server took a packet of 1,048,576 accounted bytes and refused one of 1,048,577 (2026-12-29).

What a file is cut into is fixed once the other side has accepted it, so the size is settled first. Before the first file that needs it, the sender submits one packet of padding at the size wanted. It is an ordinary sealed transfer frame that the receiving engine ignores, and it expires after a minute. The answer is kept across restarts:

- **Taken:** that size is used from then on.
- **Refused:** 256 KiB is used, and the larger size is tried again after a week or when the setting changes.
- **No answer within 10 seconds, or mobile data:** 256 KiB for this file. Tried again with a file at least 10 minutes later.

If a server lowers its limit later, a transfer cut for the old size is offered again as a new message, and a file refused as a single packet is sent again in pieces. In both cases the other person may have to accept again. A transfer keeps its chunk size across an app update.

What is queued at the server ahead of a text is bounded in bytes, not in chunks: the first request is for at most 24 MB, and after that for what arrived in the last 8 seconds, at least about 3 MB. So larger packets do not make a text wait longer on a slow link.

The receiver puts its own `max_frame` in `file.accept.v1`, and the sender uses `B = min(own B, max_frame)`. If that `B` cannot hold the file, the transfer fails with that reason before any hashing.

### Hidden limits to derive or remove

| Limit | Today | Change |
| --- | --- | --- |
| TACR `EngineLimits` | 1 MiB frame, 8 GiB object, 16 GiB receive, 2^20 chunks, 256 MiB metadata | frame, chunks and metadata from the memory budget; object length unbounded in the engine and gated by the storage check at accept; receive storage from free space. Lowering object or frame limits pauses active transfers, so they are not tied to free space. |
| E2EE `maxPayloadBytes` | 1,048,576 | memory budget, never below 1 MiB |
| `InboundLimits.maxEnvelopeBytes` | 262,144 | memory budget, not the local packet setting, so a sender with a newer limit is not refused. Above the memory budget: reject with a local reason. |
| Inbound codec `CodecLimits` | 262,144 | same budget for binary frames; JSON events keep 262,144 |
| Inbox batch | 200 | `min(200, response cap / (packet limit + 1 KiB))`; the dispatcher already shrinks on `Oversize` |
| ARQS client response cap | 64 MiB | set from the budget, at least one packet of the largest accepted size |
| ARQS client call timeout | 30 s | scale with packet size for file sends |
| SQLite cursor window (about 2 MB) | envelopes in outbox and custody rows | no file frame in a database row. Larger held envelopes go to files. Envelopes above the row-safe size are not offered to E2EE deferral. |
| `Int` sizes | | `Long` for size, offset, progress. TACR chunk indexes are `Int`, checked. |
| Server queue | 1 GiB per endpoint, 5 GiB per node | irrelevant with the window |
| `OutboundPolicy.maxPayloadBytes` | 131,072 | bounds JSON events only. File payloads are admitted against `FileLimits`; a test proves a file above 131,072 passes. |
| Held custody | 1 MiB per relationship, 8 MiB total | at 256 KiB about 5 single-packet files per contact; derive from the packet limit so that at least the 4-file cap fits, within a fixed memory and disk bound |
| Proxy request body (Cloudflare) | not verified | about 100 MB on common plans. Only matters far above 7.6 MB packets. |

## 5. Sending, receiving and priority

**Module boundary.**

- `:files` (new, pure Kotlin/JVM, depends on `:core` and `tacr-kotlin`): frame codec, `FileLimits`, transfer state machine, window and pacing. It sees only the ports `FilePacketChannel` (maximum payload, send sealed-to-contact bytes, result), `FileRecords`, `FileStore` and a clock. No ARQS, E2EE or Android types.
- `:core`: the three JSON control types.
- `:android-runtime`: the channel adapter (seal with `ChatE2ee`, submit with `TransportPort`), Room records, `StorageResolver` over app files and content URIs, lifecycle hooks.
- `:app`: picker, progress, download, export.

`:contract:test` and `:core:test` stay runnable without library inputs.

**Single packet: sending.** The existing outbox engine fits and is reused, so there is no second state machine. A file is an outgoing history message (`contentType = file.v1`) with an outbox item of kind `Message`. The protected payload (kind 01 frame, with `created_at` fixed at first encoding) is the item payload.

| Needed | Provided by |
| --- | --- |
| persisted packet ID, TTL, retry count and deadline | `outbox_attempt` rows |
| pinned recipient, relationship, route and generation | the item; checked against `path()` in `prepare()` before **every** submit |
| no retargeting | a mismatch stops the item. Only a manual **Retry** repins, and only towards the same recipient identity |
| resend | the same envelope under its packet ID, or a new packet ID after expiry or for a limited early resend. A reseal (relationship change by manual retry) protects the byte-identical payload; HPKE randomness means the envelope itself differs |
| horizon, post-expiry, `ConfirmationUnknown`, manual Retry | existing policy |
| delivered and read | existing receipts for `transfer_id` |

Changes needed in `core/outbound` and its Room adapter:

- an admission call that takes prepared file bytes instead of text, and a content type on the outgoing message;
- the adapter keeps file payloads and sealed envelopes in files, with a random local name in the blob column, so no large row is written. They are deleted when the item becomes `Terminal`;
- block, disconnect, remove and replacement mark every unreceipted file `Failed` at once, not when it next falls due;
- `file.cancel.v1` from the recipient stops the item as `Failed` with its reason. A manual Retry after such a refusal **reseals** and uses a new packet ID, because repeating the old envelope would be a replay duplicate and deliver nothing;
- due text, receipts and control events are submitted before due files.

**Cap.** At most 4 unreceipted single-packet files per contact are in flight (queued, sending, waiting or accepted by the server without a receipt). Further picks are refused with a reason until one is receipted, fails or is cancelled. Every file submission, first or repeated, is charged to the file share of the device send budget, and waits when that is used up.

**Single packet: receiving.** Same admission and dispositions as text, on live delivery and on deferred and held reprocessing (section 6). The history row and file record commit in the acceptance transaction, and the delivery receipt is armed there.

**TACR transfer.**

1. Sender sends `file.offer.v1` through the outbox. Nothing is hashed or sealed yet.
2. Receiver stores the offer. Larger files wait for **Download**, which shows size and available space, then sends `file.accept.v1`.
3. Sender calls `send(context = relationshipId hex, sourceRef, C, B, transferId)`. The 64-character context is exactly TACR's maximum. It runs `work()` to hash, and sends the MANIFEST.
4. Receiver accepts the MANIFEST only if a record it has already accepted matches the sender, relationship, `transfer_id` and `size`. Otherwise it rejects. It calls `accept(offer, ref, requestMissing = false)`.
5. Receiver requests a window: `retry(key, indexes)` with the next holes. The sender sends exactly those, one `poll()` at a time.
6. When half the window has arrived, the receiver requests the next half. A new selection **replaces** an unsent one in the engine, so the pump polls the request out before choosing again.
7. TACR verifies the whole SHA-256, sends COMPLETE, and the sender answers COMPLETE_ACK. Only VERIFIED is shown as received. The sender shows delivered only on COMPLETE.

**Sealing (TACR).** One frame is polled, sealed, submitted and dropped. Nothing is sealed ahead or persisted. The sealed packet is held in memory and retried with the same packet ID on a transient failure or 429. If the process dies, the receiver's next request recreates it. Chunk packets use a 24-hour TTL. Control events use the normal TTL.

**Window.** 16 outstanding chunks per receiving device in total, shared by all transfers and senders, fewer if the memory or packet size requires (target at most 4 MB in flight, at least 2 chunks). So the server holds about 4 MB per receiver, an offline receiver stops the flow, and file frames cannot fill the 200-delivery batch (IN-R2). Missing chunks are requested again after a timeout with backoff (30 s up to 1 h). A duplicate is harmless.

**TACR frames are never retained.** A kind 02 frame for an unknown, cancelled or finished transfer, or from a blocked, unpublished or mismatched sender, is acknowledged and dropped. It never enters held custody and never stays on the server; the receiver asks again for what it lacks. Frames of a finished transfer still reach the engine first, so a lost COMPLETE_ACK is answered. This needs an explicit branch in `InboundAcceptor`. It applies to **kind 02 only**: single-packet files are not re-requested and follow the text rules.

**Server 409.** ARQS uses 409 both for a queue or storage cap and for a packet-ID conflict, told apart only by the detail text. The transport currently maps every 409 to `Conflict`, which is terminal. It must report the reason: a cap is backoff and retry, a conflict stays terminal.

**Priority.**

- Text, receipts, profile and file control events keep the existing outbox. The file pump sends only when no outbox item is due, and does not hold the outbound lock while sending.
- One send budget per device covers everything, because the server counts per node: default 600 per 60 s. File frames may use at most 480 of them (configured share, not a server change). Requests count too, about one per eight chunks.
- On 429 the file pump stops for the window. Text is not delayed by it.
- A text message queued behind a full window waits for at most 16 chunk packets.
- Up to 4 concurrent chunk submissions and chunk acknowledgements are allowed, each after its durability point, so round-trip time does not set the speed.

Expected ceiling at 256 KiB: `480 * 196,025 / 60` = 1.57 MB/s (13 minutes for 1.2 GB), 1.96 MB/s with the whole allowance. At 1 MiB: 6.3 MB/s. Measured speed will be lower if disk barriers or the network are slower, and is to be reported.

## 6. Acceptance, custody and replay

`open()` authenticates, then `acceptVerified()` with the same admission check as text. A control event applies its database change inside that transaction; engine and file effects follow from database state and are repeated at startup.

**Single-packet files (kind 01) follow the text dispositions exactly**, through the same code, including `reprocessDeferred()` for engine-deferred and app-held envelopes:

| Condition | Disposition |
| --- | --- |
| paired sender without a published contact | app-held custody; if a bound refuses it, a recorded loss |
| pairing not yet complete | engine deferral |
| contact unverified, route missing or pending, repair window | retain on the server |
| route since replaced | refuse and record the loss |
| blocked or removed contact | permanent reject |
| user-disconnected route, or a route that was never this contact's | permanent reject, as text does today |
| transient storage failure | retain |

**Writing the file.** Create a new file with a random local name, exclusively, write it, `fsync` it and its directory, and record that name. The peer's `transfer_id` never names a file, and nothing is renamed over an existing file. The new file is deleted unless the history insert returns `Inserted` and the transaction commits (so on `Duplicate`, `Conflict`, `Tombstoned`, rollback or replay conflict). The one other case that keeps it: the same message exists as a refused "not enough space" row and a resealed copy now fills it, in one transaction.

**Storage full or quota reached** is a final answer, not a retry. In the acceptance transaction, insert a failed history row "not enough space", arm **no** delivery receipt, and queue `file.cancel.v1`; then acknowledge. A redelivery of that envelope arms no receipt and at most repeats the cancel, rate-limited. `ENOSPC` while writing is this case. Retain is only for transient I/O, including a database that cannot commit at all.

**Duplicates.** A duplicate of a received file re-arms its delivery receipt, under the same suppression window as text (`recoverDuplicate` today handles only text).

**TACR frames (kind 02)** are given to the engine after acceptance, on both `ACCEPTED` and `DUPLICATE`, because the process may have died between the two. TACR ignores repeats. Then acknowledge. A lost chunk is requested again, so TACR's durable bitmap, not the server, is the source of truth.

**Replay state growth.** The pinned library stores one replay record for every accepted envelope and offers no pruning. A chunk costs about one record (roughly 300 bytes with its index, not yet measured): about 2 MB for 1.2 GB at 256 KiB, 7 MB for 19 GB at 1 MiB, 53 MB for 1 TB. It grows for the life of the relationship, plus one database transaction per chunk. The design keeps `acceptVerified` for every frame, since skipping it would break the library's custody contract and the protocol's "replay acceptance and dedup are both necessary". The stage 2 test measures database size and time per chunk. See decision D1.

## 7. Restart, resume, cancel

**Restart.** The transfer record (app database) and TACR's `FileStateStore` are both durable. Startup reconciles them: an app record without an engine transfer is restarted or failed; an engine transfer without an app record is cancelled and purged; unreferenced files are deleted. Android kills processes without `close()`, so receivers re-read validated chunks before resuming (default `restoreIntegrity`, not overridden). The app runs `work()` to completion, then requests the holes. A restarted sender has no pending requests and waits for the receiver's next one; the receiver re-requests on reconnect. A sender still hashing resumes hashing.

A transfer with no progress for 7 days expires with a clear reason. On the receiver, progress is `progressSequence`, so junk frames cannot keep it alive. A sender's `progressSequence` moves only on phase changes, so the sender also counts a valid request for a not-yet-requested chunk as progress, and derives its progress bar the same way. Terminal TACR records are purged after 7 days, and before TACR's 4,096-record limit.

**Source file.** Chosen with `ACTION_OPEN_DOCUMENT`, keeping a persistable read permission, and read by position through its file descriptor. No copy. If the provider gives no seekable descriptor or no persistable permission (for example a share intent), copy once into app storage after checking space, and delete the copy at the end. A missing, shortened or changed source fails the transfer with that reason. TACR's per-chunk CRC detects changed content.

**Limits on a peer (stage 2).** Per contact: refusals and cancel replies are rate-limited (10 a minute), cancel tombstones are capped (100, 7 days) and offers are capped as in section 8. The sender limits what a receiver can make it resend: a chunk at most 8 times, at most twice the chunk count in resends per transfer, then the transfer fails; repeated MANIFEST and COMPLETE_ACK replies are spaced by backoff.

**Cancel** from either side: cancel or expire the TACR key, queue `file.cancel.v1`, delete the partial file, release the source permission or copy, keep a history row saying who cancelled. A cancel that arrives before its offer records a tombstone so the offer does not appear. Chunks already on the server are acknowledged and dropped.

| Event | Effect on transfers | Completed files |
| --- | --- | --- |
| Block | cancel both directions, send nothing to the blocked contact, delete partials and offers | kept with history |
| Unblock | nothing resumes | kept |
| Disconnect route | pause; resume if the same relationship gets a route again, else expire | kept |
| Identity replacement or re-pair | cancel, bound to the old relationship | kept |
| Remove contact | cancel, delete partials | deleted if history is deleted |
| Delete message or conversation | cancel | deleted |
| Identity reset | cancel all, delete TACR state and partials | kept with history |

**Erase atomicity.** The history row, tombstone, file record and a cleanup job naming the local files change in one transaction. Files are deleted only after it commits, by the job, so a crash leaves neither a row without its file nor a permanent orphan.

**Orphan sweep.** The sweep must not delete a file that is being written and not yet referenced. Writers register the name under the same lock the sweep takes (or the sweep runs before receiving starts and afterwards skips registered names).

## 8. Storage

- Reserve: the larger of 1 GiB and 5 percent of the volume (decision D3). Usable space comes from `StorageManager.getAllocatableBytes`.
- Before accept: `size + TACR state + replay estimate + reserve` must fit. All accepted and unfinished transfers are summed, since destinations are sparse.
- During: check again every 16 MB written. Below the reserve, stop requesting and pause with "not enough space". Partial data is kept, and **Resume** continues after space is freed. `ENOSPC` is a retryable I/O pause, never a success.
- Files live in `noBackupFilesDir/files/` under random local names held in the record, outside backup, never in database rows. Creating and deleting a file is followed by an `fsync` of the directory. They are protected by the app sandbox and device encryption like the message database, not by a second encryption layer.
- The destination is the final file, so receiving needs one copy. **Save to...** (`ACTION_CREATE_DOCUMENT`) makes a second one; check the target space where it can be known, and offer to remove the app copy after a successful, size-checked save.
- Bounds on an untrusted peer: at most 20 unanswered offers per contact and 100 in total, 4 active incoming transfers per contact and 8 in total. Excess offers are refused with `file.cancel.v1`. Single-packet files arrive automatically only while the reserve holds and within a byte quota of stored auto-accepted files: 100 MB per contact and 500 MB in total (adjustable constants). Deleting files frees quota.

## 9. Untrusted names, types and images

- On disk a file has a random local name. No peer string, including `transfer_id`, ever forms a path.
- Display and save-as names: take the last path component, remove control, format and bidirectional-override characters, trim dots and spaces, cap at 255 UTF-8 bytes, fall back to `file`. Show the extension clearly; the middle of a long name is shortened, not its end.
- `media_type` must match a plain `type/subtype` token pattern, else `application/octet-stream`. It is a hint.
- Nothing is opened, installed or handed to another app automatically. Export is only through the system picker.
- Inline images: PNG, JPEG and WebP identified from content, bounds decoded first, reject absurd dimensions (over 16,384 per side or 100 megapixels), subsample to the view, decode off the UI thread, one frame only, catch out-of-memory. Anything else shows name, size and type. Files are sent unchanged, including their metadata; the send screen says so for images.
- Notifications follow the existing preview setting.

## 10. Schema migration

Database version 1 to 2 with an explicit additive `Migration`: a `file_transfer` table (scope, message ID, direction, method, state, reason, name, type, size, progress, source or file reference, relationship, timestamps), an `avatarRef` column for received pictures (stage 4) and a contact features column. File messages are ordinary `message` rows with `contentType = file.v1` and the sanitized name as content, so ordering, search, unread and deletion keep working. No destructive fallback. Export `2.json` and test migration from `1.json` with real rows, including the E2EE tables outside Room. The new APK must install over the part A build without data loss. Downgrading afterward is not supported.

`contract` gains an optional `attachment` on `Message` (name, type, size, state, progress, reason) and commands to send, download, cancel, resume and save.

## 11. Stages

Each stage ends with an installable APK. The coordinator owns `settings.gradle.kts`, build files, lock files, `gradle/*.sha256`, contract files and merge. Paths are under the usual `src/main/kotlin/us/voidpoint/arqs/chat`.

| Stage | Result in the APK | Owned paths |
| --- | --- | --- |
| 0 Pictures beside messages | already-set pictures, once per group | `app/ui/Chat.kt`, `app/ui/logic/History.kt` |
| 1 Single-packet files | pick, send, receive, show, save, manual Retry; limit and overhead; quotas and cap; features; migration; cleanup on block, disconnect, delete, remove | new `files/**` (codec, `FileLimits`); `core/ports`, `core/wire`, **`core/outbound`**, `core/inbound`, `core/lifecycle`; `android-runtime/**/files/**`, `outbound/**`, `storage/**`, `acceptance/**`, `lifecycle/**`, `contacts/**`, `platform/**`, `engine/**`, `transport/**` (409 reason); `app/ui/**` chat, common, view model, fake engine |
| 2 TACR files | offer, download, progress, resume, cancel, foreground service; pinned TACR | `files/**/transfer/**`; `android-runtime/**/files/**`, `platform/**`; `app` transfer UI and service; coordinator: TACR pin |
| 3 Calculated maximum | every derived limit in section 4; limit and cause in the UI; large-size qualification | `files/**/FileLimits`; `core/inbound` limits; `android-runtime/**/transport`, `security`; `outbound` budget; [ARQS proposal](../technical/ARQS_LIMITS_PROPOSAL.md) |
| 4 Picture sync | own picture sent to verified, unblocked contacts | `android-runtime/**/lifecycle/LocalPictures.kt`, `files/**` avatar purpose, `app/ui/Settings.kt`, `Contact.kt`; product, protocol, UI and validation documents |

Stage 1 and the pure `files` state machine of stage 2 can be built in parallel. Stages 1 and 2 share `android-runtime`, so they merge in order. An independent security and durability review of this design and of stages 1 and 2 precedes merging.

**Stage 4 rules.** Resize to at most 512 px and re-encode, which removes photo metadata; send as a single-packet frame with `purpose: avatar` and a monotonic revision; a removal is a new revision with zero bytes. Keep received and user-set pictures in separate fields: the user's always wins, and clearing it shows the received one. Do not send a picture chosen before this build until the user confirms once.

## 12. Tests

**Offline** (JVM, fake channel that loses, duplicates, reorders, delays and corrupts; fake clock and storage):

- Boundaries one byte under, at and over, for the single-packet and TACR limits, at 256 KiB, 1 MiB and one other value; changing only the packet value moves both. Calculated envelope equals real seal output.
- Very large sizes with generated or sparse sources, proving layout and `Long` arithmetic without writing the whole file.
- Loss, duplication, reordering, corruption; kill and restart of each side at each TACR `CutPoint` and between acceptance and engine; sender source changed, shortened, removed.
- Cancel from each side including before the offer arrives; block, remove, delete and re-pair during a transfer.
- Oversize offer, lying size, manifest that does not match the offer, offer floods, hostile names and types, image bombs.
- Full storage at accept, mid-transfer and at save; resume.
- Window never exceeds its bound; text is sent first with a saturated file queue; send budget and 429.
- Old codec ignores each new type and frame; migration from version 1.
- Single-packet dispositions equal text's for every row of the section 6 table, live and reprocessed; duplicate, conflict and tombstone leave no file and overwrite none; full storage and quota; refused then retried; 4-file cap and budget; features learned at each name decision and with no name; sweep racing a write.

**Live, S21 and tablet.** Check free space on both first and never fill either. Generated files only. Confirm the single-packet boundary to the byte, then 1, 25, 100 and 500 MB, then one transfer at the calculated maximum (1.2 GB) only if every smaller size passes and both have room. Send text during a transfer, restart the app mid-transfer, cancel from each side, compare SHA-256. Report speed, peak memory, database growth, battery change, temperature warnings and recovery time per size. State for each size whether it was tested live or only proven offline.

**Traffic and cleanup.** No total traffic cap. Never more than 20 GB in flight or stored for tests, and only as much as a test needs. Stay within the server's limits, change no server setting, and if the send limit caps speed, report it with the measured speed. Pause if the server returns errors or its health check slows. Before finishing or stopping: clear or acknowledge all test packets, revoke test links, delete test identities and test files on both devices and Gateway, verify against the inventory and list any remainder.

### Stage 1 as implemented

Differences from the text above, for the implementation review:

- The sender's **Cancel sending** stops the outbox item and sends no `file.cancel.v1`; a packet already on the server cannot be recalled and may still arrive.
- Unreferenced files, including those of erased history, are removed by one sweep that runs in a database transaction with each maintenance pass, instead of a cleanup job.
- `file_transfer` holds only what stage 1 uses (no method, state or progress columns); stage 2 adds them.
- The refusal reply is a durable receipt intent (`RefusedNoSpace`, `RefusedQuota`). A repeated one is sealed again, at most once a minute. The 10 a minute limit is kept in memory.
- The 480 a minute file share is counted in memory, not persisted.
- Held custody and envelope limits come from `FileLimits`; larger held envelopes are not yet moved to files (not needed at the default packet limit).

## 13. Open decisions

The recommendations stand, on the conditions from the design review now written into sections 5 to 8.

| ID | Question | Recommendation |
| --- | --- | --- |
| D1 | Replay records grow permanently with file traffic. | Accept for now and measure in stage 2. Ask the E2EE project later for a bounded way to accept idempotent transport frames. Do not bypass replay acceptance in this app. |
| D2 | Should single-packet files arrive without asking? | Yes, as in the assignment, only from published unblocked contacts and above the reserve. |
| D3 | Free-space reserve. | Larger of 1 GiB and 5 percent. |
| D4 | Advertise file support in `profile.v1`? | Yes; otherwise sends to older builds vanish silently. |
| D5 | Does blocking delete files already received? | No. Delete partials only; history deletion removes files. |
| D6 | Very large files keep the app busy in the background. | Foreground service with progress and cancel while a transfer is active. Android 15 limits `dataSync` services to 6 hours a day; reuse the existing `specialUse` approach only after checking it is appropriate, otherwise pause and resume. |
| D7 | Share of the send allowance for files. | 80 percent. |
| D8 | TACR is an unfrozen prerelease. | Pin it, show "update both devices" on incompatibility, and report the `poll()` event loss for the next release. |
