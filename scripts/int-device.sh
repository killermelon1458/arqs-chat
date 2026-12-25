#!/usr/bin/env bash
# INT device cases for one phone. Offline, no reboot. See docs/implementation/INT_DEVICE_CASES.md.
#
#   scripts/int-device.sh SERIAL [TEST_APK]
#
# Touches only the test package, plus forced Doze, a simulated unplugged battery and standby of that
# package, all restored on exit. Refuses to run if the test package is already installed.
set -euo pipefail

SERIAL="${1:?usage: int-device.sh SERIAL [TEST_APK]}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APK="${2:-$ROOT/android-runtime/build/outputs/apk/androidTest/debug/android-runtime-debug-androidTest.apk}"
ADB="${ADB:-${ANDROID_HOME:-$HOME/Android/Sdk}/platform-tools/adb}"
PKG=us.voidpoint.arqs.chat.runtime.test
RUNNER="$PKG/androidx.test.runner.AndroidJUnitRunner"
CLASSES=us.voidpoint.arqs.chat.runtime.qualification
# AndroidWorkScheduler.PERIODIC and DUE.
JOB_PERIODIC=$((0x41520001))
JOB_DUE=$((0x41520002))
LOGS="${INT_LOG_DIR:-$HOME/logs/arqs-chat/INT-DEVICE/$SERIAL-$(date +%Y%m%dT%H%M%S)}"

INSTALLED=0
IDLE_FORCED=0
BATTERY_FAKED=0
STANDBY_SET=0
HOLD_PID=""
PASSED=0
RESTORE_FAILED=0
FAILED=0
SKIPPED=0

# The serial is named on every call; stdin is closed so adb cannot consume the script's.
adb_() { timeout "${ADB_TIMEOUT:-300}" "$ADB" -s "$SERIAL" "$@" </dev/null; }
sh_() { adb_ shell "$@" | tr -d '\r'; }

note() { printf '%s\n' "$*" | tee -a "$LOGS/summary.txt"; }
pass() { PASSED=$((PASSED + 1)); note "PASS $1"; }
fail() { FAILED=$((FAILED + 1)); note "FAIL $1"; }
skip() { SKIPPED=$((SKIPPED + 1)); note "SKIP $1"; }

wake() { sh_ input keyevent KEYCODE_WAKEUP >/dev/null || true; }

restore_idle() {
    if [ "$IDLE_FORCED" = 1 ]; then
        sh_ dumpsys deviceidle unforce >/dev/null && IDLE_FORCED=0 || { RESTORE_FAILED=1; note "WARNING: deviceidle unforce failed"; }
    fi
}

restore_standby() {
    if [ "$STANDBY_SET" = 1 ]; then
        if [ "$SDK" -ge 28 ]; then
            sh_ am set-standby-bucket --user 0 "$PKG" active >/dev/null || true
        else
            sh_ am set-inactive --user 0 "$PKG" false >/dev/null || true
        fi
        STANDBY_SET=0
    fi
    if [ "$BATTERY_FAKED" = 1 ]; then
        sh_ dumpsys battery reset >/dev/null && BATTERY_FAKED=0 || { RESTORE_FAILED=1; note "WARNING: battery reset failed"; }
    fi
}

