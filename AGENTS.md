# ARQS Chat implementation

Start with [the task registry](docs/implementation/tasks/README.md). The registry is the source of readiness, ownership and progress. Select a Ready task only when the owner assigns that task or authorizes choosing from Ready tasks. Use the task's prerequisites, paths and acceptance criteria. Read the referenced canonical sections before editing.

## Authoritative identity trust architecture

Agents implementing or reviewing identity, pairing, transport independence or related security behavior must read and follow [User-Controlled Identity Trust](docs/architecture/USER_CONTROLLED_IDENTITY_TRUST.md). This is an authoritative architectural principle governing identity trust and the separation of cryptographic identity from real-world identity and transport. User-controlled identity authentication must not be treated as an architectural deficiency merely because real-world identity or physical proximity cannot be independently verified programmatically. Assess findings against the approved trust model.

PAIR work must also follow the current [integration assignments](docs/implementation/PAIR_INTEGRATION_ASSIGNMENTS.md) and [release-blocker register](docs/implementation/PAIR_RELEASE_BLOCKERS.md). Development acceptance is not final security acceptance. A lost link is replaced by [Fix link](docs/implementation/FIX_LINK_DESIGN.md); the earlier route repair is gone.

- Confirm the reviewed prerequisite revisions are ancestors of the task base. The coordinator creates, moves and removes worktrees under `$HOME/git-worktrees/arqs-chat-<TASK_ID>` and assigns their branch and base. Workers use the assigned worktree and report a missing or occupied checkout. Never overwrite, stash or reset another agent's work.
- Own only the task paths. Keep build files, dependency locks and shared interfaces with the coordinator unless the package explicitly owns them. Escalate overlapping ownership, contract or library incompatibility, and material trust, privacy, durability, cost or product decisions. Record the affected task and continue independent work within scope.
- Reuse the installed OpenJDK 21, checked-in Gradle wrapper, existing Gradle cache, Android SDK configured through `ANDROID_HOME` and checksum-verified Maven input in the main checkout. The [build instructions](docs/implementation/build.md) give exact paths and commands. Do not install another SDK, JDK, Gradle distribution or compiler when a compatible version is installed. Report any actual missing resource before changing the toolchain.
- The pinned ARQS and E2EE source checkouts listed in [build instructions](docs/implementation/build.md) are reference-only. Read only task-relevant files at the recorded commits with `git show <pinned-revision>:<path>`; do not assume the checked-out branch matches the compiled dependency. Do not edit or build those repositories, or use them as Gradle dependencies. Kilo workers that need these references must run with read-only mounts for both repositories; verify they are readable but not writable inside the worker namespace. Do not rely on prompt-only restrictions.
- Run the task's exact validation, including negative cases. Record exact commands and actual outcomes with reasons for skips. Use disposable fixtures. Live server and device checks follow recorded authorization and host procedures.
- Review and stage exact task paths. Commit, and publish as described under Git publication. Do not merge, deploy or start another task without authorization. Keep task branches free of registry status edits so parallel work stays disjoint.
- Hand off task ID, base and head commit, paths, decisions, validation, defects and resume point. The coordinator updates the registry upon claim/review/handoff, reviews the diff and reproducible evidence, and records the accepted integrated revision. A worker report or compile-only result cannot unblock dependents.

## Git publication

The owner grants standing authorization for routine commits and pushes to the existing public ARQS Chat GitHub repository. It supersedes earlier requirements for individual push approval and is independent of any temporary resource-allocation authorization.

- Push accepted changes to `main` as part of normal integration. Coordination and documentation commits on `main` are routine pushes.
- Push after every commit, including unfinished work, to its task or worktree branch (owner, 2026-12-28: Gateway could fail after the power cuts). Commit at least at every working step. No branch stays local only.
- Before ending a session, fetch and confirm GitHub has your latest commit. Then look for anything that exists only on Gateway: commits on any local branch or worktree that are not on GitHub, stashes and uncommitted changes. Push ARQS Chat work that is safe to publish, and list the rest for the owner. Do not delete it.
- Keep branch ownership, task isolation and integration procedures. Verify each push succeeded and report failures.
- Publishing is not implementation acceptance, security acceptance or release authorization. Do not merge unaccepted work into `main` to publish it.
- Never commit credentials, private keys, tokens, sensitive runtime data or local configuration with secrets. Use proportionate routine checks, not a history audit before every push.
- Force-push, destructive history rewriting and release publication need separate approval.

