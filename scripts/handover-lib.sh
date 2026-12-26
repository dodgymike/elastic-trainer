# Shared helpers for the handover scripts; source it, don't run it.
HANDOVER_MAX_PAGE=$((2 * 1024 * 1024))
NODE_FLAGS=(--disallow-code-generation-from-strings)

# main_checkout <dir>: the primary checkout (holds the gitignored design/handover/), via git-common-dir.
main_checkout() {
  local common
  common="$(git -C "$1" rev-parse --path-format=absolute --git-common-dir 2>/dev/null)" || return 1
  dirname "$common"
}

# find_node: node on PATH, else Homebrew, else the highest nvm version.
find_node() {
  local n
  n="$(command -v node 2>/dev/null)" && { echo "$n"; return 0; }
  for n in /opt/homebrew/bin/node /usr/local/bin/node; do [ -x "$n" ] && { echo "$n"; return 0; }; done
  n="$(ls -d "$HOME"/.nvm/versions/node/v*/bin/node 2>/dev/null | sed 's|.*/node/v\([^/]*\)/bin/node$|\1 &|' \
    | sort -V -k1,1 | tail -1 | cut -d' ' -f2-)"
  [ -n "$n" ] && [ -x "$n" ] && { echo "$n"; return 0; }
  return 1
}

# watchdog <cmd...>: hard 20 s limit on any node call (exit 142 when killed).
watchdog() { perl -e 'alarm shift; exec @ARGV or exit 127' 20 "$@"; }

# safe_copy <page> <dest>: one bounded copy of a regular file. 0 ok, 3 missing, 1 rejected.
# The copy runs under the watchdog, so a file swapped for a FIFO after the check cannot hang it.
safe_copy() {
  local src="$1" dst="$2"
  [ -e "$src" ] || [ -L "$src" ] || return 3
  if [ -L "$src" ] || [ ! -f "$src" ]; then echo "error: page is not a regular file: $src" >&2; return 1; fi
  watchdog /bin/sh -c 'head -c "$1" < "$2" > "$3"' sh $((HANDOVER_MAX_PAGE + 1)) "$src" "$dst" || return 1
  if [ ! -f "$dst" ] || [ "$(wc -c < "$dst" | tr -d ' ')" -gt "$HANDOVER_MAX_PAGE" ]; then
    echo "error: page larger than 2 MB" >&2; return 1; fi
}

# pin_ok <page copy> <pin file>: the copy's sha256 equals the first field of the pin file.
pin_ok() {
  local pin actual
  pin="$(awk 'NR==1{print $1}' "$2" 2>/dev/null)"; actual="$(shasum -a 256 "$1" | awk '{print $1}')"
  [ -n "$pin" ] && [ "$pin" = "$actual" ]
}

# node_dir_ok <dir>: the node install dir the sandbox may read must be narrow: not a system or
# home root, and not containing $HOME or this repo.
node_dir_ok() {
  local d="${1%/}" repo
  repo="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
  case "$d" in ""|/usr|/usr/local|/opt/homebrew|/opt|/Users|/private|/System|/Library) return 1 ;; esac
  [ "$d" = "${HOME%/}" ] && return 1
  case "${HOME%/}/" in "$d"/*) return 1 ;; esac
  case "$repo/" in "$d"/*) return 1 ;; esac
  return 0
}

# ancestors <path>: every parent directory of <path>, as sandbox literals (node lstat()s them).
ancestors() {
  local p="$1"
  while [ "$p" != "/" ] && [ -n "$p" ]; do p="$(dirname "$p")"; printf ' (literal "%s")' "$p"; done
}

# sandbox_profile <page copy> <child script> <node>: deny-default profile; reads only node, the
# child script, the page copy and system libraries; metadata only on their ancestors. No sysctl.
# No writes, no network, no other exec. Fails if the node install dir is too broad.
sandbox_profile() {
  local page child node ndir
  page="$(realpath "$1")"; child="$(realpath "$2")"; node="$(realpath "$3")"; ndir="$(dirname "$(dirname "$node")")"
  node_dir_ok "$ndir" || { echo "error: node install dir too broad for the sandbox: $ndir" >&2; return 1; }
  case "$page$child$node" in *'"'*|*'\\'*) echo "error: unsupported character in a sandbox path" >&2; return 1 ;; esac
  cat <<SB
(version 1)
(deny default)
(allow process-exec (literal "$node"))
(allow file-read* (subpath "$ndir") (literal "$child") (literal "$page"))
(allow file-read* (literal "/") (subpath "/usr/lib") (subpath "/System/Library") (subpath "/private/var/db/dyld")
  (literal "/dev/urandom") (literal "/dev/null"))
(allow file-read-metadata (subpath "$ndir") (subpath "/usr") (subpath "/System") (subpath "/private/var/db/dyld")
  (literal "$page") (literal "$child")$(ancestors "$page")$(ancestors "$child")$(ancestors "$ndir"))
SB
}

# sandbox_run <profile> <node> <args...>: the child gets an empty environment and the watchdog.
sandbox_run() {
  local profile="$1" node="$2"; shift 2
  watchdog /usr/bin/env -i /usr/bin/sandbox-exec -f "$profile" "$(realpath "$node")" "$@"
}

# poses_into <page> <assetsDir> [pin file]: evaluate the pose helpers in the sandboxed child, then
# validate its stdout on the host. Refuses without sandbox-exec or when the page is not pinned.
poses_into() {
  local page="$1" out="$2" lib_root node_bin work rc pinfile
  lib_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
  pinfile="${3:-$lib_root/design/handover.sha256}"
  [ -x /usr/bin/sandbox-exec ] || { echo "error: sandbox-exec not available; refusing to evaluate the page" >&2; return 1; }
  node_bin="$(find_node)" || { echo "error: node not found" >&2; return 1; }
  work="$(mktemp -d)"
  safe_copy "$page" "$work/page.html"; rc=$?
  if [ $rc -ne 0 ]; then rm -rf "$work"; [ $rc -eq 3 ] && echo "error: page not found: $page" >&2; return 1; fi
  if ! pin_ok "$work/page.html" "$pinfile"; then
    rm -rf "$work"; echo "error: handover page changed: review it, then run scripts/approve-handover.sh" >&2; return 1
  fi
  sandbox_profile "$work/page.html" "$lib_root/scripts/poses-child.cjs" "$node_bin" > "$work/profile.sb" \
    || { rm -rf "$work"; return 1; }
  sandbox_run "$work/profile.sb" "$node_bin" "${NODE_FLAGS[@]}" \
    "$lib_root/scripts/poses-child.cjs" "$(realpath "$work/page.html")" > "$work/raw.json" 2> "$work/child.err"; rc=$?
  if [ $rc -ne 0 ]; then
    echo "error: pose child failed (exit $rc, $(wc -l < "$work/child.err" | tr -d ' ') lines of stderr withheld)" >&2
    rm -rf "$work"; return 1
  fi
  watchdog "$node_bin" "${NODE_FLAGS[@]}" "$lib_root/scripts/build-poses.mjs" "$work/raw.json" "$out"; rc=$?
  rm -rf "$work"; return $rc
}
