#!/usr/bin/env bash
# Build the release APK (R8, D27) and print its path and signing state. No secrets are printed.
# Usage: scripts/release.sh [handover page]   (or HANDOVER_PAGE=...; extra gradle args via GRADLE_ARGS)
set -euo pipefail
cd "$(dirname "$0")/.."
. scripts/env.sh
page="${1:-${HANDOVER_PAGE:-}}"
# Gradle runs in android/, so a relative page (relative to the repo root, as before D33) is made absolute.
case "$page" in /*|"") ;; *) page="$PWD/$page" ;; esac
args=(assembleRelease)
[ -n "$page" ] && args+=("-Phandover.page=$page")
# shellcheck disable=SC2206
args+=(${GRADLE_ARGS:-})
dir=android/app/build/outputs/apk/release
# AGP names it app-release.apk when signed, app-release-unsigned.apk otherwise: clear both so a stale one never shows.
rm -f "$dir"/app-release.apk "$dir"/app-release-unsigned.apk
(cd android && ./gradlew -q "${args[@]}")
apk=$(ls "$dir"/app-release.apk "$dir"/app-release-unsigned.apk 2>/dev/null | head -1 || true)
[ -n "$apk" ] || { echo "no release APK in $dir" >&2; exit 1; }
echo "APK: $PWD/$apk ($(du -k "$apk" | cut -f1) KB)"
echo "R8 mapping (keep one per installed build): $PWD/android/app/build/outputs/mapping/release/mapping.txt"
apksigner=$(ls -d "$ANDROID_HOME"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1 || true)
if [ -z "$apksigner" ]; then echo "signing: unknown (apksigner not found)"; exit 0; fi
if out=$("$apksigner" verify --print-certs "$apk" 2>&1); then
  echo "signing: signed"
  printf '%s\n' "$out" | grep -E "certificate DN|SHA-256 digest" || true
  if printf '%s\n' "$out" | grep -q "CN=Android Debug"; then echo "WARNING: debug key; for local testing only"; fi
else
  echo "signing: UNSIGNED (add keystore.properties, or -Prelease.debugSign=true for local testing)"
fi
