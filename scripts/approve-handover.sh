#!/usr/bin/env bash
# Pins a reviewed designer page: copies it once, prints its size and the change against the last
# approved extraction, then writes the copy's sha256 to design/handover.sha256 (commit that file).
# Usage: scripts/approve-handover.sh <index.html>
set -uo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
. "$root/scripts/handover-lib.sh"
html="${1:?usage: approve-handover.sh <index.html>}"
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
safe_copy "$html" "$work/page.html" || { echo "cannot use page: $html" >&2; exit 2; }
main="$(main_checkout "$root")" || exit 2
snap="$main/design/handover/approved"   # gitignored with the page
node_bin="$(find_node)" || { echo "node not found" >&2; exit 1; }
echo "page: $html ($(wc -c < "$work/page.html" | tr -d ' ') bytes)"
mkdir "$work/out"
watchdog "$node_bin" "${NODE_FLAGS[@]}" "$root/scripts/extract-handover.mjs" "$work/page.html" "$work/out" >/dev/null \
  || { echo "extraction failed; not pinned" >&2; exit 1; }
if [ -d "$snap" ]; then
  echo "change against the last approved extraction:"
  git diff --no-index --stat "$snap" "$work/out" || true
else
  echo "no earlier approved extraction to compare with"
fi
rm -rf "$snap"; mkdir -p "$(dirname "$snap")"; cp -R "$work/out" "$snap"
mkdir -p "$root/design"
shasum -a 256 "$work/page.html" | awk '{print $1}' > "$root/design/handover.sha256"
echo "pinned $(cat "$root/design/handover.sha256") in design/handover.sha256"
echo "if the diagrams changed too, run scripts/regenerate-poses.sh and review the diff"
