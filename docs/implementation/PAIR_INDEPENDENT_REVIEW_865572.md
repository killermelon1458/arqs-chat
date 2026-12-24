# Independent PAIR review: `865572aa604af35ba65fc41a791228e71d62c054`

**Reviewer:** Claude, independent read-only review
**Reviewed branch:** `task/PAIR-instant`
**Result:** Development acceptance approved; final security acceptance not approved.
**Validation:** 223 tests passed independently; see the exact command and environment below.

The review found no issue that should block downstream development once the integration responsibilities in this report are assigned. R1–R5 and the coordination decisions must be corrected or explicitly resolved before final security acceptance. Route-only repair was not enabled, and no source changes or live operations were performed during the review.

## Validation evidence

The offline gate passed:

```bash
./gradlew --offline --no-daemon --max-workers=1 -ParqsMaven="$CHAT_MAVEN" --rerun-tasks \
  :contract:test :core:test :android-runtime:testDebugUnitTest :app:assembleDebug
```

| Check | Result |
| --- | ---: |
| Contract tests | 3 |
| Core tests | 34 |
| Runtime tests | 186 |
| Total | 223 |
| Failures, errors, skips | 0 |
| Debug APK | Built, 4,575,559 bytes |

The reviewer used OpenJDK 21 at `~/.local/share/arqs-chat/jdk-21`, the SDK at `~/Android/Sdk`, and the main checkout's Maven input; all nine artifact checksums matched. The first attempt failed before running tests because `JAVA_HOME` was unset and the system Java lacked a compiler. The corrected run passed. Temporary tests in a scratch copy confirmed R1–R5, I2 and I4; the R2 crash window was simulated by writing the approval record directly. No source was changed, no live service was used and route-only remained disabled.

## R1–R5: release blockers

`PC` below refers to `android-runtime/src/main/kotlin/us/voidpoint/arqs/chat/runtime/pairing/PairingCoordinator.kt` at the reviewed revision.

### R1. Discarding an old session can revoke established contact trust

**Evidence:** `discardPending` (`PC:709–725`) protects only sessions whose own route is `Active`; it does not check the contact or route tables. An identity-only session can be published and used, then a later discard by its old session ID revokes the relationship. The review reproduced this. Route-pending sessions whose contact is relied on elsewhere have the same risk.

**Required correction:** Refuse revocation when a live contact or route still references that relationship, or persist an authoritative publication/ownership state. Add a regression for discard after contact publication and for a route-pending published contact.

### R2. A stale session can revoke trust another session created

**Evidence:** `PC:593, 637–641, 725`. A responder can persist an approval intent and crash before E2EE commits. A second session then pairs and publishes the same peer. Discarding the second session correctly treats ownership as ambiguous but clears its relationship claim; a later discard of the first session can infer ownership of and revoke the second session's relationship. The review reproduced this sequence.

**Required correction:** Keep the relationship claim on cancelled records and include cancelled sessions with approval records in the contested-ownership check. Add a restart/crash regression that performs both discards and proves the relationship remains active.

### R3. Ownerless trust prevents re-pairing

**Evidence:** `replace` accepts only `ContactId` (`PC:502`), and `PairingRecovery` (`PC:1274`) omits completed identity-only or route-active sessions. If the process stops after `Paired` but before contact publication, or ambiguous trust is retained, a later approval returns `ReplacementRequired` without a contact ID the user can select.

**Required correction:** Recover paired-but-unpublished identities so contact publication can finish, and provide an explicit, user-approved way to resolve ownerless trust by replacement or revocation. Never infer ownership or silently revoke it. Coordinate this with contact publication and recovery.

### R4. One unreadable session row can block all pairing indefinitely

**Evidence:** `PC:642, 1043, 284`; unreadable rows are never deleted or quarantined. One corrupt row can make new relationships `Unknown`, keep discovered-link cleanup at `CleanupPending` across retries, and cause unmatched responses to return storage errors. The review confirmed these effects.

**Required correction:** Distinguish temporary unavailability from permanent corruption. Provide an explicit, user-visible quarantine for permanently unreadable rows so unrelated sessions and cleanup can proceed, while preserving ownership claims and never exposing artifact content.

### R5. Failed combined routing cannot be repaired without replacing identity trust

