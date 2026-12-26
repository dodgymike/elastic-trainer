#!/usr/bin/env bash
# Save a screenshot of the emulator to docs/screenshots/<name>.png
set -euo pipefail
cd "$(dirname "$0")/.."
. scripts/env.sh
mkdir -p docs/screenshots
adb exec-out screencap -p > "docs/screenshots/${1:?name}.png"
echo "docs/screenshots/$1.png"
