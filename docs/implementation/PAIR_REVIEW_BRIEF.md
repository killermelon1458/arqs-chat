# PAIR: focused independent review brief

> **Historical.** A working record of the first pairing implementation, kept for its reasons. The current rules are in the [pairing specification](../technical/ARQS_Chat_Pairing_and_Identity_Specification.md) and the open points in the [release blockers](PAIR_RELEASE_BLOCKERS.md).

Status: **not security accepted.** Passing tests are not acceptance. Review read-only and report findings.

## Scope

- Branch `task/PAIR-instant`, range `5fd909f..HEAD`. Code is under
  `android-runtime/src/{main,test}/kotlin/us/voidpoint/arqs/chat/runtime/pairing/`.
- `696346f..HEAD` corrects the earlier implementation for the user-controlled identity trust policy.
- Read from local `main` (not merged into this branch): `AGENTS.md`,
  `docs/architecture/USER_CONTROLLED_IDENTITY_TRUST.md`, `docs/implementation/PAIR_CLAUDE_HANDOFF.md`,
  `docs/implementation/tasks/PAIR.md`, `docs/technical/ARQS_Chat_Pairing_and_Identity_Specification.md`.
- On this branch: `PAIR_UI_INTEGRATION.md`.

The identity trust policy is decided. Missing proximity or external-channel verification is not a finding.

## Questions to answer

1. **Approval** (`approvePairing`, `trustProblem`, `approveRouteOnly`): can anything create trust without an
   explicit method, or skip signature, expiry, identity binding or wrapper re-binding? `DirectDevice` relies on
   the caller reporting the source truthfully.
2. **Reconciliation** (`ApprovalIntent`, `committedRelationship`, `ownershipOf`): the recipient side has no
   engine record linking an invitation to a relationship, so attribution is inferred. Can a session adopt or
   revoke a relationship it did not create? A crash between commit and record, followed by another approval for
   the same peer, deserves particular attention.
3. **Promotion** (`progressRoute`, `promote`, `linkUsable`): the engine relationship check is outside the app
   transaction. Can a stale result publish a route?
4. **Route-only**: unsigned offer and response, gated off. Is the binding sufficient, and is the proposed
   `peer_fingerprint` field right?
5. **Cleanup** (`mayHaveLink`, `expire`, `revokeOwnedLinks`, `linkReferencedElsewhere`): can a link another
   exchange or contact relies on be revoked? Can one be stranded while reported clean?
6. **Raw SQL** reads of the `route` table (`lastGeneration`, `retiredLinkIds`, `hasRouteRow`): correct against
   the schema, and acceptable until the shared DAO offers them?

## Known limitations

- If the inviter cancels or expires before importing a response, a link the peer redeemed cannot be
  attributed and is left behind. `TransportPort` cannot cancel an offer and a link does not name its code.
- A response arriving after expiry is rejected without trusting its unsigned endpoint, so its link also stays.
- Cleanup waits, up to the invitation lifetime, while an unanswered offer could own a link.
- Recipient relationship ownership can be ambiguous; ambiguous trust is never revoked automatically.
- Several matching links with none pinned leave the route pending.
- Blocking or disconnecting does not by itself end a route-pending session; integration must.
- No Android Keystore, device or deployed-server validation. The relay is a fake and crashes are simulated.

## Reproduce

Environment and artifact checksum: [build.md](build.md) and the handoff. Then:

```bash
./gradlew --offline --no-daemon --max-workers=1 -ParqsMaven="$CHAT_MAVEN" --rerun-tasks \
  :contract:test :core:test :android-runtime:testDebugUnitTest :app:assembleDebug
```

Last result: contract 3, core 34, runtime 186, no failures or skips; debug APK built. If KSP reports
"Number of loaded files in snapshots differs", add `-Pksp.incremental=false`.
