# NETQ qualification record

**Status:** In progress; no mutating live qualification has been run.

## Authorization and service

The owner authorized ordinary ARQS Chat qualification on the shared development/testing service `https://arqs.voidpoint.us` on 2026-12-22. No separate server is to be provisioned. The standing scope and cleanup policy are in [build.md](build.md).

A read-only `GET /health` returned `{"status":"ok"}` on 2026-12-22. The endpoint did not report a server version; version and deployment limits remain unknown. The pinned ARQS Kotlin 0.1.1 client supports public registration and scoped cleanup operations. Its identity-deletion result reports endpoint, link, route, link-code, packet and delivery counts; server-side cleanup behavior has not yet been exercised.

## Resource hygiene

No test identities, endpoints, links, packets or deliveries have been created. The coordinator prepared a private inventory outside Git at `$HOME/logs/arqs-chat/NETQ/cleanup-inventory.json` (directory mode `0700`, file mode `0600`) with only unique planned test labels. It must remain available until cleanup is verified. Authentication material and pairing codes are excluded from this document and all reports.

## Qualification results

| Case | Result |
| --- | --- |
| Public enrollment with dedicated test identities | Not run |
| Endpoint and bidirectional link mode/expiry | Not run |
| Duplicate response after retrying the same packet UUID/body | Not run |
| Packet-size boundary and one byte over | Not run; 262144 bytes is only the reference-server value |
| TTL expiry | Not run |
| Sanitized operational error categories | Not run |
| Delivery ACK, link revocation, identity cleanup and count reconciliation | Not run; no resources exist |

Use the coordinator-run live command and explicit gate in [build.md](build.md) only after the harness is independently reviewed. Serialize its Gradle execution with PAIR. If interrupted, retain the inventory and report all unresolved cleanup as a resume blocker.
