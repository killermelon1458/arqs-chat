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

## Steps

1. Raise `versionName` and `versionCode` in `app/build.gradle.kts`, write the `CHANGELOG.md` entry, commit, tag that commit `v<version>` and push both.
2. Build the release APK from the clean checkout of the tag, and name it `arqs-chat-<version>.apk`.
3. Write `update.json` beside it, outside the repository.
4. Run the check. It refuses a release without kinds, with uncommitted changes, or with a tag or version that does not match.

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
