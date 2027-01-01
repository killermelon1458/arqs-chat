# Coordination state

Handoff snapshot for the next coordinator, rewritten 2026-12-24 after RT integration. The [task registry](tasks/README.md) is authoritative for readiness and revisions; [release blockers](PAIR_RELEASE_BLOCKERS.md) and each task page hold review results.

## Coordinator

Claude Code, since GitHub Copilot's allowance ran out. Publication follows the Git policy in `AGENTS.md`. No merge of unaccepted work, deploy, release, force-push or additional billing. Claude workers need no per-worker approval until the promotional usage reset (`resource-allocation.md`, whose older rows are out of date).

## State

- Development-accepted and on `main`: FND, WIRE, NET, DB, PAIR, PAIR-R12, PAIR-R3, PAIR-R4, PAIR-R5 (gate off), IN, OUT, LIFE, RT, NETQ (measurements only), IN-FIX, UI (fake engine), INT offline device cases. None is security or release accepted. Engines are not wired into the app.
- In progress: two-phone live cases (`task/INT-LIVE`), WIREUP, R5 option D, KEY-R1 design. Then reboot cases (neither phone is restart-confirmed).
- Owner decisions of 2026-12-24 (second set): R5 option D; one app-owned Keystore key for session rows (design and review first); never block screenshots; keep the 60 s early-resend age; refused replaced-route messages are visible losses; single route/server is V1 policy only (see the architectural direction). Priority: a working V1 proof of concept. Nothing is waiting on the owner.

## Method

One worker per task in its own worktree, separate read-only reviewer, coordinator reruns the full gate on the merged tree, then integrates and pushes. At most two implementation workers. Serialize Gradle: `flock $HOME/.gradle/arqs-chat.lock ./gradlew --offline --no-daemon --max-workers=1 -ParqsMaven="$CHAT_MAVEN" ...` with JDK `~/.local/share/arqs-chat/jdk-21`, SDK `~/Android/Sdk`, Maven `.arqs-maven` in the main checkout. Logs: `$HOME/logs/arqs-chat/`. Task and `coordinator/*` worktrees under `$HOME/git-worktrees/` are preserved.

## Current assignment

Agent Exchange `projects/arqs-chat/implementation-orchestration/followups/2026-12-24-owner-decisions-and-next-work.md` at `dd49b5c` (owner-triggered). It records the owner's answers to all open decisions; they are now in the canonical documents. Publish reports under that job's `responses/`.

Order: record decisions; signed test build and smoke test on both phones; UI; IN-FIX; PAIR-R4 lost-key quarantine; PAIR-R5 design, review, implementation; INT cases that are not blocked.

Device notes: build and run steps are in `build.md`. The S7 screen times out after 15 s; send `input keyevent KEYCODE_WAKEUP` during UI tests. Install with `--user 0` (the S21 has a second profile).

Devices (only these): `8e760c22` Galaxy S7, Android 8.0 (API 26); `R5CR3050Z7T` Galaxy S21, Android 14 (API 34). Allowed actions and prohibitions are in the assignment. Emulators are allowed; none is installed.

## WIREUP and integration obligations

See the acceptance sections of `tasks/IN.md`, `OUT.md`, `LIFE.md`, `PAIR-R3.md`, `PAIR-R4.md` and `RT.md`: notably a credential store, `ChatRuntimeOwner` in the app, `AndroidE2ee.load`, UI for quarantined rows and deferred losses, and a `Retry-After` source.

## History

Predecessor checkpoints: `~/.copilot/session-state/c8471b55-06e4-492b-b917-3faa841dc65c/checkpoints/`. `.codex/` notes and `/home/obtuse` paths in old task text are historical.

## Android 8/9 cannot reach the server (2026-12-24, physical device + live server)

