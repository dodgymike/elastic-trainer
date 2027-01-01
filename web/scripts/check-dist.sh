#!/usr/bin/env bash
# Fails if any denylist term appears in the built site. Prints counts only, never terms or matches.
# Usage: scripts/check-dist.sh <denylist> [distdir]   Exit 0 clean, 1 matches, 2 usage or scan error.
{ set +x; } 2>/dev/null  # never echo denylist terms, even under inherited xtrace
set -uo pipefail
list="${1:-}"
dist="${2:-$(cd "$(dirname "$0")/.." && pwd)/dist}"
if [ -z "$list" ] || [ ! -f "$list" ]; then echo "usage: check-dist.sh <denylist> [distdir]" >&2; exit 2; fi
if [ ! -d "$dist" ]; then echo "check-dist: no dist folder at $dist (build first)" >&2; exit 2; fi
terms="$(mktemp)"; trap 'rm -f "$terms"' EXIT
tr -d '\r' < "$list" | grep -v -e '^[[:space:]]*$' -e '^#' > "$terms"
[ -s "$terms" ] || { echo "check-dist: denylist has no terms" >&2; exit 2; }
total="$(wc -l < "$terms" | tr -d ' ')"; hits=0
while IFS= read -r term; do
  grep -rqiF -e "$term" -- "$dist" >/dev/null 2>&1; rc=$?
  case $rc in 0) hits=$((hits + 1)) ;; 1) ;; *) echo "check-dist: scan failed ($rc)" >&2; exit 2 ;; esac
done < "$terms"
files="$(grep -rliF -f "$terms" -- "$dist" 2>/dev/null | wc -l | tr -d ' ')"
all="$(find "$dist" -type f | wc -l | tr -d ' ')"
if [ "$hits" -gt 0 ]; then echo "check-dist: FAIL: $hits of $total terms found in $files of $all files" >&2; exit 1; fi
echo "check-dist: clean: 0 of $total terms in $all files"
