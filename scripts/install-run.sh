#!/usr/bin/env bash
# Build the debug APK, install it on the running emulator and launch it.
set -euo pipefail
cd "$(dirname "$0")/.."
. scripts/env.sh
(cd android && ./gradlew -q assembleDebug)
adb install -r android/app/build/outputs/apk/debug/app-debug.apk >/dev/null
adb shell am start -n com.elasticninja.trainer/.MainActivity >/dev/null
echo launched