**Evidence:** `PC:187` permits offers only at `Invitation`, and route-only repair is disabled. After both sides approve but redemption fails or expires, no new offer can be made; route-only returns `Unsupported`; a new pairing returns `ReplacementRequired`. The review confirmed the flow.

**Required correction and release gate:** Complete and independently qualify authenticated route repair, or an equivalent authenticated re-offer. Keep route-only disabled until its offer/response binding, user approval, exact origin, endpoint pair, active bidirectional link and cleanup behavior pass independent qualification.

## I1–I8: integration responsibilities

### I1. Publish contacts and conversations

No task currently publishes them. Assign publication before inbound work depends on contacts. Publish before `retryPairingRoute`; publication during the call can produce a non-retryable stale-route error.

### I2. Cancel response review without cancelling the invitation

On the inviting device, cancelling a response review must make no engine call. `declinePairing` cancels the whole invitation, so using it to dismiss a wrong or forged response also rejects the genuine response. Match the UI behavior that clears the review only.

### I3. Show the response QR without waiting for route networking

The responder must be able to display the response before calling the network-backed `retryPairingRoute`. A route failure must not block presentation of the response.

### I4. Recover unfinished approvals and gate inbound traffic

Offer sessions from `recoverPending().sessions` for re-approval, including cases where the engine relationship is already active. Inbound acceptance must require a published, unblocked contact, not merely an active E2EE relationship.

### I5. Enforce blocked-contact policy in PAIR

Import and approval currently do not check `blocked`, so a blocked identity can be trusted again. Reject blocked identities inside PAIR with `Blocked`; do not rely solely on UI or caller checks.

### I6. Coordinate disconnect, block, remove and replace

- Call `keepIdentityOnly` for route-pending sessions when disconnecting or removing a contact.
- Persist the blocked marker before engine revocation because `promote` checks the engine outside its transaction (`PC:1058`).
- Preserve retired route rows as evidence and revoke their links; `publishRoute` currently retires old rows without revoking them (`PC:1102`).

### I7. Validate replacement choice

`replace` currently accepts any contact, including a different peer. Restrict it to the intended identity-continuity decision, with explicit, clear wording when that decision is offered.

### I8. Keep callers and logs safe

- Report `PairingSource` truthfully.
- Rebuild the single `PairingCoordinator` after enrollment.
- Never log a `PairingSession`, which contains artifacts and link codes.

The review notes that with I2–I4 specified, the UI workflow preserves the Pumping Tracker interaction model; the other differences are reasonable.

## Accepted V1 constraints and additional observations

- One outstanding invitation is a presentation choice, not an engine invariant. Responses bind by exchange ID, inviter relationships bind to their invitation, and cleanup waits while another offer remains unanswered. The UI should still cancel the previous invitation because each is a live capability.
- Recipient-side relationship inference was not found: E2EE rechecks the exact invitation. The harmful cases are R2 and R3.
- ARQS links do not expire. A copied invitation can create a route to the endpoint; it cannot read or forge encrypted messages but can queue packets and consume quota. Inbound processing must discard such traffic. Re-pairing the same endpoints harmlessly reuses the link. A later sweep of links with no route row or live session would improve cleanup but is not a release blocker in this review.
- Wrapper route fields remain unsigned after fingerprint comparison. Tampering may affect availability and metadata, not cryptographic identity. Links awaiting cleanup are not excluded from adoption despite a `PairingRouteCoordinator` comment; route/session rows are never pruned and each scan decrypts them all; pruning must preserve relationship claims.
- Pasting and then scanning an artifact retains `Paste` as its source, so direct-device approval is unavailable. Route-only repair can leave the old link unrevoked, and a contact edit invalidates an in-progress repair.
- The raw SQL route reads (`lastGeneration`, `retiredLinkIds`, `hasRouteRow`) match the schema and are acceptable until equivalent DAO queries are added.
- **Approval:** all three trust methods require an explicit call and recheck signature, identity and wrapper. Expiry is skipped only to finish an already committed approval.
- **Stale results:** no PAIR path was found that publishes a stale route, apart from the lifecycle/engine race described under I6.
- **Persistence:** rows are bound to their session ID; approval intent is recorded before the engine acts.
- **`peer_fingerprint`:** the reviewer had no objection to it as the route-only wire field.
