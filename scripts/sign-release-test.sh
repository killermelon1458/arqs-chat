#!/usr/bin/env bash
# Tests sign-release.sh with disposable keys: scripts/sign-release-test.sh <unsigned.apk>
# Needs a clean checkout of the version's tag and update.json beside the APK, like the real run. Never opens the owner's keystore.
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
apk="$(realpath "$1")"
jdk="${ARQS_JDK:-$HOME/.local/share/arqs-chat/jdk-21}"
t="$(mktemp -d)"; trap 'rm -rf "$t"' EXIT
export ANDROID_SIGNING_CENTRAL="$t/test.p12" ANDROID_SIGNING_INVENTORY="$t/INVENTORY.md" ANDROID_SIGNING_TEST_STDIN=1 ARQS_RELEASE_OUT="$t/out"
export TEST_PASSWORD="disposable-$RANDOM$RANDOM"
for alias in arqs-chat other; do
  "$jdk/bin/keytool" -genkeypair -storetype PKCS12 -keystore "$t/test.p12" -storepass:env TEST_PASSWORD -alias "$alias" \
    -keyalg RSA -keysize 2048 -validity 30 -dname "CN=Disposable $alias" 2>/dev/null
done
row() { # row <alias of the certificate that the inventory names>
  local fp; fp="$("$jdk/bin/keytool" -list -v -keystore "$t/test.p12" -storepass:env TEST_PASSWORD -alias "$1" | sed -n 's/^.*SHA256: //p' | head -1)"
  printf '| `arqs-chat` | ARQS Chat | `us.voidpoint.arqs.chat` | `%s` | test |\n' "$fp" > "$t/INVENTORY.md"
}
failed=0
case_() { # case_ <name> <expected exit 0|1> <expected words> <password> <apk>
  local out rc=0; out="$(printf '%s\n' "$4" | "$HERE/sign-release.sh" "$5" 2>&1)" || rc=1
  if [ "$rc" = "$2" ] && grep -q "$3" <<<"$out" && ! grep -qF "$TEST_PASSWORD" <<<"$out" && [ -z "$(ls -d "$t"/out/.signing-* 2>/dev/null)" ]
  then echo "ok   $1"; else echo "FAIL $1"; sed 's/^/     /' <<<"$out"; failed=1; fi
}
row other;     case_ "another certificate than the inventory" 1 "does not match the inventory" "$TEST_PASSWORD" "$apk"
row arqs-chat; case_ "a wrong password" 1 "wrong password" wrong-password "$apk"
[ -z "$(ls "$t/out" 2>/dev/null)" ] || { echo "FAIL something was written"; failed=1; }
case_ "signed" 0 "^SIGNED: $t/out/arqs-chat-" "$TEST_PASSWORD" "$apk"
case_ "a version is signed once" 1 "exists already" "$TEST_PASSWORD" "$apk"
signed="$(ls "$t"/out/*.apk)"; mkdir "$t/again"; cp "$(dirname "$apk")/update.json" "$t/again/"; cp "$signed" "$t/again/in.apk"; rm "$signed"
case_ "an APK that is already signed" 1 "expected an unsigned APK" "$TEST_PASSWORD" "$t/again/in.apk"
rm "$t/again/update.json"; case_ "no update.json" 1 "update.json is missing" "$TEST_PASSWORD" "$t/again/in.apk"
exit $failed
