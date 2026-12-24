# Proposal: ARQS inbox cursor or defer operation

Status: proposal only. Nothing here is approved or implemented, and no ARQS change is part of ARQS Chat V1.

## Problem

At the pinned revision (`471ddc7e`), `GET /inbox?wait&limit` returns the oldest queued, unexpired deliveries of the node, up to `limit` (server maximum 200 by default). There is no cursor. A client that must leave a delivery unacknowledged (route still pending, unverified contact, storage failure, custody that cannot be written) receives it again on every poll. Once such deliveries fill a batch, nothing behind them is visible until they are acknowledged or expire (release blocker IN-R2). They also defeat long polling: the server answers at once, so the client can only back off.

## Option A: defer a delivery

`POST /deliveries/{delivery_id}/defer` with `{"seconds": n}`.

- The delivery stays queued, keeps its packet expiry and its place by `queued_at`, and is left out of inbox results until `hidden_until`. A long poll ignores it too.
- The server clamps `n` (for example 30 seconds to 24 hours) and never extends the packet TTL.
- Only the destination node may defer. Deferring is not an ACK and is not visible to the sender.
- Server change: one nullable column, one predicate in the inbox query, one endpoint.

## Option B: inbox cursor

`GET /inbox?after=<cursor>&limit=n` returns deliveries ordered by `(queued_at, delivery_id)` after the cursor, plus `next_cursor`. Without `after` the behavior is unchanged. A long poll with a cursor waits for a delivery after it.

- No server state per delivery; the client chooses how often to rescan from the start.
- The client must persist or rebuild the cursor, and must rescan to retry what it passed. A rescan still walks through every retained delivery.
- The cursor must be an opaque, server-issued value. A raw timestamp can skip rows committed out of order.

## Recommendation

Option A. The client already knows why a delivery is retained and roughly when to try again, long polling keeps working, and clients that do not use it are unaffected. Option B is the alternative if the server should hold no per-delivery scheduling state.

A client would defer only what it retains, with a pause by reason (route pending: short and growing; unverified contact: long), and would still handle a server without the operation (HTTP 404) as today. Contact publication should not have to wait out a long pause: allow `seconds = 0` to make a delivery visible again, or keep pauses short.

## Questions before adoption

- Deferred deliveries still count against the node and endpoint queue limits. Is that acceptable?
- Rate limit and maximum number of deferred deliveries per node.
- Capability discovery (version field or the 404 above).
- The Kotlin client needs the matching call, a new pinned release, and qualification like NETQ.
