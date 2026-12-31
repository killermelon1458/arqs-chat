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

The key belongs to the owner. No build and no agent creates it, and it never goes into a repository. **Whoever has the key can publish updates that phones accept, and without it nobody can ever update an installed app again.** The old and the new version must be signed with the same key.

Create it once, on Gateway. It asks for a new password twice; use at least 16 characters.

```sh
mkdir -p -m 700 ~/.config/arqs-chat/release
cd ~/.config/arqs-chat/release
~/.local/share/arqs-chat/jdk-21/bin/keytool -genkeypair -storetype PKCS12 -keystore release.p12 \
  -alias arqs-chat -keyalg RSA -keysize 4096 -validity 36500 -dname "CN=ARQS Chat"
(umask 077; read -rsp "The same password again: " p; printf '%s\n' "$p" > password)
chmod 600 release.p12 password
```

The build finds `release.p12` and `password` there by itself; `-PchatReleaseDir=<folder>` names another folder. Without them the release APK is unsigned and cannot be installed.

**Back it up before the first release.** Keep `release.p12` in two places away from Gateway, such as an encrypted USB stick and a password manager that takes files, and the password in the password manager. Test the backup by reading it from there:

```sh
~/.local/share/arqs-chat/jdk-21/bin/keytool -list -keystore <copy of release.p12>
```

It shows the alias `arqs-chat` and a SHA-256 fingerprint. Write that fingerprint down; `scripts/release-check.py` prints the key of each APK in the same form without colons.

## Test builds are another app

| | Release | Test build |
| --- | --- | --- |
| ID | `us.voidpoint.arqs.chat` | `us.voidpoint.arqs.chat.debug` |
| Name and icon | ARQS Chat, green (`ic_forest`, chosen in `app/build.gradle.kts`) | ARQS Chat Test, orange with "DEV" |
| Key | the owner's release key | the [development key](build.md#development-signing-key) |

Both can be installed side by side and share nothing. Test builds up to 0.31.0 still had the release ID and the development key. **They have to be uninstalled before a release can be installed.**

## Steps

1. Raise `versionName` and `versionCode` in `app/build.gradle.kts`, write the `CHANGELOG.md` entry, commit, tag that commit `v<version>` and push both.
2. Build the release APK from the clean checkout of the tag, with the [environment for builds](build.md), and copy it to `arqs-chat-<version>.apk`.

   ```sh
   ./gradlew --offline --no-daemon -Pgroups -Preactions -Pvoice -PgroupFiles -Psvg -ParqsMaven="$CHAT_MAVEN" :app:assembleRelease
   cp app/build/outputs/apk/release/app-release.apk <folder>/arqs-chat-<version>.apk
   ```

   Leave out the switch of a feature that is not to be in the release: `-Preactions`, `-Pvoice`, `-PgroupFiles` or `-Psvg`. Each works without the others.

3. Write `update.json` beside it, outside the repository.
4. Run the check. It names the features in the APK and those left out: compare them with the owner's decision. It refuses a release without kinds, with uncommitted changes, with a tag or version that does not match, and a test build or one signed with the development key.

   ```sh
   scripts/release-check.py <folder>/arqs-chat-<version>.apk <folder>/update.json
   ```

5. After the owner's approval, publish. Only when step 4 said `ready`:

   ```sh
   gh release create v<version> --verify-tag --title "ARQS Chat <version>" --notes-file <notes> \
     <folder>/arqs-chat-<version>.apk <folder>/update.json
   ```

6. Look at it the way the app does:

   ```sh
   scripts/release-check.py --published <version>
   ```

7. In an older installed version, tap **Check for updates** in Settings. The new version should be there with the right kinds.

`scripts/release-check-test.py` tests the script.
