# Making a release

Publishing a release needs the owner's approval each time. Test APKs are not releases and are not published on GitHub.

The app looks for releases of `killermelon1458/arqs-chat` on GitHub. It ignores drafts and pre-releases, reads every release newer than itself, and tells the user which kinds of changes they contain. The kinds come from a small file, `update.json`, attached to the release.

## Kinds

| Kind | Use it when the release contains |
| --- | --- |
| `security` | a fix of something that could harm the user's privacy or security |
| `fixes` | any other fix |
| `features` | something new, or something that works differently |
| `major` | a change after which this version and older ones may not work together |

Name every kind that applies:

```json
{"kinds": ["security", "fixes"]}
```

A release without this file, or with a kind the app does not know, counts as every kind. That tells people their contacts have to update too, so do not publish without it. Tags stay plain versions such as `v1.0.0`; the app ignores releases with any other tag.

## The release key

The key belongs to the owner. **Whoever has it can publish updates that phones accept, and without it nobody can ever update an installed app again.** Every version must be signed with the same key.

| Item | Value |
| --- | --- |
| Keystore | the owner's central keystore, `~/.config/obtuse/signing/voidpoint-release.p12` on Gateway, a copy of the master on Obtuse |
| Alias | `arqs-chat` |
| Certificate SHA-256 | in `~/.local/state/android-signing/INVENTORY.md` |
| Rules and backups | `~/.local/state/android-signing/README.md` |

- Only the owner adds or changes keys, and only on Obtuse.
- **The password is never stored.** Only the owner types it, at the hidden prompt of `android-signing-run`. No build or agent asks for it or opens the keystore.
- A build never signs a release: `assembleRelease` makes an unsigned APK. Tests of a release build use a throwaway key from a folder named with `-PchatReleaseDir=<folder>`. An APK signed that way is never given to anyone and is removed from the devices after the test.

## Test builds are another app

| | Release | Test build |
| --- | --- | --- |
| ID | `us.voidpoint.arqs.chat` | `us.voidpoint.arqs.chat.debug` |
| Name and icon | ARQS Chat, green (`ic_forest`, chosen in `app/build.gradle.kts`) | ARQS Chat Test, orange with "DEV" |
| Key | the owner's release key, alias `arqs-chat` | the [development key](build.md#development-signing-key) |

Both can be installed side by side and share nothing. Test builds up to 0.31.0 still had the release ID and the development key. **They have to be uninstalled before a release can be installed.**

## Steps

1. Raise `versionName` and `versionCode` in `app/build.gradle.kts`, write the `CHANGELOG.md` entry, commit, tag that commit `v<version>` and push both.
2. Build the unsigned APK from a clean checkout of the tag, with the [environment for builds](build.md), and copy it to a folder outside the repository.

   ```sh
   ./gradlew --offline --no-daemon -Pgroups -Preactions -Pvoice -PgroupFiles -Psvg -PlargePictures -ParqsMaven="$CHAT_MAVEN" :app:assembleRelease
   cp app/build/outputs/apk/release/app-release-unsigned.apk <folder>/arqs-chat-<version>-unsigned.apk
   ```

   Leave out the switch of a feature that is not to be in the release: `-Preactions`, `-Pvoice`, `-PgroupFiles`, `-Psvg` or `-PlargePictures`. Each works without the others.

3. Write `update.json` beside it. Test the build on devices with a throwaway key, including an update of the version before it: chats, contacts, trust and files must stay.
4. The owner signs it, in a terminal, from the checkout of the tag:

   ```sh
   scripts/sign-release.sh <folder>/arqs-chat-<version>-unsigned.apk
   ```

   Before it asks for the password it runs `scripts/release-check.py`, which refuses a release without kinds, with uncommitted changes, with a tag or version that does not match, and a test build. It names the features in the APK and those left out: compare them with the owner's decision. After signing, it compares the certificate with the inventory, runs the check again and writes `~/arqs-chat-builds/release/arqs-chat-<version>.apk`. It signs each version once.

5. After the owner's approval, publish. Only when step 4 said `SIGNED`:

   ```sh
   gh release create v<version> --verify-tag --title "ARQS Chat <version>" --notes-file <notes> \
     <folder>/arqs-chat-<version>.apk <folder>/update.json <folder>/THIRD-PARTY-NOTICES.txt
   ```

   Bring `THIRD-PARTY-NOTICES.txt` up to date first when a library was added or changed; `app/libraries.lockfile` lists what is in the APK. Do not mark a beta as a pre-release: the app ignores those.

6. Look at it the way the app does:

   ```sh
   scripts/release-check.py --published <version>
   ```

7. In an older installed version, tap **Check for updates** in Settings. The new version should be there with the right kinds.

`scripts/release-check-test.py` and `scripts/sign-release-test.sh` test the scripts, the second with disposable keys.
