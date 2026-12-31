#!/usr/bin/env bash
# Signs an unsigned release APK with the owner's key. Only the owner runs it, in a terminal:
#
#   scripts/sign-release.sh <unsigned.apk>
#
# Run it from a clean checkout of the version's tag. update.json has to be beside the APK. Everything that can be
# checked without the key is checked first, then the owner types the password of the central keystore once. The
# signed APK goes to ~/arqs-chat-builds/release (or $ARQS_RELEASE_OUT). See docs/implementation/RELEASING.md.
set -euo pipefail
umask 077

ALIAS=arqs-chat
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT="${ARQS_RELEASE_OUT:-$HOME/arqs-chat-builds/release}"
export ANDROID_SIGNING_CENTRAL="${ANDROID_SIGNING_CENTRAL:-$HOME/.config/obtuse/signing/voidpoint-release.p12}"
export ANDROID_SIGNING_INVENTORY="${ANDROID_SIGNING_INVENTORY:-$HOME/.local/state/android-signing/INVENTORY.md}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export JAVA_HOME="${ARQS_JDK:-$HOME/.local/share/arqs-chat/jdk-21}"
export PATH="$JAVA_HOME/bin:$PATH"
RUN="${ANDROID_SIGNING_RUN:-$HOME/.local/bin/android-signing-run}"

die() { echo "NOT SIGNED: $*" >&2; exit 1; }
[ $# -eq 1 ] || die "usage: scripts/sign-release.sh <unsigned.apk>"
unsigned="$1"
update="$(dirname "$unsigned")/update.json"
for file in "$unsigned" "$update" "$ANDROID_SIGNING_CENTRAL" "$ANDROID_SIGNING_INVENTORY" "$RUN"; do
  [ -f "$file" ] || die "$file is missing"
done
tools="$(find "$ANDROID_HOME/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)"
[ -x "$tools/apksigner" ] && [ -x "$tools/zipalign" ] || die "no Android build tools in $ANDROID_HOME"
version="$(sed -n 's/^ *versionName = "\(.*\)"$/\1/p' "$HERE/../app/build.gradle.kts")"
name="arqs-chat-$version.apk"
[ ! -e "$OUT/$name" ] || die "$OUT/$name exists already; a version is signed once"

# The same row that android-signing-run compares the key with.
expected="$(awk -F'|' -v a="\`$ALIAS\`" '{gsub(/^ +| +$/,"",$2)} $2==a {gsub(/[` :]/,"",$5); print tolower($5); exit}' "$ANDROID_SIGNING_INVENTORY")"
[[ "$expected" =~ ^[0-9a-f]{64}$ ]] || die "$ALIAS has no certificate in $ANDROID_SIGNING_INVENTORY"

mkdir -p "$OUT"
work="$(mktemp -d "$OUT/.signing-XXXXXX")"
trap 'rm -rf "$work"' EXIT
mkdir "$work/given" "$work/aligned" "$work/signed"

# Everything but the signature has to be right before the owner is asked for the password.
# The APK as it was given is looked at, because aligning would drop a signature it already has.
cp "$unsigned" "$work/given/$name"
before="$("$HERE/release-check.py" "$work/given/$name" "$update" || true)"
problems="$(grep '^NOT READY' <<<"$before" || true)"
[ "$problems" = "NOT READY: the APK is not signed" ] || { echo "$before" >&2; die "expected an unsigned APK that is otherwise ready"; }
"$tools/zipalign" -P 16 4 "$work/given/$name" "$work/aligned/$name" || die "the APK cannot be aligned"

echo "ARQS Chat $version is ready to be signed."
echo
echo ">>> Type the password of the central keystore now, then press Enter. Nothing is shown while you type."
# The password reaches apksigner through the environment only, and no other program.
"$RUN" "$ALIAS" -- "$tools/apksigner" sign --ks "$ANDROID_SIGNING_CENTRAL" --ks-type PKCS12 --ks-key-alias "$ALIAS" \
  --ks-pass env:ANDROID_SIGNING_STORE_PASSWORD --key-pass env:ANDROID_SIGNING_KEY_PASSWORD \
  --v4-signing-enabled false --out "$work/signed/$name" "$work/aligned/$name" ||
  die "see the line above. After a wrong password, just run the same command again"

found="$("$tools/apksigner" verify --print-certs "$work/signed/$name" | sed -n 's/^.*certificate SHA-256 digest: //p')"
[ "$found" = "$expected" ] || die "the APK has another certificate than the inventory: $found"
"$tools/zipalign" -c -P 16 4 "$work/signed/$name" >/dev/null || die "the signed APK is not aligned"
"$HERE/release-check.py" "$work/signed/$name" "$update" || die "the signed APK did not pass the check"
mv -n "$work/signed/$name" "$OUT/$name"
[ ! -e "$work/signed/$name" ] || die "$OUT/$name exists already"

echo
echo "SIGNED: $OUT/$name"
echo "Certificate SHA-256: $(sed 's/../&:/g; s/:$//' <<<"${found^^}")"