`https://arqs.voidpoint.us` accepts TLS 1.3 only (TLS 1.2 gets `protocol_version`, checked with `openssl s_client`). Android has no platform TLS 1.3 before API 29, so the S7 (API 26) fails every HTTPS request with `SSLHandshakeException`, which the transport reports as `Temporary`. The S21 (API 34) reaches `/health` through both `HttpsURLConnection` and `ARQSClient`. min SDK is 26. Owner decision pending: allow TLS 1.2 on the server, bundle Conscrypt in the app, or raise min SDK to 29. First two-phone run `20261225T014109Z-361ee7a8`: 0 passed, 2 failed at setup, 10 skipped; server cleanup complete, both identities deleted.

## Checkpoint 2026-12-24 (usage limit reached)

- **Live server, one device (S21, not two-device evidence):** `task/INT-LIVE` `ce80024`, run `20261225T015357Z-31b31ab4-one-device`: 12 passed, 0 failed, 0 skipped; server cleanup complete; test package uninstalled. Two-phone run still blocked by the TLS finding above. Harness integrated after separate review (`cleanup --skip-devices` with a recorded package exits 3 as `complete-with-mismatch`; non-blocking).
- **PAIR-R5 option D:** integrated; gate on the merged tree passed (contract 3, core 98, android-runtime 390 with 1 live test skipped, app 34). Open items are in the blocker register.
- **KEY-R1:** design `task/KEY-R1-design` `ebcbe87` approved for implementation (start after R5-D merges). Owner choices pending: one action for all affected rows; keep legacy read fallback; leave old per-row keys; accept a persistently ambiguous key blocking pairing in V1.
- **WIREUP:** `task/WIREUP`, partial; worker told to commit, push and stop. Not reviewed or gated.
- **Owner decision pending:** TLS 1.2 on the server, Conscrypt in the app, or min SDK 29.

## Test build (2026-12-24, late)

Debug APK for owner testing: `task/WIREUP` `7e4d205` (includes `main` `ca9f707` plus KEY-R1 and its wiring), copy at `$HOME/arqs-chat-builds/arqs-chat-debug-7e4d205.apk`. Full gate passed; S21 and Tab S6 (`R52N10VMWAA`, Android 12) completed the pairing, messaging and restart flow on the live server; test identities deleted. Not accepted and not merged. KEY-R1 is on `task/KEY-R1` `14906af`, reviewed (follow-ups fixed). Owner confirmed all four KEY-R1 choices; keeps min SDK 26, no Conscrypt, server unchanged. Next: WIREUP acceptance review, merge, untested items (camera scan, notifications, block/remove, offline, server change). Known issues are in the Exchange report `2026-12-24-claude-gateway-testbuild-apk.md`. The earlier "Owner decision pending" TLS line and KEY-R1 "choices pending" are resolved.

## Current assignment (2026-12-24, owner test feedback)

Exchange `followups/2026-12-24-owner-test-feedback-and-file-transfer.md` at `5e9f171`. Part A (trust confirmation, pairing success, notifications and instant delivery, read marks, known problems, wiring review and merge, APK updating `7e4d205` in place) comes first; part B (file transfer, TACR) only after the part A APK. S21 and Tab S6 may be used and their ARQS Chat data cleared. Branches: base `task/PART-A`; workers `task/PART-A-PAIR` (A1, A2, pairing items of A5) and `task/PART-A-NOTIFY` (A3, A4, rest of A5).

Amendment `followups/2026-12-25-file-size-limits-and-pictures.md` at `6d06983` controls where it differs. After part A, in this order, with an APK at each step worth testing: (1) local pictures beside messages, (2) single-packet files, (3) TACR files, (4) calculated maximum (no fixed limit; one calculation from packet limit, overhead, TACR functions and storage; live traffic up to 4 GB), (5) contact picture sync. Also owed: a short proposal for ARQS to report its limits (no ARQS repository or server change).

Owner update 2026-12-25 to the amendment's live limits (file transfer testing only): no total traffic cap (replaces 4 GB). At most 20 GB in flight or stored for tests at once, only if needed; the server's queue limits still apply. Full speed within server limits, no server setting changes; report the send limit if it caps speed, with the measured speed. The server is shared: pause on errors or a noticeably slower health check. Check free space on both devices first and never fill either. Cleanup is required (packets cleared or acknowledged, test links revoked, identities deleted, test files removed from both devices and Gateway), started early enough to finish before any usage limit; keep the inventory until verified and list leftovers. Part A and its APK still come first.