cleanup() {
    local status=$?
    trap - EXIT
    trap '' INT TERM HUP
    set +e
    [ -n "$HOLD_PID" ] && kill "$HOLD_PID" 2>/dev/null
    restore_idle
    restore_standby
    if [ "$INSTALLED" = 1 ]; then
        sh_ am force-stop --user 0 "$PKG" >/dev/null
        sh_ pm uninstall --user 0 "$PKG" >/dev/null || { RESTORE_FAILED=1; note "WARNING: uninstall of $PKG failed"; }
        wake
    fi
    [ "$RESTORE_FAILED" = 0 ] || status=3
    exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

# Keeps only the lines logged by one test process.
collect_log() { # pid name
    [ -n "$1" ] || return 0
    adb_ logcat -d --pid="$1" >"$LOGS/$2.logcat" 2>&1 || true
}

status_of() { sed -n "s/^INSTRUMENTATION_STATUS: int\.$2=//p" "$1" | tail -1; }

# instrument LABEL Class#method [am args...]; the method name is also the phase.
instrument() {
    local label=$1 target=$2 out="$LOGS/$1.txt"
    shift 2
    wake
    adb_ shell am instrument --user 0 -w -r -e class "$CLASSES.$target" -e intPhase "${target#*#}" "$@" "$RUNNER" \
        2>&1 | tr -d '\r' >"$out" || true
    collect_log "$(status_of "$out" pid)" "$label"
    grep -E '^INSTRUMENTATION_STATUS: int\.' "$out" | sed 's/^INSTRUMENTATION_STATUS: int\./     /' |
        grep -v '     pid=' | tee -a "$LOGS/summary.txt" || true
    if grep -q '^INSTRUMENTATION_STATUS_CODE: -[34]$' "$out"; then
        skip "$label"
    elif grep -q '^OK (1 test)' "$out"; then
        pass "$label"
    else
        fail "$label (see $out)"
        return 1
    fi
}

force_run() { # job id, label
    local out
    out="$(sh_ cmd jobscheduler run -f -u 0 "$PKG" "$1" 2>&1 || true)"
    printf '%s\n' "$out" >"$LOGS/$2.txt"
    sleep 5
    collect_log "$(sh_ pidof "$PKG" || true)" "$2"
    if printf '%s' "$out" | grep -q 'Running job'; then pass "$2"; else fail "$2: $out"; fi
}

mkdir -p "$LOGS"
[ -f "$APK" ] || { echo "no test APK at $APK" >&2; exit 2; }
[ "$(adb_ get-state)" = device ] || { echo "$SERIAL is not ready" >&2; exit 2; }
SDK="$(sh_ getprop ro.build.version.sdk)"
note "serial=$SERIAL model=$(sh_ getprop ro.product.model) sdk=$SDK apk=$(sha256sum "$APK" | cut -d' ' -f1)"
if sh_ dumpsys package "$PKG" | grep -qF "Package [$PKG]"; then
    echo "$PKG is already installed on $SERIAL; not touching it" >&2
    exit 2
fi
INSTALLED=1
adb_ install --user 0 -t "$APK" >"$LOGS/install.txt" 2>&1 || { cat "$LOGS/install.txt" >&2; exit 2; }

instrument backup-rules 'BackupRulesTest#everyDomainIsExcluded' || true

# Process death: jobs registered, state seeded, then the live process is force-stopped.
instrument job-register 'JobSchedulingTest#register' || true

wake
timeout 300 "$ADB" -s "$SERIAL" shell am instrument --user 0 -w -r -e class "$CLASSES.ProcessDeathTest#seed" \
    -e intPhase seed -e intHold true "$RUNNER" </dev/null >"$LOGS/seed.txt" 2>&1 &
HOLD_PID=$!
ready=""
for _ in $(seq 1 120); do
    ready="$(tr -d '\r' <"$LOGS/seed.txt" | sed -n 's/^INSTRUMENTATION_STATUS: int\.ready=//p')"
    [ -n "$ready" ] && break
    kill -0 "$HOLD_PID" 2>/dev/null || break
    sleep 1
done
if [ -n "$ready" ]; then
    collect_log "$ready" seed
    sh_ am force-stop --user 0 "$PKG"
    wait "$HOLD_PID" || true
    HOLD_PID=""
    grep 'keystore_keys_added_by_one_pairing' "$LOGS/seed.txt" | tr -d '\r' |
        sed 's/^INSTRUMENTATION_STATUS: int\./     /' | tee -a "$LOGS/summary.txt" || true
    if [ "$(sh_ pidof "$PKG" || true)" != "$ready" ]; then pass "seed-and-kill"; else fail "seed-and-kill: still running"; fi

    instrument jobs-restored-after-force-stop 'JobSchedulingTest#restoreAfterForceStop' || true
    instrument state-after-process-death 'ProcessDeathTest#verify' || true
    instrument jobs-survive-process-death 'JobSchedulingTest#present' || true

    force_run "$JOB_DUE" job-forced-run-due
    force_run "$JOB_PERIODIC" job-forced-run-periodic
    instrument jobs-after-forced-run 'JobSchedulingTest#afterRun' || true

    # Forced Doze.
    instrument jobs-register-for-doze 'JobSchedulingTest#register' || true
    IDLE_FORCED=1
    idle="$(sh_ dumpsys deviceidle force-idle 2>&1 || true)"
    if printf '%s' "$idle" | grep -q 'forced in to deep idle'; then
        instrument doze 'ProcessDeathTest#restricted' -e intExpectIdle true || true
    else
        skip "doze: $idle"
    fi
    restore_idle
    wake
    note "     deviceidle after restore: deep=$(sh_ dumpsys deviceidle get deep || true)"
    instrument jobs-after-doze 'JobSchedulingTest#present' || true

    # App standby of this package; the battery is reported unplugged so that it applies.
    BATTERY_FAKED=1
    sh_ dumpsys battery unplug >/dev/null
    STANDBY_SET=1
    if [ "$SDK" -ge 28 ]; then
        sh_ am set-standby-bucket --user 0 "$PKG" rare >/dev/null || true
        note "     standby bucket: $(sh_ am get-standby-bucket --user 0 "$PKG" || true)"
    else
        sh_ am set-inactive --user 0 "$PKG" true >/dev/null || true
        note "     $(sh_ am get-inactive --user 0 "$PKG" || true)"
    fi
    instrument standby 'ProcessDeathTest#restricted' || true
    restore_standby
    instrument jobs-after-standby 'JobSchedulingTest#present' || true
else
    fail "seed-and-kill: seed never became ready (see $LOGS/seed.txt); dependent cases not run"
    kill "$HOLD_PID" 2>/dev/null || true
    HOLD_PID=""
fi

instrument jobs-cancelled-without-enrollment 'JobSchedulingTest#cancelWithoutEnrollment' || true

# Notifications. The permission is granted to the test package only and goes with the uninstall.
if [ "$SDK" -ge 33 ]; then
    instrument notification-without-permission 'NotificationDeviceTest#nothingPostedWithoutPermission' || true
    sh_ pm grant --user 0 "$PKG" android.permission.POST_NOTIFICATIONS
fi
instrument notification-privacy 'NotificationDeviceTest#privateNotificationWithGenericPublicVersion' || true
instrument notification-once 'NotificationDeviceTest#storedMessageIsAnnouncedOnce' || true

note "passed=$PASSED failed=$FAILED skipped=$SKIPPED logs=$LOGS"
[ "$FAILED" = 0 ]
