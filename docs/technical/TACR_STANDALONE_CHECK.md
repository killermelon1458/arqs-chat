# TACR standalone resume check

2026-12-25. Pinned `v0.1.0-alpha.2` release jar (hash above in [the event-loss report](TACR_POLL_EVENT_LOSS.md)),
harness in `tools/tacr-standalone`. Two engines with file-backed state in one process, 256 MiB generated file,
131,072-byte chunks, 196,059-byte frame budget. No server, no encryption, no ARQS Chat code.

Run with `app_process` as the ADB shell user from `/data/local/tmp`, not as an installed app. Files were removed.

| Device | Interruption | Chunks kept | Data frames after restart | SHA-256 |
|---|---|---|---|---|
| S21, Android 14 | process halted at half | 1026 of 2048 | 1022 | match |
| S21 | `kill -9` after 7 s | 511 | 1537 | match |
| Tab S6, Android 12 | process halted at half | 1026 | 1022 | match |
| Tab S6 | `kill -9` after 7 s | 1135 | 913 | match |

Gateway (JVM), 64 MiB, halted at half: 259 of 512 kept, 253 sent, match.

Kept chunks plus frames sent after restart equals the chunk count in every run: nothing validated was sent
again. Times are not throughput figures for the app (no network or encryption).

## Integration facts

- After a restart the receiver is `RECEIVING` and the application must call `retry()` on both sides; nothing
  moves on its own. `work()` until `restoring` is false first.
- The destination file has its full length from the start (sparse), so its size does not show progress, and
  free space must be checked against the full length.
- Read `status()` rather than relying on events (see the event-loss report).

## Not established

Reboot or power loss, a full disk, running inside an installed app's process or storage, restart before the
offer is accepted, restart during final verification, files above 256 MiB.
