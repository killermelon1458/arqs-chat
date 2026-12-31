# Review packet: ARQS Chat 0.37.1 before release 1

Tag `v0.37.1`, commit `1498a1a`. Compared with `v0.25.2`. Facts for the reviewer; nothing here says that something is safe.

Android app, Kotlin. End-to-end encrypted chat over a relay server (ARQS). Modules: `core` (wire format, sending), `files` (transfers in pieces), `android-runtime` (engine, storage, pairing, groups), `app` (screens, Android entry points), `contract` (interface between screens and engine).

Paths: `RT` = `android-runtime/src/main/kotlin/us/voidpoint/arqs/chat/runtime`, `CORE` = `core/src/main/kotlin/us/voidpoint/arqs/chat/core`, `APP` = `app/src/main/kotlin/us/voidpoint/arqs/chat`, `TR` = `files/src/main/kotlin/us/voidpoint/arqs/chat/files/transfer`. Search for the function names; line numbers are left out.

See one file's change with `git diff v0.25.2 v0.37.1 -- <path>`.

## Terms

- **Identity**: a person's key, known by its fingerprint. **Relationship**: the trust two identities made by pairing. The user decides whom to trust; see `docs/architecture/USER_CONTROLLED_IDENTITY_TRUST.md`. That a user can approve the wrong person is not a defect.
- **Endpoint**: an account on the relay. **Link**: the server's permission for two endpoints to exchange packets. **Route**: the link a contact uses (`RouteEntity`, one active per contact, with a generation).
- **Outbox item**: one thing to send to one identity; its **attempts** hold the sealed bytes.

## What changed since v0.25.2

- Packets up to 1 MB; two transfers at once share the sending limit.
- Pairing: one packed QR code; a service finishes pairing with the screen off; the old route repair is removed.
- Fix link: replaces a lost link of a trusted contact with a code, without pairing again.
- Color themes for the whole app, and new icons.
- Update check against GitHub releases; sharing into the app; reactions; voice messages; files in groups; SVG pictures.
- Test builds have their own ID; release build with the owner's key.
- Database 6 (0.27.2) to 9: 7 adds `link_fix`, 8 adds `reaction`, 9 adds columns for group files.
- Build switches: `-Pgroups`, `-Preactions`, `-Pvoice`, `-PgroupFiles` (needs groups), `-Psvg`. All five are on in this build.

## 1. Pairing and Fix link

**Question: can the wrong person be trusted, linked or sent waiting messages?**

Rules:
- Trust is created only by the user's approval of a fingerprint. A code or link alone gives none.
- Fix link changes no trust, contact or history. A link becomes a route only after a valid sealed message from the other side: a challenge to the one who made the code, a response to the one who entered it. Both are bound to a random value, the link and both endpoints.
- A challenge counts only while a code is open for that same contact.
- A link made with a code by somebody else is revoked.
- Waiting messages may go over a new link only to the same identity under the same relationship. Those a user's own Disconnect stopped (`disabled`) wait for a tap on Retry.
- Pairing and Fix link must leave each other's links alone.
- A text that Disconnect stopped stays stopped until the user taps Retry, also when a late answer arrives (`record`, `requeue`).
- With several codes open, the server does not say which one made a link. A code that may be used up is not given out again (`doubtful`, in memory).

Read:
- `RT/links/LinkFixer.kt`: `getCode`, `enterCode`, `stop`, `cancel`, `receive`, `challenged`, `answered`, `redeemed`, `existing`, `free`, `answer`, `watch`, `drop`, `refusedFor`. `RT/links/LinkCheck.kt`, `RT/links/RoutePublication.kt` (whole, short)
- `CORE/outbound/OutboundEngine.kt`: `requeue`, `prepare`, `record`, `sameTrust`, `pinned`, `moveTo`, `sendEarlier`, `retry`
- `RT/outbound/RoomOutboundStore.kt`: `path`, `dispatch`; `releaseWaitingForLink` in `RT/storage`
- `RT/acceptance/InboundAcceptor.kt`: `acceptLinkCheck`, `admit`
- `RT/pairing/PairingCoordinator.kt`: `importPairing`, `approve`, `promote`, `confirmPeer`, `mayOwn`, `couldHaveOffered`, `revokeOwnedLinks`
- `RT/engine/RoomChatEngine.kt`: `is Command.Disconnect`
- Design: `docs/implementation/FIX_LINK_DESIGN.md`

