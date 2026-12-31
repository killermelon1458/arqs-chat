**May this be released? No.** ARQS Chat 0.36.1 (24628e7). All findings are from code reading. Named regression tests are new and unrun.

## Blocker · blocks release 1

**Disconnect can restart a stopped text without Retry.** `RoomLifecycleStore.haltMessages`, `ChatDao.halt`, `OutboundEngine.record` and `prepare`. 1. A text is Sending when the user disconnects. The halt sets Failed and RouteUnavailable. 2. A temporary result for the same reservation arrives. The latest-packet check still passes for a failed text, so record writes Waiting. 3. Fix link restores the path. The next drain repins and submits the old text, even after a restart. The recipient gets a message the user stopped. Persist a stop generation and reject stale results and seal completions, clearing the stop only on explicit Retry. `CodexDisconnectTest` models the halt in the core harness.

**A second open code can let the wrong contact keep a link.** `LinkFixer.challenged`, `answer`, `watch`. 1. Alice opens codes for Bob and Carol before either is redeemed. 2. Carol redeems Bob’s code and challenges as Carol. Her own open row passes the check. 3. Alice answers, publishes Carol’s route and can release waiting messages for Carol. Bob’s code was used by someone else, yet watch now excludes the active route. The identity is authentic, but the code’s intended recipient is lost. Allow only one outstanding offer per endpoint through expiry and cleanup, or bind the challenge to the specific issued offer and check that binding before publication.

## High · does not block release 1 on its own

**One redemption can erase several outstanding codes.** `LinkFixer.watch`. 1. Alice issues two codes. 2. A third contact redeems one and is refused. 3. Both snapshots predate the new link. Revocation clears every matching row, including the unused code. Its later redemption can leave a live link with no cleanup owner. Retain each outstanding offer until its own use or expiry is established. `CodexOverlappingCodesTest` checks the second contact’s repair.

**Disconnect races a pending redemption.** `RoomChatEngine` Disconnect, `LinkFixer.stop`, `redeemed`, `ask`, `endEntry`. 1. Stop clears random and sets deadline zero during redeemLink. 2. A successful result saves the link into the stopped row. If the inbox has never been drained, ask can reach checkNotNull on the cleared random when the clock is within the grace interval, or a stale snapshot can send a challenge after stop. 3. A lost redemption response followed by cancellation clears the baseline before the new link is identified. Guard every continuation with a persisted operation ID and preserve unresolved redemption cleanup until relisting.

## Review coverage

1. Pairing and Fix link. I traced approval, route promotion, cleanup, sealed checks and automatic retries. I found no path from a code alone to new identity trust. I did not exercise the relay or verify the external sealing implementation.


