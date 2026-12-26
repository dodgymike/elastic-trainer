#!/usr/bin/env bash
# Generates the local-only handover assets (programme, pain copy) into <outdir> for the build.
# No page JavaScript runs: both extractors parse literals statically, from one bounded copy of the page.
# Usage: scripts/generate-handover-assets.sh <index.html> <outdir>
# Exit 0 generated; 3 skipped, no page; 4 skipped, page does not match design/handover.sha256;
# 1 error (not a regular file, node missing, extractor failed). <outdir> is empty unless exit 0.
set -uo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
. "$root/scripts/handover-lib.sh"
html="${1:?usage: generate-handover-assets.sh <index.html> <outdir>}"
out="${2:?usage: generate-handover-assets.sh <index.html> <outdir>}"
rm -rf "$out"; mkdir -p "$out"
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
safe_copy "$html" "$work/page.html"; rc=$?
if [ $rc -eq 3 ]; then
  echo "warning: handover page not found at $html; building without the 28-day programme" >&2; exit 3
elif [ $rc -ne 0 ]; then exit 1; fi
pin="$(awk 'NR==1{print $1}' "$root/design/handover.sha256" 2>/dev/null)"
actual="$(shasum -a 256 "$work/page.html" | awk '{print $1}')"
if [ -z "$pin" ] || [ "$pin" != "$actual" ]; then
  echo "warning: handover page changed: review it, then run scripts/approve-handover.sh (no programme built)" >&2; exit 4
fi
node_bin="$(find_node)" || { echo "error: node not found; cannot build the 28-day programme" >&2; exit 1; }
mkdir "$work/out"
watchdog "$node_bin" "${NODE_FLAGS[@]}" "$root/scripts/extract-handover.mjs" "$work/page.html" "$work/out" || {
  echo "error: programme extraction failed; no handover assets" >&2; exit 1; }
if [ -f "$root/scripts/extract-pain-copy.mjs" ]; then
  watchdog "$node_bin" "${NODE_FLAGS[@]}" "$root/scripts/extract-pain-copy.mjs" "$work/page.html" "$work/out" || {
    echo "error: pain copy extraction failed; no handover assets" >&2; exit 1; }
fi
rm -rf "$out" && mv "$work/out" "$out"
