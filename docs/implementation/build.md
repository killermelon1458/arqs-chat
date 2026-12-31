# Foundation validation

Run from the checkout or task worktree with OpenJDK 21 and Android SDK platform 36 / build tools 36.1.0. Gradle is pinned at 9.3.1 with a distribution checksum. AGP 9.1.1, Kotlin 2.2.10, JVM 17 bytecode, coroutines 1.10.2 and JUnit 4.13.2 are pinned. The library profile additionally pins Room 2.7.2, ARQS Kotlin 0.1.1 and E2EE Android 0.2.0-dev.2. Gradle locks capture the resolved transitive versions for the validated paths. App identity is `us.voidpoint.arqs.chat`, min SDK 26, target SDK 36.

The app UI pins the Compose compiler plugin `org.jetbrains.kotlin.plugin.compose` 2.2.10, Compose BOM 2025.09.01 (Compose UI 1.9.2, Material 3 1.4.0, material icons 1.7.8), activity-compose 1.11.0, lifecycle 2.9.4, coroutines-android and coroutines-test 1.10.2, and `com.journeyapps:zxing-android-embedded` 4.3.0 with ZXing core 3.4.1 for QR display and scanning (Apache-2.0, no Google Play services, already used by Pumping Tracker). Instrumented tests use androidx.test runner 1.7.0, ext-junit 1.3.0 and Espresso 3.7.0. Device tests are built with `:app:assembleDebugAndroidTest`; the coordinator installs both APKs and runs `adb -s "$SERIAL" shell am instrument -w -r us.voidpoint.arqs.chat.debug.test/androidx.test.runner.AndroidJUnitRunner`.

## Rebuilding a released version

Needs Git, OpenJDK 21 (`JAVA_HOME`), the Android SDK with platform 36 and build tools 36.1.0 (`ANDROID_HOME`, licences accepted) and network access for the first Gradle run. All three repositories are public. Start in an empty directory:

