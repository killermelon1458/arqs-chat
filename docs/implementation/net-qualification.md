# NETQ qualification record

**Status:** In review. Not accepted. Reconciled 2026-12-24.

## Authorization and service

The owner authorized ordinary qualification on `https://arqs.voidpoint.us` on 2026-12-22. No separate server was provisioned. The deployed server version is unknown; `GET /health` returned `{"status":"ok"}` without one.

## Live runs

| Run | Outcome | Cleanup |
| --- | --- | --- |
| `20261222T212953Z-810d0c3f` | Failed at the final authorization assertion (harness rejected an empty key locally) | Both identities deleted; see missing evidence |
| `authfollowup-20261222T234029Z` | Corrected harness passed | Both identities deleted |
| `boundary-20261224T204625Z` | Failed at the 262,144-byte probe: the server returned HTTP 400 and the harness accepted only 413 | Harness stopped before identity deletion. Coordinator confirmed empty inboxes, deleted both identities by hand and saw HTTP 401 from both keys afterwards |
| `boundary2-20261224T204731Z` | Passed after the harness accepted the pinned server's 400 size rejection | Both identities deleted by the harness |

No run has outstanding resources.

**Missing evidence** · The first run's inventory file was replaced before the second run. A reconstructed record keeps its labels, states, deletion counts and traffic totals; its node, endpoint, link, link-code, packet and delivery IDs and its original JUnit XML are lost. The third run's JUnit XML was overwritten too: its HTTP 400 and manual cleanup rest on a transcript of the coordinator's command output kept with the inventories. Inventories and the reconstruction are private, under `$HOME/logs/arqs-chat/NETQ/`.

## Results

| Case | Result |
| --- | --- |
| Public enrollment, endpoint create and delete | Passed |
| Bidirectional link mode | Passed; only the link code expiry was asserted, not link expiry |
| Same packet ID and body resent | `duplicate`; the lost response was simulated by discarding it |
| Body of 262,144 bytes (262,365-byte request) | Rejected: HTTP 400, size |
| Body of 262,145 bytes (262,366-byte request) | Rejected: HTTP 400, size |
| One-second TTL | Advertised expiry about 1.1 s; no delivery afterwards (delivery before expiry was not confirmed) |
| Invalid API key | HTTP 401 |
| ACK, link revocation, identity deletion and count upper-bound checks | Passed, except as described for the third run |

The pinned server limits headers, body, data and meta together, so a body of 262,144 bytes exceeding the limit matches its 262,144-byte default. It does not give the largest accepted body.

## Not yet measured

Requested TTL of 604,800 s and its `expires_at`; TTL bounds; the largest accepted size; conflicting content under a reused packet ID; resubmission after expiry. Independent review of the harness size-rejection change found no blocking defect.

## Prepared cases (offline, not yet run live)

The harness now covers these; none is a measured result.

| Case | What is recorded |
| --- | --- |
| Packet accounting of 262,144 and 262,145 bytes, computed as the pinned `payload_size_bytes` does (262,100 and 262,101 body bytes) | Accepted or size rejection for each. Neither is assumed; a rejection of the exact case is a finding |
| Same packet ID, different content, while retained | Server category (reference: 409) |
| Identical request after a one-second TTL expires, then the same body under a new ID | Result, whether the delivery ID and expiry changed, and acceptance of the new ID |
| `ttl_seconds` of 604,800 and 315,360,000 | `expires_at` relative to request start, or the rejection category |

One run sends at most 7 packet IDs in 10 requests (two identities, two extra endpoints, one link) and removes them. A 4xx answer (other than 408, 425 and 499) to a new ID releases that packet from the inventory; other failures keep the identities. A run that cannot finish cleanup is marked `cleanup_required` with its outstanding count. The body-size probes in the results above (262,144 and 262,145 body bytes) are replaced by the accounting boundary.
