# NETQ qualification record

**Status:** In review. All planned cases measured 2026-12-24; accepted for development after independent sign-off.

## Authorization and service

The owner authorized ordinary qualification on `https://arqs.voidpoint.us` on 2026-12-22. No separate server was provisioned. The deployed server version is unknown; `GET /health` returned `{"status":"ok"}` without one.

## Live runs

| Run | Outcome | Cleanup |
| --- | --- | --- |
| `20261222T212953Z-810d0c3f` | Failed at the final authorization assertion (harness rejected an empty key locally) | Both identities deleted; see missing evidence |
| `authfollowup-20261222T234029Z` | Corrected harness passed | Both identities deleted |
| `boundary-20261224T204625Z` | Failed at the 262,144-byte probe: the server returned HTTP 400 and the harness accepted only 413 | Harness stopped before identity deletion. Coordinator confirmed empty inboxes, deleted both identities by hand and saw HTTP 401 from both keys afterwards |
| `boundary2-20261224T204731Z` | Passed after the harness accepted the pinned server's 400 size rejection | Both identities deleted by the harness |
| `cases-20261224T223019Z` | Passed at `c31a1e8` after coordinator offline validation and a read-only pre-run review | Both identities deleted by the harness; inventory `complete`, nothing outstanding |

No run has outstanding resources.

**Missing evidence** · The first run's inventory file was replaced before the second run. A reconstructed record keeps its labels, states, deletion counts and traffic totals; its node, endpoint, link, link-code, packet and delivery IDs and its original JUnit XML are lost. The third run's JUnit XML was overwritten too: its HTTP 400 and manual cleanup rest on a transcript of the coordinator's command output kept with the inventories. Inventories and the reconstruction are private, under `$HOME/logs/arqs-chat/NETQ/`.

## Results

| Case | Result |
| --- | --- |
| Public enrollment, endpoint create and delete | Passed |
| Bidirectional link mode | Passed; only the link code expiry was asserted, not link expiry |
| Same packet ID and body resent | `duplicate`; the lost response was simulated by discarding it |
| Same packet ID, different content | HTTP 409, packet ID conflict. That the retained content stayed unchanged was not positively asserted |
| Packet accounting at 262,144 bytes (262,100 body bytes) | Accepted; echo verified |
| Packet accounting at 262,145 bytes (262,101 body bytes) | HTTP 400, size |
| `ttl_seconds` = 1 | `expires_at` as requested; no delivery observed afterwards (delivery before expiry was not confirmed) |
| Same ID and body after expiry | **Accepted** as a new delivery with a new expiry: the server no longer remembered the ID |
| Same body under a new ID after expiry | Accepted |
| `ttl_seconds` = 604,800 | `expires_at` as requested |
| `ttl_seconds` = 315,360,000 | `expires_at` as requested; no upper bound observed |
| Invalid API key | HTTP 401 |
| ACK, link revocation, identity deletion and count upper-bound checks | Passed, except as described for the third run |

Size accounting is the pinned `payload_size_bytes`: headers, body, data and meta together, with 44 bytes of envelope overhead for these probes. The deployed limit matches the 262,144-byte default for this payload shape.

**Policy reconciliation** · The seven-day TTL request is accepted and `expires_at` reported as requested; retention over seven days was not observed. The approved outbound policy already uses a new packet ID after expiry. Since the server accepts an expired ID again, server duplicate detection cannot protect against re-delivery after expiry; recipient-side deduplication on the logical message UUID must.

## Remaining unknowns

Deployed server version; the true maximum TTL, if any; link (as opposed to link code) expiry; delivery before a short TTL elapses; minimum and default TTL; link-code lifetime and expired or reused code behaviour; error categories for sending over a revoked, missing or deleted route (link revocation was checked only as a successful call); whether the resends produced extra deliveries; rate limits and `Retry-After` behaviour, which were not probed.

## Adapter follow-up

The server rejects oversize packets with HTTP 400, which `ArqsTransport` reports as `Invalid` rather than `Oversize`. `OutboundEngine` stops automatic retry for both, so only the failure label is wrong.

## Harness follow-ups (non-blocking, from the pre-run review)

An uncertain resend of a reopened expired ID could be recorded as acknowledged through the old expired delivery (identities are still retained). An empty poll after the conflicting resend is not flagged.
