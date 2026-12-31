# PAIR: UI and application integration requirements

> **Historical.** A working record of the first pairing implementation, kept for its reasons. The current rules are in the [pairing specification](../technical/ARQS_Chat_Pairing_and_Identity_Specification.md) and the open points in the [release blockers](PAIR_RELEASE_BLOCKERS.md).

For the future UI agent and the coordinator. This describes what the pairing subsystem in
`android-runtime/.../runtime/pairing/` provides and what its callers must do. It builds no UI and does not
change the [UI specification](../ui/ARQS_Chat_UI_Specification.md), the
[pairing specification](../technical/ARQS_Chat_Pairing_and_Identity_Specification.md) or the user-controlled
identity trust principle. Those govern if they disagree with this note.

The current owners and acceptance criteria for all eight integration responsibilities are in
[PAIR_INTEGRATION_ASSIGNMENTS.md](PAIR_INTEGRATION_ASSIGNMENTS.md); that table supersedes any older
status below. The [release-blocker register](PAIR_RELEASE_BLOCKERS.md) remains authoritative.

The workflow follows Pumping Tracker at `0b679ab`: `PairingUi.kt`, `PairingQrScreen.kt`,
`PairingScannerActivity.kt`, `PairingCard.kt`, the pairing parts of `TrackingSynchronizationActivity.kt` and
`TrackingSyncRuntime.kt`, `PairingApprovalUiTest.kt` and `docs/sync/PAIRING_UX_DESIGN_GOALS.md`.

## Flow

Two QR codes, one approval on each device.

| Step | Inviting device | Scanning device |
| --- | --- | --- |
| 1 | `startPairing`, then `prepareRouteOffer`, then `exportPairing`. Show "Step 1 of 2 · Invitation". | Choose "Scan pairing QR". |
| 2 | Keep **Scan response** visible on the invitation screen. | `importPairing(bytes, Camera)`, then show the approval dialog. |
| 3 | | `approvePairing`, then `exportPairing` and display "Step 2 of 2 · Response" immediately. Retry the route independently; a route failure or network wait must not block the response QR. |
| 4 | `importPairing`, approval dialog, `approvePairing`, `retryPairingRoute`. | Offer "Show response QR again". |

`retryPairingRoute` returning `Ok` with route `Pending` means the identity is paired and the link is not
confirmed yet. Offer retry and `keepIdentityOnly`. Never present `Pending` as connected, and never present the
responder's approval as proof that the initiator finished.

## Behaviour to carry over

| Pumping Tracker behaviour | How to get it here |
| --- | --- |
| Closing the QR screen is not cancelling; "Show invitation again" redisplays the same code. | Keep the session ID and call `exportPairing` again. |
| Cancel pairing is a separate, explicit action. | `cancelPairing`. |
| Only one invitation is outstanding; showing a new one cancels the last. | PAIR allows several. Before `startPairing`, `cancelPairing` the displayed one. After a restart find it with `recoverPending().sessions`. |
| Leaving the screen for good cancels a displayed invitation; rotation does not. | Call `cancelPairing` from the finishing path only. |
| A cancelled scan changes nothing and leaves the invitation valid. | Make no engine call. |
| Manual entry is always available, including when the camera is not. | `importPairing(bytes, Paste)` or `File`. |
| The invitation states its ten-minute lifetime. | Use `PairingView.expiresAt`. |
| A late response explains itself. | `Expired` and `Cancelled` are distinct error codes. |
| Pairing material stays in memory, never in saved instance state or logs. | UI responsibility. |
| QR is dark on white with a quiet zone in both themes. | UI responsibility. A combined invitation is about 860 bytes and a response about 960, so each fits one code. Never truncate; fall back to text or file if encoding fails. |
| The scanner enables continuous focus and does not lock orientation. | UI responsibility. |
| Never open the camera from the background or unexpectedly. | UI responsibility. |

## Approval dialog

Always show the full fingerprint, readable and copyable, the display name hint marked as unverified when present,
and the acquisition source. There is one confirmation, "I trust this fingerprint", and Cancel; no trust method is
asked (owner decision 2026-12-24). A short red line says the app cannot confirm who the fingerprint belongs to
and opens an explanation without adding a step. `approvePairing` is the only way to create trust, and import
never does.

On `ReplacementRequired`, the peer is already trusted. Explain that the earlier pairing with that contact will
be replaced and, only after confirmation, approve again with that contact's ID.

## Differences from Pumping Tracker

- **One confirmation** replaces Pumping's required fingerprint comparison for anything not scanned.
- Blocked-contact policy is enforced inside PAIR, not solely by the caller; a blocked identity cannot be
  imported or approved until the durable block is resolved.
- **Copy and file export keep the link code.** Pumping strips it when copying. The specification requires QR,
  text and file to carry identical bytes, and Chat has no LAN path to connect without it. Warn that the text is
  short-lived private routing data.
- **No invitation without a link offer in combined mode.** Pumping shows an identity-only card when the relay
  is unreachable. Here `exportPairing` returns `RouteUnavailable`; offer retry, or an identity-only invitation
  as a new session.
- **No LAN, no muted relay drain, no history merge review.**
- **Replacement is explicit** rather than inferred from a previous relationship.

## Application integration

- **Contract:** `Command.ApprovePairing` carries no method. Earlier saved sessions that name one stay readable.
- Call `prepareRouteOffer` before `exportPairing` whenever routing is configured, and construct
  `PairingRouteCoordinator` with the enrolled endpoint and the same origin.
- Publish contacts and conversations before `retryPairingRoute`; publish paired-but-unpublished identities
  after recovery without creating duplicates. A route row is written only for a published contact and active
  server.
- On start and connectivity return, expose recoverable approvals for re-approval. Inbound acceptance requires
  a published, unblocked contact, not merely an active E2EE relationship.
- Persist a block/disable marker before asynchronous revocation. On disconnect/removal, call
  `keepIdentityOnly` for route-pending sessions. Retain retired-route evidence and revoke only links owned by
  the affected relationship.
- Reject a replacement contact belonging to another peer. Offer identity continuity only as an explicit,
  clearly worded decision.
- Pass the actual `PairingSource`; do not infer direct-device confirmation from a pasted/file artifact.
- Construct one `PairingCoordinator` per process and rebuild it after enrollment. Never log
  `PairingSession`, artifacts or link codes.