## Part A done (2026-12-25, ~01:00)

`main` `a084e6e` includes part A (`75e02a8`); APK `$HOME/arqs-chat-builds/arqs-chat-debug-75e02a8.apk` updates `7e4d205` in place; installed (data cleared) on S21 and Tab S6. Exchange report `2026-12-25-claude-gateway-part-a-apk.md`. Still to do for part A: 30-minute screen-off delivery tests both ways and swiped away, then report. Then part B in order (branch `task/FILES`), starting with local pictures beside messages.

## 2026-12-25: photo, picture and message menu feedback

- Built on `task/FEEDBACK` (`85c9a1c`), **not merged**: waiting for the owner's device test. It updates
  `a3b60e6` in place and does not contain K3/K4 (`task/K3`).
- C1a, C1b and C2 are not approved. The owner has asked that neither device be used until they say so.
- Next feature candidate after file transfer: message reactions (they go above the long-press menu's
  actions).

## 2026-12-25: gestures, photo viewer, versioned builds

- Owner decisions: no shrinking or compressing (product rule); text is held to select and tapped for the menu; photos and files are held for the menu; full-screen photo controls; semantic versions from 0.6.0 (rules in AGENTS.md). C1a is still not approved.
- Devices: the S21 (`R5CR3050Z7T`, broken screen, Android testing only) may be used for tests. The owner has the tablet (`R52N10VMWAA`): no tests on it until they say so; copying an APK to its Downloads is allowed.

- 0.6.0 (`8ae1950`, tag `v0.6.0`, on `task/FEEDBACK`, not merged until the owner has tried it): 650 offline tests passed with 1 skipped; gestures and photo view checked on the S21 over a fake engine; installed and launched there. APK `/home/malachi/arqs-chat-builds/arqs-chat-0.6.0.apk`. Not yet copied to the tablet (not connected).

## 2026-12-25: C1a and 0.7.0

- C1a approved by the owner (building on `task/FEEDBACK`). Work is on `task/C1a`, not merged and not independently reviewed.
- 0.7.0 (`66b8d12`, tag `v0.7.0`): 677 offline tests passed with 1 skipped. S21 and Tab S6 over the live server: 7.4 MB photo, 60 MB with both apps force-stopped mid-transfer, 100 MB, all with matching SHA-256. Test identities deleted.
- Open in C1a: HEIC checked only on built test files; copyable text (approved, up to 40k tokens) not started.
- C1b and C2 are not approved.
- The owner took the tablet. The S21 is restart-confirmed (2026-12-25). An emulator is being set up by another session; use it only once the owner says it is ready (`~/arqs-chat-builds/EMULATOR.md`). Do not run `adb kill-server`.
- 0.8.0 (`81f30e7`, tag `v0.8.0`, on `task/C1a`): copyable text; 679 offline tests passed with 1 skipped; installed and launched on the S21. Copied to the tablet Downloads and SHA-256 confirmed. APK `/home/malachi/arqs-chat-builds/arqs-chat-0.8.0.apk`. C1a work has stopped at its budget.
- 0.8.1 (`01c06cf`, tag `v0.8.1`, on `task/C1a`): acknowledgements overlap the next delivery; 679 offline tests, 1 skipped. S21 sending to the Android 11 emulator over the live server: 500 MB and 1.2 GB with matching SHA-256. S7 (Android 8.0, offline): installs, selection, menus, photo view and HEIC-as-file checked; it still cannot reach the server (TLS 1.3). Test identities deleted, emulator stopped. The S7 is not restart-confirmed. C1b and C2 remain unapproved.

## 2026-12-26: 0.9.0 to 0.12.0

