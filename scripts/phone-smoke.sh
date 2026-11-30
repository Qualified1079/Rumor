#!/usr/bin/env bash
# End-to-end smoke over the real LAN: this branch's debug app on a USB phone
# and this branch's :node on the PC, one broadcast each way.
#
#   scripts/phone-smoke.sh <pc-lan-ip> [serial]
#
# Passes when (1) a broadcast from the PC node lands in the phone's Room DB and
# (2) the PC node receives a SELF_PRESENCE from the phone. Exit 0 on pass.
# The phone must be on the PC's LAN subnet and USB-debug authorized; the app's
# identity must already exist (RUMOR_PASSPHRASE, default "passphrase1").
# Windows/Git Bash and Linux. Does not uninstall the app (identity survives).
set -euo pipefail
export MSYS_NO_PATHCONV=1

BIND="${1:?usage: phone-smoke.sh <pc-lan-ip> [serial]}"
SERIAL="${2:-}"
PASS="${RUMOR_PASSPHRASE:-passphrase1}"
PKG=com.rumor.mesh.debug
HTTP=8189
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ADB="${ADB:-$(command -v adb || echo "${LOCALAPPDATA:-}/Android/Sdk/platform-tools/adb.exe")}"
adb_() { if [ -n "$SERIAL" ]; then "$ADB" -s "$SERIAL" "$@"; else "$ADB" "$@"; fi; }
WORK="$(mktemp -d)"
# Path conversion is off (adb shell needs that), so hand native tools native paths.
native() { if command -v cygpath >/dev/null; then cygpath -m "$1"; else echo "$1"; fi; }
NODE_PID=""
cleanup() {
  if [ -n "$NODE_PID" ]; then kill "$NODE_PID" 2>/dev/null || true; wait "$NODE_PID" 2>/dev/null || true; fi
  rm -rf "$WORK" 2>/dev/null || true
}
trap cleanup EXIT
fail() { echo "FAIL: $*" >&2; exit 1; }
# Retries the command in the remaining args until it succeeds or $1 seconds pass.
wait_for() {
  local deadline=$(( $(date +%s) + $1 )); shift
  until "$@"; do [ "$(date +%s)" -ge "$deadline" ] && return 1; sleep 1; done
}

adb_ get-state >/dev/null 2>&1 || fail "no authorized device (adb devices -l)"

echo "== build"
(cd "$ROOT" && ./gradlew :app:assembleDebug :node:jar -q)
# A running JVM reads classes lazily from its jar: run from a copy so a later
# rebuild cannot break this node mid-run.
cp "$ROOT/node/build/libs/node.jar" "$WORK/node.jar"

echo "== install (keeps data)"
APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
# adb.exe needs a Windows path; path conversion is off for the adb shell calls.
adb_ install -r "$(native "$APK")" >/dev/null

echo "== launch + unlock"
adb_ shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
UI=""
# One UI dump into $UI; fails unless it shows the unlock button (a dump taken
# mid-animation comes back empty, so this is retried).
dump_ui() {
  adb_ shell rm -f /sdcard/rumor-ui.xml >/dev/null 2>&1 || true
  adb_ shell uiautomator dump /sdcard/rumor-ui.xml >/dev/null 2>&1 || true
  UI=$(adb_ shell cat /sdcard/rumor-ui.xml 2>/dev/null | tr '>' '\n') || true
  grep -q 'text="Unlock"' <<<"$UI"
}
# Centre of the node whose text is $1 in $UI; empty if absent.
centre_of() {
  grep "text=\"$1\"" <<<"$UI" | head -1 | grep -o 'bounds="[^"]*"' | tr -c '0-9\n' ' ' |
    awk 'NF == 4 {print int(($1+$3)/2), int(($2+$4)/2)}'
}
if wait_for 15 dump_ui; then
  read -r fx fy <<<"$(centre_of Passphrase)" || true
  read -r ux uy <<<"$(centre_of Unlock)" || true
  [ -n "${fx:-}" ] && [ -n "${ux:-}" ] || fail "unlock screen without a passphrase field"
  adb_ shell input tap "$fx" "$fy"
  adb_ shell input text "$PASS"
  adb_ shell input tap "$ux" "$uy"
  wait_for 20 sh -c '! "$0" shell uiautomator dump /sdcard/rumor-ui.xml >/dev/null 2>&1 || ! "$0" shell cat /sdcard/rumor-ui.xml | grep -q "text=\"Unlock\""' "$ADB" ||
    fail "still on the unlock screen (wrong RUMOR_PASSPHRASE?)"
else
  echo "   (no unlock screen; assuming already unlocked)"
fi

echo "== PC node on $BIND"
java -jar "$(native "$WORK/node.jar")" --bind "$BIND" --http "$HTTP" --data "$(native "$WORK/data")" --quiet </dev/null >"$WORK/node.log" 2>&1 &
NODE_PID=$!
status() { curl -s -m 3 "http://127.0.0.1:$HTTP/status" || true; }
has_peer() { status | grep -q 'peers=[1-9]'; }
wait_for 120 has_peer || fail "phone never connected to the PC node over LAN: $(status)
--- node log ---
$(tail -20 "$WORK/node.log")"
echo "   $(status)"

TOKEN="smoke-$(date +%s)-$RANDOM"
echo "== PC -> phone broadcast ($TOKEN)"
code=$(curl -s -m 10 -o /dev/null -w '%{http_code}' --data "text=$TOKEN" "http://127.0.0.1:$HTTP/send" || true)
[ "$code" = 303 ] || fail "node /send returned $code"
phone_has() { adb_ exec-out run-as "$PKG" sh -c 'cat databases/rumor.db databases/rumor.db-wal 2>/dev/null' | grep -a -q "$TOKEN"; }
wait_for 120 phone_has || fail "broadcast never reached the phone's DB"
echo "   on the phone"

echo "== phone -> PC presence"
# The node's own beacons are never tallied as received, so any is the phone's.
got_presence() { curl -s -m 3 "http://127.0.0.1:$HTTP/counts" | grep -q 'SELF_PRESENCE from'; }
wait_for 180 got_presence || fail "no SELF_PRESENCE from the phone reached the PC node"
echo "   $(curl -s -m 3 "http://127.0.0.1:$HTTP/counts" | grep 'SELF_PRESENCE from' | head -2 | tr '\n' ' ')"

echo "PASS"
