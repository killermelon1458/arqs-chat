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
| Two-device exchange, catch-up, lost response, link revocation, ACK and commit durability | Written as the [two-phone live cases](#two-phone-live-cases); not run |
| Network reconnect, server outage | Need a phone network change or control of the server |
| Delivery timing under battery saver or background restriction | Needs the app and the network |
| Cloud backup and device transfer actually excluding data | Needs a backup transport change or a second device and a person |
| Lock screen content | Needs a lock screen setting and a person |
| Route-only repair | Removed; see [Fix link](FIX_LINK_DESIGN.md) |
| Permanent key loss on device | Runtime does not yet load through `AndroidE2ee.load` |

Not written, though possible offline later: inbound acceptance interrupted by process death with a fake delivery, and temporary or lost Keystore key handling with a key of the test package.

## Two-phone live cases

`IntLiveTest` plus `scripts/int-live.py`, over the composed runtime and `ArqsTransport` against `https://arqs.voidpoint.us`, under the authorization and cleanup rules in [build.md](build.md#live-qualification). Written and compiled; the host logic passes offline tests against a fake server and fake phones. **Nothing has run on a phone or against the server**, so the expected results are not evidence.

### Run

Build the test APK as above, connect both phones, then:

```bash
python3 scripts/int-live-test.py   # offline, no phone or server
scripts/int-live.py run            # --serial-a 8e760c22 --serial-b R5CR3050Z7T by default
scripts/int-live.py cleanup        # only after a run that did not end clean
```

Exit status: 0 all cases passed and cleanup verified, 1 a case failed or the run aborted, 2 refused to start, 3 cleanup not verified, 130 interrupted. `INT_LIVE_HOME` overrides `$HOME/logs/arqs-chat/INT-LIVE/`, which holds `inventory/<run-id>.json` (0700/0600, outside Git, one per run) and `<run-id>/` with `summary.txt`, instrumentation output and per-process logcat, with credentials and pairing artifacts redacted. A new run is refused while an inventory is unfinished or records the test package as still installed; `cleanup --skip-devices` gives up on removing it and says so.

### One-phone mode

The first live run failed at setup: the S7 (API 26) cannot negotiate TLS 1.3, which the server requires, so only the S21 can connect. To run every case with both roles on one phone:

```bash
scripts/int-live.py run --single R5CR3050Z7T
```

**Its results are one-device evidence, never two-device evidence.** The summary says so, each verdict ends in `[one-device]` and the run ID ends in `-one-device`. It does not satisfy the two-device gate, and it says nothing about API 26.

Each role has its own `no_backup/role-a` or `role-b` directory (credential, pairing files, state), database, Keystore alias namespace, E2EE identity and preference files. Each instrumentation process is one role and opens only its own. Both roles share one application UID, so the separation is by construction, not enforced by Android. Notifications are not posted in this mode. The package is cleared once between rounds, which removes both roles. Server resources, secret handling and cleanup are the same as with two phones. "Offline" and "process death" stop the whole package, in which the other role is not running anyway.

### What it creates and changes

- Server: two identities named `arqs-chat-netq-<run-id>-a` and `-b`, each with its default endpoint. Two link codes and two links between them (one per round, never both active). About 30 packets, including receipts, with the seven-day TTL. No other endpoints. At most 80 host requests; phone polls are long polls of 10 s, at most six per step.
- Phones: the test package, installed with `--user 0`, cleared once between rounds, force-stopped and uninstalled. The screen is woken. No network, settings or power changes, no reboot.
- Credentials and pairing artifacts travel on adb's stdin and stdout to and from files in the test package's `no_backup` directory through `run-as`. They are never arguments, status values or log lines. Both phones must pass a `run-as` round trip before anything is created on the server.

Cleanup runs after success, failure, `SIGINT`, `SIGTERM` or `SIGHUP`: uninstall, refuse to delete an identity whose links or inbox cannot be read (it stays outstanding), check that every visible link and queued delivery is between the two recorded endpoints (otherwise stop with state `escalate` and change nothing), ACK those deliveries, revoke those links, delete both identities and require HTTP 401 from both keys. Server deletion counts above what the inventory recorded end as `complete-with-mismatch`. A registration with no response may leave a node that nothing can delete: state `uncertain`, never retried; `cleanup --acknowledge-orphan` records that it was reported. `SIGKILL` or power loss leaves an unfinished inventory for `cleanup`.

### Cases

The S7 (`a`) invites in round 1 and the S21 (`b`) in round 2. A failed step skips the rest of its round; round 2 still runs.

| Summary label | What it checks | Expected |
| --- | --- | --- |
| `1:pairing` | New identities, combined pairing through relayed artifacts, both publish, link redeemed and verified, routes Active | PASS |
| `1:message-and-receipt`, `1:reverse-message-and-receipt` | Server accepted, stored once by the peer, ACKed, authenticated receipt back | PASS |
| `1:lost-send-response` | The accepted response is discarded; the retry sends the same packet ID, the server answers duplicate, one row | PASS |
| `1:lost-ack-redelivery` | Message committed, ACK withheld; redelivery released as duplicate, one row, receipt sent | PASS |
| `1:replay-new-packet-id` | The stored envelope under a new packet ID is released as duplicate | PASS |
| `1:offline-catch-up` | Receiver's process stopped while three messages are sent; all arrive once. The order is printed, not asserted | PASS |
| `1:process-death-before-ack` | `am force-stop` after the commit and before the ACK; redelivery is a duplicate, one row, receipt sent | PASS |
| `1:block` | A queued message is rejected after block, link revoked, sends refused locally; the peer's next send is refused by the server (`Unauthorized`, not a network failure) and two listings a minute apart (runtime clock advanced) retire its route | PASS |
| `2:pairing`, `2:roles-swapped-message-and-receipt` | As round 1 with the roles exchanged | PASS |
| `2:disconnect` | Link revoked, identity still Verified, both sides end up refusing sends | PASS |

### What these do not show

- The runtime has no enrollment or credential store: the host registers, the test writes the server row and supplies the `CredentialSource` from a private file. Enrollment on the phone and Keystore protection of the credential are not exercised.
- The composition uses a no-op scheduler and explicit `drain`, `receive` and `maintain` calls. No background job, foreground loop or notification tap is exercised.
- "Offline" means the receiving app is not running; the phone keeps its network. Lost responses and ACKs are injected in a wrapper around `ArqsTransport`, not on the wire.
- Not covered: network reconnect, server outage or restart, packet expiry, re-pairing the same identities, unblock, remove, server switch.