Open doubts:
- `step()` holds a mutex during server calls. `receive()` runs in another transaction and does not take it. Cancel in Fix link waits for it.
- `refused` and `made` live in memory only; after a restart, a link from someone unknown gets two minutes before it is revoked.
- Disconnect now runs before the fix is cancelled, after `stop()` has marked the fix as ended in storage. `stop()` does not take the mutex, so it can run while `step()` is in a server call.

## 2. Groups

**Question: can anyone receive a text, file, reaction or receipt who should not?**

Rules:
- Nothing is written to somebody who never accepted, declined, left, was blocked, or is no longer trusted. While one member's trust is in question, nothing of the group is written to anyone (`Hold`).
- The check has to happen again right before each send, not only when queued.
- A group file is offered as `group.file.offer.v1` with the group and message ID; it must never become a direct file, nor a direct file a group file.
- Each member's copy has its own random transfer ID. Leaving, blocking and closing stop a transfer in both directions; pieces that still arrive are refused.
- A file above 5 MB goes to one member at a time. A member who is offline, paused, silent or without a link must not keep it from the others.
- Who reacted is the authenticated sender. The reaction names the message's author and ID; both must fit the chat, and in a group the sender must be an active member.

Read:
- `RT/groups/GroupDelivery.kt` (whole), `RT/groups/GroupMessaging.kt`: `send`, `openFile`, `pump`, `retry`, `stillOwed`, `end`, `receive`, `offered`, `release`, `receipt`, `markShown`
- `RT/files/ChunkedTransfers.kt`: `sendToGroup`, `offerCopies`, `cancelCopies`, `offered`, `taken`, `refuseLater`, `accepted`, `startTurns`, `sendCopiesAgain`, `pauseCopies`, `frame`, `allowed`, `submit`, `prepareAgain`, `reconcile`, `copyHistory`, `row`, `copy`, `groupOf`, `dispatch`, `mayWrite`
- `TR/TransferCoordinator.kt`: `onOffer`, `refuseOffer`, `onAccept`, `onCancel`, `poll`, `mayStillSend`
- `RT/reactions/Reactions.kt` (whole)
- Design: `docs/implementation/GROUP_FILES_DESIGN.md`, `docs/implementation/REACTIONS_DESIGN.md`

Open doubts:
- If a member offers a file under a message ID that a group chat already uses, the second offer is refused and its sender sees "declined". A malicious member can block one file for one other member this way.
- That refusal has no record, so a repeated offer is refused again.
- A held offer (the group was not active yet) that then meets a taken ID is refused from a queue in memory (`refuseLater`); if the app ends first, its sender is not told.

## 3. Loss and duplicates

**Question: can something be shown as sent, delivered or complete when it is not, be lost silently, or appear twice, also after a restart or a database upgrade from 0.27.2?**

Rules:
- "Delivered" and "Read" for a file count only after the whole file arrived and its digest matched. In a group each member counts on their own.
- A repeat sends the same sealed bytes unless the relationship changed; a receiver takes a message ID from a sender once.
- A text does not overtake an earlier one to the same person in the same chat.
- Every step is stored before it is acted on. After a crash, `reconcile` and `sweep` repair what lies between history and transfer records.
- Upgrades keep all messages, contacts, trust and files.

Read:
- `CORE/outbound/OutboundEngine.kt`: `onDeliveryReceipt`, `queueLatest`, `queueCopy`, `endCopy`, `lose`, `exhaust`, `handOff`
- `RT/files/ChunkedTransfers.kt`: `history`, `copyHistory`, `reconcile`, `sweep`, `holdReceipt`, `takeShownEarly`
- `RT/groups/GroupDelivery.kt`: `summarize`
- `RT/storage/ChatDatabase.kt`: `MIGRATION_6_7`, `MIGRATION_7_8`, `MIGRATION_8_9`; schemas in `android-runtime/schemas`; `MigrationTest`

