#!/usr/bin/env bash
# Golden check: regenerates the poses in the sandboxed child and diffs the committed pose file.
# Usage: scripts/check-handover.sh [path/to/index.html]   (default: the main checkout's design/handover/index.html)
set -uo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
. "$root/scripts/handover-lib.sh"
html="${1:-$(main_checkout "$root")/design/handover/index.html}"
out="$(mktemp -d)"; trap 'rm -rf "$out"' EXIT
poses_into "$html" "$out" >/dev/null || exit 2
diff -u "$root/android/app/src/main/assets/diagrams/first-chair-poses.json" "$out/diagrams/first-chair-poses.json" || exit 1
echo "committed poses match the sandboxed extraction"
