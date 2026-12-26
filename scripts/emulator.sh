#!/usr/bin/env bash
# Boot the 'trainer' AVD headless (creating it on first use) and wait for boot to complete.
set -euo pipefail
. "$(dirname "$0")/env.sh"
AVD=trainer
IMG_DIR="system-images/android-35/google_apis/arm64-v8a"
AVD_DIR="$HOME/.android/avd/$AVD.avd"
# Written by hand: avdmanager can't see images installed by the new `android` CLI, and
# `android emulator create` downloads a second (~1.5 GB) image. 2 GB data partition (disk is tight).
if [ ! -f "$AVD_DIR/config.ini" ]; then
  mkdir -p "$AVD_DIR"
  printf 'avd.ini.encoding=UTF-8\npath=%s\ntarget=android-35\n' "$AVD_DIR" > "$HOME/.android/avd/$AVD.ini"
  cat > "$AVD_DIR/config.ini" <<CFG
AvdId=$AVD
avd.ini.displayname=Trainer Pixel
abi.type=arm64-v8a
hw.cpu.arch=arm64
image.sysdir.1=$IMG_DIR/
tag.id=google_apis
tag.display=Google APIs
hw.lcd.width=1080
hw.lcd.height=2400
hw.lcd.density=420
hw.ramSize=2048
disk.dataPartition.size=2G
hw.keyboard=yes
hw.gpu.enabled=yes
hw.gpu.mode=swiftshader_indirect
hw.audioOutput=yes
fastboot.forceColdBoot=yes
CFG
fi
if ! adb devices | grep -q "^emulator-"; then
  nohup emulator -avd "$AVD" -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect \
    -no-snapshot-save -partition-size 2048 > "${TMPDIR:-/tmp}/trainer-emulator.log" 2>&1 &
fi
adb wait-for-device
until [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do sleep 2; done
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
echo "emulator ready: $(adb devices | grep emulator- | cut -f1)"
