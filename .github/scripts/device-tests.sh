#!/usr/bin/env bash
set -euo pipefail

APK="${1:?Usage: device-tests.sh <apk> <out_dir> [cycles]}"
OUT_DIR="${2:?Usage: device-tests.sh <apk> <out_dir> [cycles]}"
CYCLES="${3:-5}"
RUNTIME_APK="${4:?Usage: device-tests.sh <scheduler-apk> <out_dir> [cycles] <runtime-apk>}"
PKG="com.infinity.dailygroupmessenger"
ACTIVITY="${PKG}/.ui.MainActivity"

mkdir -p "$OUT_DIR/ci-logs" "$OUT_DIR/ci-status"

record() {
  local id="$1" status="$2" rc="$3" desc="$4"
  printf '%s\t%s\t%s\t%s\n' "$id" "$status" "$rc" "$desc" > "$OUT_DIR/ci-status/${id}.tsv"
}

adb wait-for-device
adb logcat -c || true

echo "=== Installing APK ==="
if adb install -r -g "$RUNTIME_APK" > "$OUT_DIR/ci-logs/runtime-install.log" 2>&1 && \
   adb install -r -g "$APK" > "$OUT_DIR/ci-logs/install.log" 2>&1; then
  record emulator-install PASS 0 "Installed Python runtime companion and scheduler APK on Android 14 emulator"
else
  record emulator-install FAIL 1 "Failed to install runtime companion or scheduler APK"
  cat "$OUT_DIR/ci-logs/runtime-install.log" "$OUT_DIR/ci-logs/install.log" || true
  exit 1
fi

echo "=== Cold Launch ==="
adb shell am start -W -n "$ACTIVITY" > "$OUT_DIR/ci-logs/launch.log" 2>&1
sleep 3
PID=$(adb shell pidof "$PKG" | tr -d '\r\n' || true)
if [[ -n "$PID" ]]; then
  record emulator-launch PASS 0 "Cold launch succeeded (pid=$PID)"
else
  record emulator-launch FAIL 1 "App process not running after cold launch"
fi

echo "=== Lifecycle Cycles ($CYCLES) ==="
CYCLE_OK=1
adb shell settings put system accelerometer_rotation 0 || true
for i in $(seq 1 "$CYCLES"); do
  echo "Cycle $i/$CYCLES..."
  adb shell input keyevent KEYCODE_HOME
  sleep 1
  adb shell am start -W -n "$ACTIVITY" > /dev/null 2>&1
  sleep 1
  adb shell settings put system user_rotation 1 || true
  sleep 1
  adb shell settings put system user_rotation 0 || true
  sleep 1
  adb shell input keyevent KEYCODE_SLEEP
  sleep 1
  adb shell input keyevent KEYCODE_WAKEUP
  adb shell wm dismiss-keyguard || true
  sleep 1

  PID=$(adb shell pidof "$PKG" | tr -d '\r\n' || true)
  if [[ -z "$PID" ]]; then
    CYCLE_OK=0
    echo "App died during cycle $i" >> "$OUT_DIR/ci-logs/lifecycle.log"
    break
  fi
done

if [[ "$CYCLE_OK" -eq 1 ]]; then
  record emulator-lifecycle PASS 0 "Survived $CYCLES background/rotate/lock cycles"
else
  record emulator-lifecycle FAIL 1 "App process died during lifecycle stress cycles"
fi

echo "=== Process Restart Smoke Check ==="
adb shell am force-stop "$PKG"
sleep 1
adb shell am start -W -n "$ACTIVITY" > "$OUT_DIR/ci-logs/restart.log" 2>&1
sleep 2
PID=$(adb shell pidof "$PKG" | tr -d '\r\n' || true)
if [[ -n "$PID" ]]; then
  record emulator-restart PASS 0 "Process force-stop + cold restart succeeded (pid=$PID)"
else
  record emulator-restart FAIL 1 "App failed to relaunch after force-stop"
fi

echo "=== TDLib Native Smoke Check ==="
adb shell run-as "$PKG" am broadcast --user 0 -n "${PKG}/.debug.TdSmokeReceiver" -a "${PKG}.TDLIB_SMOKE" > "$OUT_DIR/ci-logs/tdlib-smoke-broadcast.log" 2>&1 || true
SMOKE_RESULT=""
for _ in $(seq 1 30); do
  adb logcat -d > "$OUT_DIR/ci-logs/tdlib-smoke.log" 2>&1 || true
  if grep -q "TDLIB_SMOKE_OK" "$OUT_DIR/ci-logs/tdlib-smoke.log"; then SMOKE_RESULT="OK"; break; fi
  if grep -q "TDLIB_SMOKE_FAIL" "$OUT_DIR/ci-logs/tdlib-smoke.log"; then SMOKE_RESULT="FAIL"; break; fi
  sleep 2
done
if [[ "$SMOKE_RESULT" == "OK" ]]; then
  record emulator-tdlib PASS 0 "TDLib native library loaded and a client initialised"
else
  echo "TDLib smoke broadcast output:"
  cat "$OUT_DIR/ci-logs/tdlib-smoke-broadcast.log" || true
  echo "Relevant emulator logcat lines:"
  grep -E "TdSmoke|TDLib|tdlib|AndroidRuntime|Permission Denial|Permission denied" \
    "$OUT_DIR/ci-logs/tdlib-smoke.log" | tail -n 120 || true
  record emulator-tdlib FAIL 1 "TDLib smoke check failed (${SMOKE_RESULT:-timeout}); see tdlib-smoke.log"
fi

adb exec-out screencap -p > "$OUT_DIR/final-screen.png" || true
adb logcat -d > "$OUT_DIR/messenger-logcat.txt" || true
adb logcat -d -b crash > "$OUT_DIR/logcat-crash.txt" || true

# Only count crashes/ANRs of THIS app (system processes on the emulator can crash for unrelated reasons).
CRASHED=0
for f in "$OUT_DIR/messenger-logcat.txt" "$OUT_DIR/logcat-crash.txt"; do
  [[ -s "$f" ]] || continue
  if grep -A4 "FATAL EXCEPTION" "$f" | grep -q "Process: ${PKG}"; then CRASHED=1; fi
  if grep -q "ANR in ${PKG}" "$f"; then CRASHED=1; fi
done
if [[ "$CRASHED" -eq 1 ]]; then
  record emulator-crash-check FAIL 1 "Detected crash or ANR of ${PKG} in emulator logcat"
else
  record emulator-crash-check PASS 0 "Zero app crashes or ANRs detected in logcat"
fi