```bash
git clone https://github.com/killermelon1458/arqs-chat
git clone https://github.com/killermelon1458/arqs
git clone https://github.com/killermelon1458/arqs-e2ee
git -C arqs-chat checkout v0.6.0   # the version wanted
mkdir src maven
git -C arqs archive 471ddc7e0ecd86b745294072cc308d239f19f47d --prefix=arqs/ | tar x -C src
git -C arqs-e2ee archive 8c83d1ae19816c28aa39c059b15addfeae95ae92 --prefix=arqs-e2ee/ | tar x -C src
export CHAT_MAVEN="$PWD/maven"
(cd src/arqs/apis/kotlin && ./gradlew --no-daemon publishLibraryPublicationToLocalBuildRepository && cp -r build/repository/us "$CHAT_MAVEN"/)
(cd src/arqs-e2ee/kotlin && ./gradlew --no-daemon -p android -ParqsLocalMavenRepo="$CHAT_MAVEN" publishAllPublicationsToArqsLocalRepository)
(cd maven && sha256sum -c ../arqs-chat/gradle/arqs-artifacts.sha256)
cd arqs-chat && ./gradlew --no-daemon -ParqsMaven="$CHAT_MAVEN" :app:assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. Without our development key it is signed with your own debug key, so it cannot update an installed copy of ours. Checked on 2026-12-25 from fresh clones with an empty Gradle cache: the rebuilt libraries matched the checksum manifest exactly and the app built.

## Headless checks

```bash
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
./gradlew --offline --no-daemon --max-workers=4 :contract:test :core:test :files:test
```

Pass requires zero failed tests in the module XML reports. Use the library profile for Android runtime tests and APK assembly.

## Pinned library profile

The verified local Maven input is `$HOME/git/arqs-chat/.arqs-maven`. All task worktrees can read the same directory. Validate its manifest before use.

```bash
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export CHAT_MAVEN="$HOME/git/arqs-chat/.arqs-maven"
(cd "$CHAT_MAVEN" && sha256sum -c "$HOME/git/arqs-chat/gradle/arqs-artifacts.sha256")
./gradlew --offline --no-daemon --max-workers=4 -ParqsMaven="$CHAT_MAVEN" :android-runtime:testDebugUnitTest :app:assembleDebug
```

The Maven input was built from clean Git archives of ARQS `471ddc7e0ecd86b745294072cc308d239f19f47d` and E2EE `8c83d1ae19816c28aa39c059b15addfeae95ae92`. To recreate it, use the same SDK and JDK. In the extracted ARQS `apis/kotlin` directory run `./gradlew --no-daemon --max-workers=4 publishLibraryPublicationToLocalBuildRepository` and copy `build/repository/us` to the chosen Maven directory. In the extracted E2EE `kotlin` directory run `./gradlew --offline --no-daemon -p android -ParqsLocalMavenRepo="$CHAT_MAVEN" publishAllPublicationsToArqsLocalRepository`. On a fresh cache, the E2EE command needs a network-enabled first run. Keep the exact upstream verification settings. Compare the generated input against `gradle/arqs-artifacts.sha256` and report mismatches before using rebuilt binaries. Keep Maven inputs out of Git.

## Pinned source references

The matching source repositories are available locally as read-only references:

| Dependency | Checkout | Pinned revision | Relevant API documentation and source |
| --- | --- | --- | --- |
| ARQS Kotlin `0.1.1` | `$HOME/git/arqs` | `471ddc7e0ecd86b745294072cc308d239f19f47d` | `apis/kotlin/README.md`, `apis/API.md`, `apis/kotlin/src/main/kotlin/us/voidpoint/arqs/ARQSClient.kt` |
| E2EE Android `0.2.0-dev.2` | `$HOME/git/arqs-e2ee` | `8c83d1ae19816c28aa39c059b15addfeae95ae92` | `kotlin/README.md`, `kotlin/e2ee-android/README.md`, `docs/ARQS_INTEGRATION.md`, `kotlin/e2ee-core/src/main/kotlin/us/voidpoint/arqs/e2ee/E2ee.kt`, `Pairing.kt`, and `store/{KeyProtector,SecurityStore}.kt` |

Both exact commits and the listed paths were verified locally on Gateway. Inspect only the portions relevant to the assigned task. Use `git -C "$HOME/git/arqs" show 471ddc7e0ecd86b745294072cc308d239f19f47d:<path>` or the corresponding E2EE command so a local `main` branch cannot silently substitute a different revision. The checkouts currently have owner-write permissions on the host; they remain read-only for workers by mounting them read-only. For Kilo, retain write access only to the assigned task worktree and use a read-only mount for each source checkout, for example `bwrap --die-with-parent --bind / / --dev /dev --ro-bind "$HOME/git/arqs" "$HOME/git/arqs" --ro-bind "$HOME/git/arqs-e2ee" "$HOME/git/arqs-e2ee" --chdir "$HOME/git-worktrees/arqs-chat-$TASK" ...`. Verify `test -r` and `test ! -w` for the relevant documentation inside that namespace before delegating. Do not build, edit, or create worktrees in these reference repositories. Gradle must continue using the checksum-verified local Maven input above; do not add source-checkout build dependencies or change dependency versions.

The library profile checks Gradle resolution, AAR metadata, manifest merge, duplicate classes, dex and packaging. Obtuse uses `/mnt/dev/sdk/android` through `$HOME/Android/Sdk`. Gateway uses its transferred SDK at `$HOME/Android/Sdk`. The library profile also uses KSP 2.3.15, Room compiler 2.7.2 and Robolectric 4.16.1. The test-only Room smoke fixture exercises a generated DAO and SQLite rollback on API 26 under Robolectric. E2EE/Room shared acceptance, the actual application schema, Compose on a device, physical devices, and server behavior need their own later gates. API 26 compatibility here means the manifest floor and dependency packaging checks passed.

## Live qualification

The owner authorized ordinary ARQS Chat transport qualification on the shared development/testing service `https://arqs.voidpoint.us` on 2026-12-22. This is a standing authorization; do not provision another server for routine qualification. Use only the pinned client's documented HTTPS public-enrollment operation (`register`) and the service's supported link, packet, ACK, endpoint and identity-deletion operations. Do not use the unbuilt private-enrollment flow. A read-only `GET /health` returned `{"status":"ok"}` on 2026-12-22; this response did not identify a server version, so record the version as unknown unless an approved documented source supplies it.

Use two or more dedicated, clearly identifiable server-created test identities, named with an `arqs-chat-netq-<run-id>` prefix, and create routes only between those identities. Do not use personal or production identities or interact with unrelated resources. Measure packet accounting including envelope/Base64/JSON, observed TTL bounds and expiry, duplicate/lost-response behavior, link mode/expiry, cleanup results and sanitized error categories. Keep tests bounded to the task's stated boundary cases; no destructive server-wide tests, resource-exhaustion tests, load tests, configuration changes or restarts.

Before any resource is created, maintain `$HOME/logs/arqs-chat/NETQ/cleanup-inventory.json` outside Git. Restrict its directory to mode `0700` and the inventory to `0600`. Record the run and intended unique identity label before enrollment, then immediately persist returned node credentials and identifiers, created endpoints/routes/link IDs, packet IDs and delivery IDs as they are created. The inventory is the only permitted local persistence for those cleanup credentials; never print them, commit them, include them in Kilo/Gradle logs, or copy them into reports. Preserve the inventory across interruption and record any outstanding cleanup in the task handoff. Do not mark NETQ complete while any task-owned resource remains or cleanup is uncertain.

