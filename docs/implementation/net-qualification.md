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

**Missing evidence** · The first run's inventory file was replaced before the second run. A reconstructed record keeps its labels, states, deletion counts and traffic totals; its node, endpoint, link, link-code, packet and delivery IDs and its original JUnit XML are lost. Inventories and the reconstruction are private, under `$HOME/logs/arqs-chat/NETQ/`.

## Results

| Case | Result |
| --- | --- |
| Public enrollment, endpoint create and delete | Passed |
| Bidirectional link mode and expiry | Passed |
| Same packet ID and body resent | `duplicate`; the lost response was simulated by discarding it |
| Body of 262,144 bytes (262,365-byte request) | Rejected: HTTP 400, size |
| Body of 262,145 bytes (262,366-byte request) | Rejected: HTTP 400, size |
| One-second TTL | Advertised expiry about 1.1 s; no delivery afterwards |
| Invalid API key | HTTP 401 |
| ACK, link revocation, identity deletion and count reconciliation | Passed, except as described for the third run |

The pinned server limits headers, body, data and meta together, so a body of 262,144 bytes exceeding the limit matches its 262,144-byte default. It does not give the largest accepted body.

## Not yet measured

Requested TTL of 604,800 s and its `expires_at`; TTL bounds; the largest accepted size; conflicting content under a reused packet ID; resubmission after expiry. The harness size-rejection change has not been independently reviewed.
