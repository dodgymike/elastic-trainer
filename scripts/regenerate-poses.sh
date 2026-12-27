#!/usr/bin/env bash
# Manual: rewrites the committed poses from the page, evaluated only in the sandboxed child.
# The build never does this. Review the diff before committing.
# Usage: scripts/regenerate-poses.sh [path/to/index.html]
set -uo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
. "$root/scripts/handover-lib.sh"
html="${1:-$(main_checkout "$root")/design/handover/index.html}"
out="$(mktemp -d)"; trap 'rm -rf "$out"' EXIT
poses_into "$html" "$out" || exit 1
cp "$out/diagrams/first-chair-poses.json" "$root/android/app/src/main/assets/diagrams/first-chair-poses.json"
git -C "$root" diff --stat -- android/app/src/main/assets/diagrams/first-chair-poses.json