The repository and its history are intentionally public; unfinished work, documented defects and review findings are acceptable there. Keep publication routine: no special reports or extra owner prompts.

## No compatibility with old test versions (owner, 2026-12-30)

Until release 1, do not add or keep features for older versions. Only the owner uses the app, and he updates all his devices. Release 1 is the first version that later ones must stay compatible with.

- Remove options, texts and code that exist only for earlier test versions, where that is simple and safe. Do not test compatibility with them.
- Keep the feature list that devices exchange. It is needed after the release.
- Keep the existing database upgrades.
- The same applies to TACR: Draft 3 may replace the current format without supporting it.

## Test APKs go out at once (owner, 2026-12-30)

It applies to every agent.

- **A test APK holds only test data, and the owner is a tester.** Give him each one as soon as it builds and starts, before the test suite or device tests are finished. He wants to test alongside the agent, so that what he finds is fixed in the same round.
- Give the location, the version, what is new, and what is not tested yet in a line or two. Never tell him to wait or not to install it, and do not warn him about losing test data.
- Keep testing meanwhile, and take in what he reports.
- During long work, give out an APK whenever a feature is usable, not only at the end.
- The careful treatment is for **release** builds only.

## Versions and APK delivery

Owner rules, 2026-12-25. They apply to every APK given to the owner.

- Semantic versions. Before 1.0.0, new features or changed behaviour raise the middle number (0.7.0) and fixes alone raise the last (0.6.1). 1.0.0 is the owner's decision. Never reuse a number, even for a bad build.
- `versionName` is the version. Raise `versionCode` by at least 1 for every APK so that updates install in order.
- One version is one commit. Build from a clean, committed checkout, then create an annotated tag (`v0.6.0`) on that commit and push it. Never move or delete a pushed tag. Ordinary commits need no version.
- The app can be rebuilt from the tag with the repository, its pinned dependencies and [the build instructions](docs/implementation/build.md). A rebuild need not be byte-identical and has another signature without our key.
- Name files `arqs-chat-<version>.apk`, without a commit hash. Whether it was tested on a device belongs in the report, not in the name.
- Settings shows the version, with the commit in smaller text below it.
- Keep `CHANGELOG.md` short: version, date, commit, what changed.
- In reports to the owner give the version first and the commit second.
- Always give the full path of the APK on Gateway. If the tablet is connected, also copy the APK into its Downloads folder with `adb` and confirm the SHA-256 there. Only add that file: do not read, change or delete anything else in Downloads. If the tablet is not connected, say so.

Product rule: photos and files are never shrunk or compressed, except the shared profile picture (see the [product requirements](docs/product/ARQS_Chat_V1_Product_Requirements.md)).

## Development resource allocation

Policy set by the owner on 2026-12-25. Claude usage is being conserved.

- The coordinator keeps its own usage low: read only what is needed, do not poll or repeat full reviews, and keep reports short. It may make small fixes and integrate work itself when that costs less than delegating.
- Use Kilo Auto Free as much as possible for implementation, tests, documents and first-pass reviews.
- **Do not start any Claude or other paid worker, subagent or reviewer without the owner's approval for that specific task.** Ask with the task, why Kilo is not suitable, the expected size, and what happens if it waits. Group requests where possible. A recommendation is not authorization; no additional billing or credits without explicit approval.
- Do not lower security or durability requirements to suit a cheaper worker. Ask the owner instead. Independent-review gates and prerequisites stay.

Use the [resource-allocation assessment](docs/implementation/resource-allocation.md) for current assignments. Serialize substantial Gradle builds.

