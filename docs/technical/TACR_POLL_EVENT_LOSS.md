# For the TACR project: `poll()` drops failure and pause events

Found 2026-12-25 while preparing ARQS Chat to use TACR. No TACR change was made.

- Version: `v0.1.0-alpha.2`, commit `2212f446a8f1f0f892ca005c1cae2a39f7fe67df`, Kotlin implementation,
  release jar SHA-256 `88d6bc2d36958df667860e198ed2e2d84833a9c68b73dfa3f0fefd7a40546e73`.
- File: `implementations/kotlin/src/main/kotlin/tacr/v1/TacrEngine.kt`, `nextData()` (called from `poll()`).

## Behavior

`nextData()` creates a local `events` list and passes it to `fail(...)` (source changed or short read) and to
`storageFailure(...)` (I/O error, which pauses the transfer). `poll()` returns only `Outgoing?`, so the list
is discarded. The `PhaseChanged` or `Paused` event is never delivered, by `poll()` or by any later call.

An application that drives its state from events keeps showing the transfer as active. `poll()` returning
`null` looks the same as having nothing to send.

## Reproduction

`tools/tacr-standalone/Harness.kt` in ARQS Chat, mode `poll-loss`: send a four-chunk source, let the receiver
accept, truncate the source file, then call `poll()` once and `work()` once.

    tools/tacr-standalone/build.sh tacr-kotlin-0.1.0-alpha.2.jar out
    java -cp "out/harness.jar:tacr-kotlin-0.1.0-alpha.2.jar:$(cat out/stdlib.path)" HarnessKt poll-loss run

Observed output:

    poll() returned null; status is now FAILED/SOURCE_CHANGED
    events from the next work(): []

The I/O-error path (`Paused`) has the same structure; it was read in the source and not reproduced.

## Possible fixes (the TACR project's choice)

Queue the events and return them from the next `work()` or `receive()`, or let `poll()` return them.

## ARQS Chat's workaround

After `poll()` returns `null`, and on a timer, read `status(key)` for every active transfer and treat `phase`,
`reason` and `paused` as the truth; events are only a hint.