- All on branch `task/FIXES`, pushed and tagged, not merged into main and not independently reviewed. See `CHANGELOG.md` on that branch.
- 0.11.4 (`312dc38`) fixed devices with a 512 MB app limit (the owner's Tab S6) being unable to send or receive since 0.10.0.
- 0.12.0 (`fb78b1b`): pause and resume of chunked transfers, and the resend limit pauses with retries. Database version 5.
- Open: the S7 is not visible over ADB; a paused incoming transfer has no receiver-side cancel; file acceptance, mobile data settings, sharing into the app and the rest of C1b are not started.
- Next, queued by the owner: the security review corrections job in Agent Exchange (`followups/2026-12-26-security-review-corrections.md` at `d231965`).

- 0.13.0 (`c3ce25b`, branch `task/SECFIX`): security corrections stage 1 (findings 1-4), reported in Agent Exchange. SEC stays open.
- Next, owner request 2026-12-26, before stage 2: either side can cancel a file transfer at any point (and the receiver can decline); only the pauser resumes; cancelling is final, frees the receiver's partial file even with the other side offline, shows who cancelled, survives late packets and works against older versions; buttons confirmed by tapping on a real device.
- 0.14.0 (`6b77859`, branch `task/SECFIX`): that request is done, 740 tests (1 skipped), buttons tapped on the S21 (sender and receiver). Not yet on the tablet. Next: security corrections stage 2.
- 0.15.0 (`e44f2d7`, branch `task/SECFIX`): security corrections stage 2 and texts queued while a link is missing; 764 tests (1 skipped). Reported in Agent Exchange with the late 0.14.0 report. Not on the tablet. Next: the owner's Codex check. Builds on Gateway go through `~/arqs-chat-builds/guarded-gradle.sh`.
- 0.16.0 (`3355e41`, branch `task/SECFIX`): file transfers continue with the screen off (section 1 of the Agent Exchange background-transfers follow-up); 772 tests (1 skipped). Emulator only, not on a phone or tablet. Sections 2 (network banner) and 3 (end-of-transfer status) and the repeated-pieces fix are stopped by owner direction for budget.
- 0.17.0 (`388bd25`, branch `task/SECFIX`): fewer repeated file pieces, network banner, end-of-transfer status and notification fixes; 777 tests (1 skipped). Emulator only. The Codex verification of 0.16.0 says hold release (finding 21 open); 0.17.0 does not address it.
- 0.18.0 (`d6fd4e3`, branch `task/SECFIX`): gray network notices, faster starts, download queue and popup fixes; 779 tests (1 skipped). Emulator only; idle and reverse-direction timings not measured. Security hold on 0.16.0 findings still open.
- 0.19.0 (`01e3bc1`, branch `task/SECFIX`): automatic download limits (Part C section 2); 783 tests (1 skipped). Emulator only. Video playback not started, awaiting owner approval of its token estimate. Part B (security) not started.
- 2026-12-27: the owner confirmed on real devices that a 1 GB file sent back right after another 1 GB file starts within a few seconds. The slow-start problem is fixed; the reverse-direction timing left unmeasured in 0.18.0 needs no further check.
- 2026-12-27: the owner confirmed on real devices that the 0.19.0 network banners work: only gray and green appeared, when expected, never red. They also confirmed text selection works in the main app and Settings on 0.20.0; it crashes in separate windows (video title, Message info), fixed in the next release.
- 2026-12-28: released 0.21.0 (`11751e9`, `task/SECFIX`): Wi-Fi waiting for files and sends, the separate-window selection crash, video stills and Copy file name. Stopped before Part B (estimate 300k to 450k tokens).
- 2026-12-28: the owner confirmed on real devices with 0.21.0: copying from Message info, saving, "Never" for one device, and a 12-minute background wait for Wi-Fi.
- 2026-12-28: released 0.22.0 (`0017d4b`, `task/SECFIX`): Wi-Fi return detection, video player controls and media buttons, videos without a bubble. Part B not started.
- 0.20.0 (`1837b38`, branch `task/SECFIX`): video playback and background resume of downloads held for Wi-Fi; 788 tests (1 skipped). Emulator only. Next: the mobile-data gaps the owner found in 0.19.0, as their own release. Part B (security) not started.
- 2026-12-28: stage 1 of the security, playback and group chat assignment (findings 21 and 9) is on `task/SECFIX` at `10dcefb` (fix `4836600`); 816 tests (1 skipped). Not device tested, no release; ships with stage 2 (playback), which is next. Reported in Agent Exchange.
- 2026-12-29: released 0.23.0 (`fca2248`, tag `v0.23.0`, `task/SECFIX`), stage 2 of the security, playback and group chat assignment: saved playback positions, in-chat audio player, optional background playback; includes the stage 1 fixes. 825 tests (1 skipped), emulator checks of the player (Android 11), no real device. Stage 3 (group chat foundation) is next. Reported in Agent Exchange.
- 2026-12-29: stage 3 of the security, playback and group chat assignment (group chat foundation and membership) is on `task/GROUPS` at `95882b6`, from `task/SECFIX` `c03b796`: wire format, database version 6, membership engine, gated off. 856 tests (1 skipped), JVM tests plus an emulator upgrade check, no APK release, not reviewed or merged. Stage 4 (messages and lifecycle) is next; record in `docs/technical/ARQS_Chat_Group_Messaging_V1.md` section 16 on that branch. Reported in Agent Exchange.
- 2026-12-29: stage 4 (group messages and lifecycle) is on `task/GROUPS` at `2072f95`: per-member delivery, held texts, receipts, leaving, blocking, removal and identity replacement, through the engine only, gated off. 873 tests (1 skipped) before a last small fix, group tests and build repeated after it; emulator upgrade 0.23.0 to this build. No screens, APK release, review or merge. Stage 5 (screens and full testing) is next. Reported in Agent Exchange.
- 2026-12-29: stage 5 (group screens and device testing) and stage 6 (remaining security findings) are on `task/GROUPS`; test build 0.25.1 (`ed2695c`, tag `v0.25.1`) with groups on (`-Pgroups`), 888 tests (1 skipped), S7, S21 and tablet. Findings 1, 8 and 18 need ARQS server or client library changes for the rest. Not reviewed, merged or released; Codex review is next, then the owner's test. Reported in Agent Exchange.
- 2026-12-29: corrections from Codex's 0.25.1 review are on `task/GROUPS`; test build 0.25.2 (`62893fe`, tag `v0.25.2`), groups on, 911 tests with groups on and off (1 skipped), S7, S21 and tablet. Finding 8 needs a small ARQS server change the owner has not approved; findings 1, 18, the rest of 24 and repeated-chunk lifetime limits are left for after the release. Not reviewed, merged or released; Codex verification is next, then the owner's test. Reported in Agent Exchange.
- 2026-12-30: 1 MB packets (0.26.0, `024af83`), the owner's live test corrections (0.27.0, `02b2a2b`), three display fixes (0.27.1, `4d17093`, not given out) and a fix for downloads that stood still while messages kept arriving (0.27.2, `8c8d78f`, tag `v0.27.2`) are on `task/GROUPS`; groups on, 959 tests with groups on and off (1 skipped), S7, S21 and tablet. Finding 8 is accepted for this release. Not reviewed, merged or released; the owner's test is next, including aligning the cameras for pairing. TACR Draft 3 needs app changes listed in the report. Reported in Agent Exchange.
- 2026-12-30: the four fixes from the owner's 0.27.2 live test are on `task/GROUPS`; test build 0.28.0 (`af6280a`, tag `v0.28.0`), groups on, 965 tests (1 skipped), S7, S21 and tablet: one packed pairing code, clearer pairing that finishes with the screens off, status bar over video, old test version code removed. Not reviewed, merged or released. Fix link (`task/FIXLINK`) is next, then the release 1 features and group files. Reported in Agent Exchange.
- 2026-12-30: Fix link is done; test build 0.29.0 (`75b9b0a`, tag `v0.29.0`, `task/FIXLINK`, also in `task/GROUPS`), groups on, 937 tests (1 skipped) with two outdated expectations corrected afterwards; S7 and S21 against the live server. It replaces the route repair of PAIR-R5, which is removed on those branches. Not reviewed, merged or released. The release 1 features are next, then group files. Reported in Agent Exchange.
- 2026-12-30: the release 1 features are done on `task/GROUPS`: test builds 0.30.0 to 0.36.1 (`24628e7`, tag `v0.36.1`). Update check, sharing into the app, separate test and release apps, reactions, voice messages, files in groups and SVG pictures, each of the last four with a switch. A Claude reviewer read everything up to 0.35.1; its findings are fixed except a slow Cancel on the Fix link screen. SVG pictures and the fixes of 0.35.2 have been seen only by their author. The Codex review of 0.36.1 did not take place: OpenAI's safety check stopped it after two minutes. Not merged or released. Reported in Agent Exchange.
- 2026-12-30: test builds 0.36.2 to 0.37.4 on `task/SVG`: fixes from two Claude reviews, color themes (Forest is the default), icons. The one blocking finding, a just-received file that could be deleted, is fixed in 0.37.3. Both Codex runs were stopped by OpenAI; its partial report is in Agent Exchange. 1063 tests, 0 failed (1 skipped).
- 2026-12-31: 0.37.5 (`b8e0438`, tag `v0.37.5`), signed by the owner with the central keystore (`scripts/sign-release.sh`), is the first public beta, [published on GitHub](https://github.com/killermelon1458/arqs-chat/releases/tag/v0.37.5). ARQS Chat is licensed under GPL-3.0-only. `task/SVG` is merged into `main`. After the beta: names in group read receipts, pausing voice recordings, re-pairing with a member during a group file, and Fix link right after a pairing without a link. From 0.37.5 on, every version must install over the one before and keep chats, contacts, trust and files.

## Countdown, read names and settings (2026-12-31)

After the public beta 0.37.5. Not merged and not released; both need the owner's approval.

- `task/COUNTDOWN` (0.38.0, `8d65996`): countdown while pairing, optional `ends` in the unsigned wrapper, names in group read receipts, database version 10.
- `task/SETTINGS` (0.39.0 to 0.40.1, `35f7398`), on top of it: the settings rework. Rows are in `ui/Rows.kt`, main settings in `ui/Settings.kt`, chat and group settings in `ui/ChatSettings.kt`. `SettingsScreensTest` covers every control at its place.
- Reports: Agent Exchange `responses/2026-12-31-claude-gateway-countdown-and-read-names.md` and `responses/2026-12-31-claude-gateway-settings-rework.md`.
- For the next release: bring `THIRD-PARTY-NOTICES.txt` up to date, since About now shows it.

## Picture editor, photos and the next release (2026-12-31)

- `task/PICTURE` (0.41.0 and 0.41.1, `90a205c`): the picture editor.
- `task/PHOTOS` (0.42.0 to 0.43.5, tag `v0.43.5` is `4c679cb`), on top of it: large and raw photos, and **View picture** for very large JPEGs behind `-PlargePictures`. Design in `docs/implementation/PHOTO_DESIGN.md` on that branch.
- One Claude review of `v0.37.5..v0.43.1` found two blockers, one important and six minor points; all are fixed in 0.43.2 and 0.43.3 and were checked once by the reviewer.
- 0.43.4 and 0.43.5 make the photo viewer zoom about the fingers, after the owner's test of 0.43.3. **0.43.3 is not to be signed.**
- The update from 0.37.5 to 0.43.5 was tried on S7 and S21 with a throwaway key: contacts, chats, a photo, files and a group stayed, and messages went both ways.
- Waiting for the owner: their own test, the signature (checkout `arqs-chat-RELEASE43`, unsigned APK in `~/arqs-chat-builds/release/unsigned-0.43.5`), and the approval to merge and publish. After signing, try the signed update over the published 0.37.5.
- `task/SPEEDTEST` holds a build that only measures file transfers. It is never released or given out.