At conclusion, ACK only recorded test deliveries, revoke only recorded test links, delete only test-created endpoints when needed, and delete only the dedicated test identities using the supported identity-deletion operation. Reconcile its reported endpoint/link/route/code/packet/delivery counts with the inventory. Preserve the inventory until cleanup is verified. If a necessary cleanup operation is unavailable or scope cannot be proven to affect only recorded test resources, stop and escalate before further mutation.

Coordinator-run live command after the test class is implemented:

```bash
ARQS_NETQ_LIVE=true \
ARQS_NETQ_INVENTORY="$HOME/logs/arqs-chat/NETQ/cleanup-inventory.json" \
./gradlew --offline --no-daemon --max-workers=1 -ParqsMaven="$CHAT_MAVEN" \
  :android-runtime:testDebugUnitTest --tests '*NetQServerQualificationTest'
```

Serialize this substantial Gradle run with PAIR builds. Record actual observed results, unknowns, cleanup confirmation and test level; never record credentials, raw pairing codes, packet bodies or unrelated server data. Device availability remains separate and follows Android coordination rules.

## Group chats

Off unless `-Pgroups` is given (`BuildConfig.GROUPS`), until their security review passes. A test build with them: `./gradlew -Pgroups -ParqsMaven="$CHAT_MAVEN" :app:assembleDebug`. `GroupDeviceTest` needs that build; it does nothing without `-e groupStep`.

[Reactions](REACTIONS_DESIGN.md) have a switch of their own, `-Preactions`. Voice messages have `-Pvoice`; without it the app does not ask for the microphone. They are ordinary audio files (AAC, mono, 64 kbit/s, `.m4a`), so receiving them needs no switch. [Files in groups](GROUP_FILES_DESIGN.md) have `-PgroupFiles`, which does nothing without `-Pgroups`. [SVG pictures](SVG_DESIGN.md) have `-Psvg`. [Very large pictures](PHOTO_DESIGN.md) have `-PlargePictures`.

`GroupDeviceTest` also runs against a release build: `-PdeviceTests=release -PchatReleaseDir=<folder> :app:assembleReleaseAndroidTest`, and `-e outside 1` so that the host exchanges files through the app's folder on shared storage.

## Device smoke test

Owner authorization and the permitted device actions are in the current coordination assignment. Debug and test APKs are signed with the development key described below. Build with `:android-runtime:assembleDebugAndroidTest`, name the serial on every `adb` call, install with `--user 0`, then run:

```bash
adb -s "$SERIAL" install --user 0 -r -t android-runtime/build/outputs/apk/androidTest/debug/android-runtime-debug-androidTest.apk
adb -s "$SERIAL" shell am instrument -w -r us.voidpoint.arqs.chat.runtime.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$SERIAL" uninstall us.voidpoint.arqs.chat.runtime.test
```

Pass requires `OK` with every test run.

### Development signing key

Owner-authorized 2026-12-24 for debug and test builds only, never a release.

| Item | Value |
| --- | --- |
| Keystore (PKCS12) | `$HOME/.config/arqs-chat/signing/dev.p12` on Gateway |
| Password | first line of `password` in the same directory |
| Key alias | `arqs-chat-dev` |
| Certificate SHA-256 | `61:ED:81:84:8F:38:98:54:14:0E:8F:CE:C9:FE:57:68:7B:C6:0C:8B:12:28:83:1E:A3:71:AE:93:7A:80:08:C4` |

The directory has mode `0700` and both files `0600`. They stay outside every Git checkout. Do not print the password, pass it on a command line or give it to workers. The root build reads it itself; `-PchatSigningDir=<dir>` selects another directory. Without the files, Android's default debug signing applies and offline checks still work, but such an APK will not update an installed one.

Changing keys later means uninstalling the development build from each device first, which erases its local data, including its identity and history.

### Unattended phones

The owner is away from both phones and reports no passcode. Nobody can tap a prompt, replug a cable or power a phone on.

- Restart only for cases that need a real reboot. Restart status is per phone (owner update, 2026-12-24). A phone is **confirmed** only if it was restarted during this work and returned to ADB as `device` untouched. A confirmed phone may be restarted whenever a test needs it. Do not restart an unconfirmed phone until all other useful device work is done or the owner says they are available, and never restart one just to confirm it. One phone does not confirm the other.
- Current status: S7 `8e760c22` not confirmed; S21 `R5CR3050Z7T` not confirmed.
- Restart one phone at a time, the S7 first where both are due, and wait until it is `device`, fully booted and able to launch ARQS Chat. If a confirmed phone ever fails to return on its own, stop all restarts and tell the owner.
- Waking the screen and dismissing a non-secure swipe lock through ADB is allowed.
- If a phone returns `unauthorized` or `offline`, or not at all, do not restart the other; continue elsewhere and report it. Attempt no recovery that risks its data.
- Do not disable USB debugging, revoke ADB authorizations, change the USB mode, or make a network change that ADB over USB cannot reverse.
- Record a case that needs a person at the phone as waiting on the owner.