Open doubts:
- Reactions have no receipt. One is lost if the other phone is offline for over 7 days, or if it was at the server for a link that was replaced.
- Between a stored file message and its transfer record there is a short gap; `reconcile` closes it at the next start.

## 4. Content from others

**Question: what can a hostile file, sharing app, contact or answer from GitHub do?**

Rules:
- Shared items are copied, bounded in size and count (50), and sent only after the user picks a chat and taps Send. The app's own provider and other than `content:` addresses are refused.
- File names are cleaned, and a file is opened in another app only by the user's tap, with read permission for that file.
- The update check uses HTTPS, allowed hosts only, bounded answers, and links built by the app, never links from the answer. It installs nothing.
- A reaction holds exactly one emoji.
- An SVG is drawn by AndroidSVG 1.4 (May 2019, little maintained) in an isolated process: no permission, network or app files. The app hands it at most 4 MB through a pipe and takes back a bitmap. It must not be able to crash or freeze the app, and a file that failed is not tried again until the app restarts.

Read:
- `APP/ShareInto.kt`, `APP/ui/logic/Sharing.kt`, `APP/ui/ShareScreen.kt`, `APP/ui/Attach.kt`, `APP/ui/ChatFiles.kt`, `APP/ui/Files.kt`
- `APP/updates/GithubSource.kt`, `APP/updates/Releases.kt`, `APP/updates/Updates.kt`
- `APP/ui/Voice.kt`, `APP/PlaybackService.kt`, `CORE/ports/Emoji.kt`, `CORE/wire/ChatCodec.kt`
- `APP/svg/SvgDrawing.kt` (`allowed`, `draw`), `APP/svg/SvgService.kt` (service and `SvgDrawer`), `APP/svg/Svg.kt` (`looksLikeSvg`), `decodeImage` and `PhotoViewer` in `APP/ui/Photo.kt`, `app/src/svg/AndroidManifest.xml`. Design: `docs/implementation/SVG_DESIGN.md`

Open doubts:
- The picture that comes back from the isolated process is unpacked by Android inside the app; only its size and format are checked.
- Good drawings share one process until it was idle for 20 seconds; after a failure the next one gets a new process. A file that took the process over could falsify a drawing shown shortly after it.
- The 5 second limit counts from the request. Two requests are never in the process at once, unless the app gave up waiting and connected again before the old process ended.

## 5. Release build

**Question: is anything in it that belongs only in a test build?**

- `app/build.gradle.kts` (`buildTypes`, `signingConfigs`, switches), `app/src/main/AndroidManifest.xml`, `app/src/debug` (only the icon of the test app), `scripts/release-check.py`, `docs/implementation/RELEASING.md`
- A release APK of this commit, signed with a throwaway key: `/home/malachi/arqs-chat-builds/codex/apk/arqs-chat-0.37.1.apk` (built while you read; there in about 20 minutes). The owner's key does not exist yet. The SDK tools are in `~/Android/Sdk/build-tools`; `aapt2 dump xmltree --file AndroidManifest.xml <apk>` shows the merged manifest.
- `-PdeviceTests=release` lets device tests run against a release build; it is off unless given.

## Already known; do not report again

- `docs/implementation/PAIR_RELEASE_BLOCKERS.md` lists what waits for ARQS changes.
- Cancel on the Fix link screen waits for a running server call.
- A `getCode` that already waits for the server can save its new code after `stop`, until `cancel` closes it.
- An SVG file with a photo inside keeps that photo's location; photos sent by themselves lose it.
- AndroidSVG is little maintained; its license notice is not in the app yet.
- A malicious server can delay, drop or count packets.
- There is no compatibility with older test versions before release 1.
- The README says "open source" and there is no license file yet.

## State of the tests

- The full suite with all switches runs on this tag while you read.
- On phones with the live server: group files of 2 to 24 MB with pause, decline, leaving and killed processes (0.35.0); Disconnect and Fix link (0.35.1); harmful and ordinary SVG files on Android 8 and 14.
- Not tested on phones: reactions in groups, a voice recording interrupted by a call.
