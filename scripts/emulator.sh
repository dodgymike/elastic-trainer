#!/usr/bin/env bash
# Boot the 'trainer' AVD headless (creating it on first use) and wait for boot to complete.
set -euo pipefail
. "$(dirname "$0")/env.sh"
AVD=trainer
IMG="system-images;android-35;google_apis;arm64-v8a"
if ! emulator -list-avds | grep -qx "$AVD"; then
  echo no | "$(dirname "$ANDROID_CLI")/avdmanager" create avd -n "$AVD" -k "$IMG" -d pixel_7
fi
if ! adb devices | grep -q "^emulator-"; then
  nohup emulator -avd "$AVD" -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect \
    -no-snapshot-save > "${TMPDIR:-/tmp}/trainer-emulator.log" 2>&1 &
fi
adb wait-for-device
until [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do sleep 2; done
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
echo "emulator ready: $(adb devices | grep emulator- | cut -f1)"
