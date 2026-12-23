# NETQ qualification record

**Status:** In progress. One bounded live run completed cleanup; the Gradle test failed at its final authorization assertion. The authorization harness was corrected and the boundary probes were added, but neither has been rerun live; independent transport review is pending.

## Authorization and service

The owner authorized ordinary qualification on `https://arqs.voidpoint.us` on 2026-12-22. No separate server was provisioned. A read-only health request returned `{"status":"ok"}`; the endpoint did not report a server version. The deployed version and packet-size limit remain unknown.

## Resource hygiene

The run used two dedicated test identities, temporary endpoints, one bidirectional link and two test packets. Cleanup completed through supported ACK, link revocation, endpoint deletion and identity deletion operations. `$HOME/logs/arqs-chat/NETQ/cleanup-inventory.json` remains mode `0600` in a `0700` directory; the run is complete with zero outstanding resources. Credentials and raw pairing material are excluded from this record.

## Qualification results

| Case | Result |
| --- | --- |
| Public enrollment with dedicated identities | Two identities enrolled and both deleted |
| Endpoint and bidirectional link mode/expiry | Endpoint create/delete and active bidirectional link with expiry passed |
| Duplicate response after retrying the same packet UUID/body | Retry returned `duplicate` after the first client-observed result was deliberately discarded. This simulates a lost caller response, not a network-level drop |
| Packet-size boundary and one byte over | The owner authorized one 262,144-byte UTF-8 body probe and one 262,145-byte probe. The pinned serializer produces JSON request bodies of 262,365 and 262,366 bytes, respectively; the body is plain JSON text, not Base64. These are client request-body sizes, not server-side accounting, and exclude HTTP/TLS framing. The live cases have not run, so no server limit or acceptance outcome is known. |
| TTL expiry | Advertised expiry was 1,159 ms from request start; no delivery was observed after expiry |
| Sanitized operational error category | Initial harness failed because a missing API key was rejected locally before an HTTP request. The harness now uses a random invalid probe key; a separate read-only `GET /endpoints` returned HTTP 401. The corrected harness has not been rerun live |
| Delivery ACK, link revocation, identity cleanup and count reconciliation | Cleanup completed; inventory is complete with zero outstanding resources. Reported per-identity counts stayed within recorded inventory bounds |

The live Gradle invocation failed only at the final authorization assertion, after mutation cases and cleanup. Offline focused and full validation passed before that run; the post-failure harness correction passed focused offline tests. Do not repeat the mutating run without preparing a new inventory run and recording its outcome. Keep NETQ in progress until the corrected authorization harness is independently reviewed and the live gate is rerun or explicitly waived. The two specifically authorized packet-size probes still need review and one live run; they do not establish or imply a server maximum.
