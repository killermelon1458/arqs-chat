# Foundation validation

Run from the checkout or task worktree with OpenJDK 21 and Android SDK platform 36 / build tools 36.1.0. Gradle is pinned at 9.3.1 with a distribution checksum. AGP 9.1.1, Kotlin 2.2.10, JVM 17 bytecode, coroutines 1.10.2 and JUnit 4.13.2 are pinned. The library profile additionally pins Room 2.7.2, ARQS Kotlin 0.1.1 and E2EE Android 0.2.0-dev.2. Gradle locks capture the resolved transitive versions for the validated paths. App identity is `us.voidpoint.arqs.chat`, min SDK 26, target SDK 36.

## Offline scaffold

```bash
export ANDROID_HOME=/mnt/dev/sdk/android
./gradlew --offline --no-daemon --max-workers=4 clean :contract:test :core:test :android-runtime:testDebugUnitTest :app:assembleDebug
"$ANDROID_HOME/build-tools/36.1.0/aapt" dump badging app/build/outputs/apk/debug/app-debug-unsigned.apk
```

Pass requires zero failed contract tests, a successful unsigned APK build, and package ID `us.voidpoint.arqs.chat` with `sdkVersion:'26'`. Core and Android runtime currently have no feature tests. A task that adds tests must report the named suite and XML results. The unsigned app has no Activity. No keys or device changes are needed.

## Pinned library profile

On Obtuse, the verified local Maven input is `/home/obtuse/git/arqs-chat/.arqs-maven`. All task worktrees can read the same directory. Validate its manifest before use.

```bash
export ANDROID_HOME=/mnt/dev/sdk/android
export CHAT_MAVEN=/home/obtuse/git/arqs-chat/.arqs-maven
(cd "$CHAT_MAVEN" && sha256sum -c /home/obtuse/git/arqs-chat/gradle/arqs-artifacts.sha256)
./gradlew --offline --no-daemon --max-workers=4 -ParqsMaven="$CHAT_MAVEN" :android-runtime:testDebugUnitTest :app:assembleDebug
```

The Maven input was built from clean Git archives of ARQS `471ddc7e0ecd86b745294072cc308d239f19f47d` and E2EE `8c83d1ae19816c28aa39c059b15addfeae95ae92`. To recreate it, use the same SDK and JDK. In the extracted ARQS `apis/kotlin` directory run `./gradlew --no-daemon --max-workers=4 publishLibraryPublicationToLocalBuildRepository` and copy `build/repository/us` to the chosen Maven directory. In the extracted E2EE `kotlin` directory run `./gradlew --offline --no-daemon -p android -ParqsLocalMavenRepo="$CHAT_MAVEN" publishAllPublicationsToArqsLocalRepository`. On a fresh cache, the E2EE command needs a network-enabled first run. Keep the exact upstream verification settings. Compare the generated input against `gradle/arqs-artifacts.sha256` and report mismatches before using rebuilt binaries. Keep Maven inputs out of Git.

The library profile checks Gradle resolution, AAR metadata, manifest merge, duplicate classes, dex and packaging. The library profile also uses KSP 2.3.15, Room compiler 2.7.2 and Robolectric 4.16.1. The test-only Room smoke fixture exercises a generated DAO and SQLite rollback on API 26 under Robolectric. E2EE/Room shared acceptance, the actual application schema, Compose, physical devices, and server behavior need their own later gates. API 26 compatibility here means the manifest floor and dependency packaging checks passed.

## Live qualification

Before NETQ or INT, obtain an authorized disposable server origin and version, enrollment/quota policy, test identities and explicit permission for qualification. Measure packet byte accounting including envelope/base64/JSON, TTL bounds and effective expiry, duplicate and error behavior, and link expiry/cancel/revoke semantics. Use two disposable identities and record cleanup. No production origin, credentials, packet dumps, destructive tests or load tests. Record device availability separately and follow Android coordination rules before touching any device.
