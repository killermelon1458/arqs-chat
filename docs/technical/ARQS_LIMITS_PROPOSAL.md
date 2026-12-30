# Proposal for ARQS: report the server's limits

**Date:** 2026-12-25. **Status:** proposal for the ARQS project. Nothing in the ARQS repository or server is changed by ARQS Chat.

## Problem

A client that splits data into packets needs the server's packet limit. In ARQS `471ddc7e0ecd86b745294072cc308d239f19f47d` the limits are live-editable runtime settings, but no client endpoint reports them: `/health` returns status and time, and `/stats` returns counters. An oversize packet is rejected with `400 packet exceeds max packet bytes`, without the limit. ARQS Chat finds out with one packet of padding before its first large file, and falls back to 262,144 (see the [file transfer design](../implementation/FILE_TRANSFER_DESIGN.md)). A reported limit would make that unnecessary.

## Proposed addition

`GET /limits`, read-only, requiring a node API key:

```json
{
  "max_packet_bytes": 262144,
  "packet_accounting": "compact-json-headers-body-data-meta-utf8",
  "max_inbox_batch": 200,
  "long_poll_max_seconds": 30,
  "send_window_seconds": 60,
  "max_sends_per_window": 600,
  "max_queued_packets_per_endpoint": 10000,
  "max_queued_bytes_per_endpoint": 1073741824,
  "max_queued_bytes_per_node": 5368709120,
  "default_packet_ttl_seconds": 2592000
}
```

- Values are the effective runtime settings at the time of the request. Totals for the whole server are not exposed.
- `packet_accounting` names how `max_packet_bytes` is measured, so a future change of method is visible to clients.
- The change is additive. Old clients ignore it, and a new client treats `404` as "not reported" and keeps its default.
- Optional: include `max_packet_bytes` in the oversize rejection, so a client notices a lowered limit at once.

## Client use

ARQS Chat would read it at enrollment, at app start and after an oversize rejection, and derive file limits from it. A server value is untrusted input: the client still applies its own memory and storage bounds, and ignores values outside a sane range.
