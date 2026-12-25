# INT device cases

Offline physical-device cases over the integrated runtime. Sources are in `android-runtime/src/androidTest/kotlin/us/voidpoint/arqs/chat/runtime/qualification/`, the host driver is `scripts/int-device.sh`. They are written and compile; **none has run on a device**, so the expected results below are not evidence.

## Run

Build as in [build.md](build.md), then once per phone:

```bash
./gradlew --offline --no-daemon --max-workers=1 -ParqsMaven="$CHAT_MAVEN" :android-runtime:assembleDebugAndroidTest
scripts/int-device.sh "$SERIAL"
```

The script names the serial on every `adb` call, installs with `--user 0`, refuses a phone that already has `us.voidpoint.arqs.chat.runtime.test`, and uninstalls it on exit. It wakes the screen, never reboots and uses no network. The only state it changes outside the test package is forced Doze (`dumpsys deviceidle force-idle` / `unforce`) and a simulated unplugged battery (`dumpsys battery unplug` / `reset`), both restored by an exit trap. If the script is killed with `SIGKILL` or the cable drops, run `dumpsys deviceidle unforce` and `dumpsys battery reset` by hand.

Instrumentation output, `summary.txt` and the test process's logcat lines go to `$HOME/logs/arqs-chat/INT-DEVICE/<serial>-<time>/` (`INT_LOG_DIR` overrides). Exit status is 0 when nothing failed.

A plain `am instrument` over the whole test APK skips the phased cases; only the backup rules case runs.

## Cases and expected results

| Summary label | What it checks | Expected |
| --- | --- | --- |
| `backup-rules` | Packaged exclusion rules, parsed on the device | PASS |
| `job-register` | Periodic (15 min) and one-shot job: persisted, network-constrained, later delay replaces earlier | PASS |
| `seed-and-kill` | Identity, two pairings, one published contact with route, one attempted and one queued message; `am force-stop` while the process holds its databases open | PASS |
| `jobs-restored-after-force-stop` | A new runtime over that state registers both jobs again. `pending_jobs` is printed before and after | PASS; the first list is expected to be empty because force-stop cancels jobs |
| `state-after-process-death` | New PID; same identity and Keystore aliases; outbox rows unchanged; no early retry or burst; same packet ID and envelope on retry; peer opens it; review session approved and published | PASS |
| `jobs-survive-process-death` | Jobs still pending in a later process | PASS |
| `job-forced-run-due`, `job-forced-run-periodic` | `cmd jobscheduler run -f` accepts the registered jobs | PASS |
| `jobs-after-forced-run` | One-shot job consumed, periodic kept | PASS |
| `doze`, `jobs-after-doze` | In forced deep idle: identity, stored envelope and jobs usable; jobs remain after restore | PASS; SKIP if the phone refuses forced idle |
| `standby`, `jobs-after-standby` | The same with the package inactive (API 26) or in bucket `rare` (API 34). The reported state is printed | PASS |
| `jobs-cancelled-without-enrollment` | `schedule()` with no server or cleanup work withdraws the jobs | PASS |
| `notification-without-permission` | API 34 only: nothing posted before the grant | PASS on the S21, not run on the S7 |
| `notification-privacy` | Private visibility, generic public version, previews off shows no name or text, cancel | PASS |
| `notification-once` | A stored message is announced once across instances; muting withdraws it | PASS |

`keystore_keys_added_by_one_pairing` is an observation, not a pass condition. By reading the code, each pairing session save wraps under a new Keystore key and nothing deletes the earlier ones, so the number is expected to be well above the engine's needs.

### What these do not show

- A forced job run does no sync work: the test package's `Application` is not a `ChatRuntimeOwner`, so the service returns at once. The pass is `cmd` accepting the job and the one-shot job leaving the queue.
- Doze and standby cases run under instrumentation, which is itself exempt from some restrictions. They say nothing about background delivery or delay.
- The relay is a stub that fails every call as temporary. Peers are further databases in the same package.

## Blocked or not covered

| Case | Why |
| --- | --- |
| Jobs rescheduled after a device restart, state after reboot | No reboot in this run; restarts of these phones are not confirmed |
| A job performing sync in a new process | No `ChatRuntimeOwner` outside WIREUP. A separate seam would be a test `Application`, which needs an `androidTest` manifest or runner declaration |
| Credential storage and relaunch with a real enrollment | No credential store yet (WIREUP) |
| Onboarding, pairing UI and camera, text selection, rotation, notification tap, app foreground and background | The app uses the fake engine until WIREUP |
| Two-device exchange, catch-up, lost response, network reconnect, server outage, link revocation, ACK and commit durability | Need the network |
| Delivery timing under battery saver or background restriction | Needs the app and the network |
| Cloud backup and device transfer actually excluding data | Needs a backup transport change or a second device and a person |
| Lock screen content | Needs a lock screen setting and a person |
| Route-only repair | PAIR-R5 not implemented |
| Permanent key loss on device | Runtime does not yet load through `AndroidE2ee.load` |

Not written, though possible offline later: inbound acceptance interrupted by process death with a fake delivery, and temporary or lost Keystore key handling with a key of the test package.
