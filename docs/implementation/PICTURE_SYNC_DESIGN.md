# Picture sync

Own profile picture sent to contacts in one packet, after [file transfer](FILE_TRANSFER_DESIGN.md) stage 1.
Owner rules (2026-12-25): the picture the user chose for a contact always wins; metadata is removed; an existing
picture is shared only after the user confirms once.

## Rules

- Only to contacts that are verified, unblocked and advertise feature `avatar1`.
- **Consent.** `installation.shareAvatar` starts false after upgrade. A picture chosen earlier is not sent until the
  user confirms. Choosing a picture afterwards says that contacts will see it, and counts as confirmation.
- **Sent bytes** are the output of `prepareSharedAvatar` (upright JPEG, at most 512 px, no source metadata), sized
  to fit one packet with its frame. The source file is never sent.
- **Revision.** `installation.avatarRevision` only grows. Removal is a new revision with zero bytes, sent only if a
  picture was shared before. A newer revision supersedes a queued older one.
- **Frame.** File frame version 1, kind 2: metadata `revision`, `size`, `sha256`, `purpose: avatar`, then the bytes.
  Older builds ignore an unknown kind.
- **Outbox.** Like `profile.v1`: its own kind, keyed by revision, finished on server acceptance, no delivery receipt,
  no chat message, unread count or notification.
- **Receive.** Same admission as any message (verified, unblocked, current relationship, route). The revision must be
  greater than the contact's `receivedAvatarRevision`. The bytes are untrusted: they go through
  `prepareSharedAvatar` again before storage, and failure has no effect.
- **Storage.** Only `receivedAvatarRef` is written, never `avatarRef`. Display is `avatarRef ?: receivedAvatarRef`,
  so clearing the user's choice shows the received one. The picture sweep keeps both.
- **Identity change.** A replaced identity clears the received picture and its revision. Removing a contact deletes
  it; blocking stops updates.
- **Schema.** Version 3, additive: `installation.avatarRevision`, `installation.shareAvatar`,
  `contact.receivedAvatarRevision`.

## Choosing the part in the circle

Since 0.41.0 a picture is chosen in an editor (`PictureEditor`, `PictureDesk`). `LocalPictures` keeps the square that is shown and, beside it, a whole copy of at most 2048 px without metadata (`.whole`) and the chosen part (`.part`), so that the part can be changed later. Only the square goes into the sent bytes. The whole copy and the part never leave the phone. Choosing another part of a shared picture sends the new square, because the picture is already shared.

## Parts

| Part | Scope | Who |
|---|---|---|
| P1 | Frame kind 2 codec and tests (`files`) | Kilo |
| P2 | Migration 3, sweep keeps received pictures, identity-change cleanup | Kilo, coordinator check |
| P3 | Receive path | coordinator |
| P4 | Outbox kind, send trigger, consent state | coordinator |
| P5 | Confirmation and notice UI | Kilo |
| P6 | First-pass review, then device check on both devices | Kilo, coordinator |
