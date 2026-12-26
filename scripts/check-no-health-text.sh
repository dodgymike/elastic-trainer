#!/usr/bin/env bash
# Fails if tracked files or any commit contain a term from the local, gitignored deny-list
# (the owner's constraints). Prints file names and counts only, never the terms.
# Usage: scripts/check-no-health-text.sh [denylist]   (default: the main checkout's design/handover/denylist.txt)
# Exit 0 clean, 1 hit, 2 error.
set -uo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
. "$root/scripts/handover-lib.sh"
list="${1:-$(main_checkout "$root")/design/handover/denylist.txt}"
[ -f "$list" ] || { echo "deny-list not found: $list (create it locally; never commit it)" >&2; exit 2; }
terms="$(mktemp)"; trap 'rm -f "$terms"' EXIT
tr -d '\r' < "$list" | grep -v -e '^[[:space:]]*$' -e '^#' > "$terms"
[ -s "$terms" ] || { echo "deny-list is empty: $list" >&2; exit 2; }
status=0
files="$(git -C "$root" grep --cached -I -l -i -F -f "$terms")"; rc=$?
case $rc in
  0) echo "FAIL: deny-listed text in tracked or staged files:" >&2; echo "$files" >&2; status=1 ;;
  1) echo "tracked files: clean ($(git -C "$root" ls-files | wc -l | tr -d ' ') files)" ;;
  *) echo "error: git grep failed ($rc)" >&2; exit 2 ;;
esac
log="$(mktemp)"; trap 'rm -f "$terms" "$log"' EXIT
git -C "$root" log --all --format=%B -p > "$log" || { echo "error: git log failed" >&2; exit 2; }
n="$(grep -c -i -F -f "$terms" "$log")"; rc=$?
case $rc in
  0) echo "FAIL: $n deny-listed lines in commit history (all refs)" >&2; status=1 ;;
  1) echo "history: clean (0 lines, all refs)" ;;
  *) echo "error: history scan failed ($rc)" >&2; exit 2 ;;
esac
exit $status