### Kilo workers

**Paused (owner, 2026-12-26): do not start Kilo on Gateway in any form, including Kilo Auto Free, until the owner releases it.** This overrides every Kilo instruction in this file and in worktree copies. Use only owner-authorized trusted agents. See Agent Exchange `projects/obtuse/remote-android-devices/responses/07-gateway-kilo-pause.md`.

- Always pass `-m kilo/kilo-auto/free` explicitly. Never use Auto Small, Auto Balanced, Auto Frontier or any other model that could cost money.
- On failure, wait a few minutes and retry once. If it fails again, report the exact error to the owner and stop trying.
- Run one Kilo worker at a time. Free use may be limited to about 200 requests an hour; stop if a limit is hit.
- Give narrow tasks with exact files and tests, in the worker's own worktree. No credentials, private repositories, live server or device access. Check the diff and test results before merging.
- Run `kilo run` non-interactively from the assigned worktree. Keep existing Kilo permissions and use the [build environment](docs/implementation/build.md). Make prompts self-contained and keep worker reads and edits inside the worktree. Pass the pinned Maven path only as the Gradle `-ParqsMaven="$CHAT_MAVEN"` argument; the coordinator verifies the artifacts. Avoid entering the main checkout from a worker.
- Bound each invocation with a coordinator-owned shell timeout sized to the assignment, record exit status 124 as a wrapper timeout, and write output and exit code to a task log directory outside the repository.

## Device screens

Owner rule, 2026-12-25.

When using ADB, keep device screens off unless a step needs them on. Wake the screen for that step, then turn it off again when it ends, between tests, and when you finish or stop. Use KEYCODE_WAKEUP and KEYCODE_SLEEP, not KEYCODE_POWER, which toggles. Don't leave stay-awake on.

## Working without the owner (owner, 2026-12-29)

The owner wants to be involved only where a person is really needed. He is annoyed at being asked for things he has already allowed. Copy this section into the project's `AGENTS.md` so that every session follows it.

**Devices: standing permission.** The S7, S21 and Tab S6 are there to be used. If a device is plugged in and not reserved, use it. This covers every checkout and every ARQS Chat build, with no approval for each one. It replaces the lines in the device handoff that ask for the owner's approval of builds and devices.

- Prefer real devices to the emulator.
- **Keep development going.** If devices are unavailable, or the checkout fails, use the emulator for whatever it can cover, without asking. Follow Gateway's memory rules and shut it down when done. Go back to real devices when they work again, and repeat the tests that need them. Say in the report what ran where.
- If the checkout says to contact the Obtuse coordinator, do not force or retry it. Record the problem in the stage report, tell the owner once, and continue on the emulator.
- The tablet is a normal pool device. The owner reserves it when he wants it.
- If a device is busy or reclaimed, retry later and meanwhile use the devices that are free, the emulator, or do other work. Do not ask the owner.
- ARQS Chat holds only test data. Update in place when that works. If it does not, or a test needs a clean install, uninstall or clear ARQS Chat on any of the three and say so in the report. If that removes the tablet's link to the owner's phone, tell him he needs to pair again.
- Everything else on the devices stays off limits: other apps, personal data, accounts, lock screens, resets and device settings. The checkout's technical rules still apply.

**Decide yourself:** internal design, test methods, order of work, small visible details, recoverable errors and retries. Choose the sensible option, note it in the report, and go on.

**Ask the owner only for:**

- anything that costs money, or starting Claude workers or Kilo
- merging the app work into `main`, or a release
- changes to consent, privacy, who receives a message, or what a feature does
- ARQS server, E2EE or TACR changes
- something only a person can do, such as sudo or judging how the app feels

Collect such questions and ask them together, with a recommendation. Keep working on everything that does not depend on the answer.

How to check out a device: Agent Exchange `projects/arqs-chat/implementation-orchestration/followups/2026-12-29-gateway-device-checkout-handoff.md`; this section replaces its approval rules.
