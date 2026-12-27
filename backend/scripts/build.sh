#!/usr/bin/env bash
# Usage: build.sh [--allow-dirty]
# Builds dist/api.zip and dist/sweep.zip (arm64 Lambda, one `bootstrap` entry), byte-identical for a commit.
# Refuses a dirty tree, unless --allow-dirty. Dirty includes untracked files, ignored build inputs, and files
# marked assume-unchanged or skip-worktree. Old zips are removed first, so a refusal leaves none behind.
set -euo pipefail

die() { echo "build.sh: $*" >&2; exit 1; }

allow_dirty=0
for arg in "$@"; do
  case $arg in
    --allow-dirty) allow_dirty=1 ;;
    *) echo "usage: build.sh [--allow-dirty]" >&2; exit 2 ;;
  esac
done

backend=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)
cd -- "$backend"
rm -f -- dist/api.zip dist/sweep.zip

# Nothing from the caller may change the output or point git elsewhere.
export CGO_ENABLED=0 GOOS=linux GOARCH=arm64 GOARM64=v8.0
export GOENV=off GOFLAGS= GOWORK=off GOEXPERIMENT= GOFIPS140=off GOTOOLCHAIN=local
unset GO111MODULE GOROOT GOCACHEPROG GO_EXTLINK_ENABLED ZIPOPT ZIP
unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES
umask 022

go_version=$(go version) || die "go does not run"
root=$(git rev-parse --show-toplevel) || die "not a git repository"
commit=$(git rev-parse HEAD) || die "cannot read the commit"
status=$(git status --porcelain --untracked-files=all) || die "git status failed"
# git status hides ignored files, but go build reads ignored build inputs all the same.
# Any file may be one under cmd, internal or vendor (embedded files, profiles and so on); elsewhere, Go source.
ignored=$(git ls-files --others --ignored --exclude-standard -- cmd internal vendor '*.go') || die "git ls-files failed"
# It also hides edits to assume-unchanged (lower-case tag) and skip-worktree (S) files, anywhere in the repo.
index=$(git -C "$root" ls-files -v) || die "git ls-files failed"
hidden_tag=$'\n([[:lower:]]|S) '
state=clean
if [[ -n $status$ignored || $'\n'$index =~ $hidden_tag ]]; then
  ((allow_dirty)) || die "the tree is dirty (see git status, ignored files and git ls-files -v);" \
    "commit first, or use --allow-dirty"
  state=DIRTY
fi

cmds=(api)
if [[ -d cmd/sweep ]]; then
  cmds+=(sweep)
else
  echo "sweep: skipped, there is no cmd/sweep"
fi

mkdir -p dist
tmp=$(mktemp -d "$backend/dist/.build.XXXXXX")
trap 'rm -rf -- "$tmp"' EXIT

gomodcache=$(go env GOMODCACHE)
goroot=$(go env GOROOT)
gocache=$(go env GOCACHE)

for cmd in "${cmds[@]}"; do
  bin=$tmp/$cmd/bootstrap
  go build -trimpath -tags lambda.norpc -buildvcs=true -o "$bin" "./cmd/$cmd"

  # -buildvcs=true stays silent when Go finds no repository, or finds an outer one.
  info=$(go version -m "$bin")
  grep -qF "vcs.revision=$commit" <<<"$info" || die "$cmd: the binary is not stamped with this commit"
  grep -qxF $'\tbuild\t-tags=lambda.norpc' <<<"$info" || die "$cmd: the binary lacks -tags=lambda.norpc"
  if [[ $state == clean ]]; then
    grep -qF "vcs.modified=false" <<<"$info" || die "$cmd: Go saw a dirty tree"
  fi

  for name in HOME root gomodcache goroot gocache; do
    # Only as a directory prefix: a short path such as /root also occurs inside Go's own file names.
    value=${!name:-}
    value=${value%/}
    [[ -z $value ]] && continue
    found=0
    LC_ALL=C grep -qF -e "$value/" -- "$bin" || found=$?
    case $found in
      0) die "$cmd: the binary holds the local $name path" ;;
      1) ;;
      *) die "$cmd: cannot search the binary" ;;
    esac
  done

  chmod 0755 "$bin"
  touch -d 2000-01-01T00:00:00Z "$bin"
  TZ=UTC zip -q -X -j "$tmp/$cmd.zip" "$bin"
done

for cmd in "${cmds[@]}"; do
  mv -f -- "$tmp/$cmd.zip" "dist/$cmd.zip"
done

echo "go:     $go_version"
if [[ $state == DIRTY ]]; then
  echo "commit: $commit DIRTY (uncommitted changes; do not deploy as this commit)"
else
  echo "commit: $commit"
fi
for cmd in "${cmds[@]}"; do
  if command -v sha256sum >/dev/null; then
    sha256sum "dist/$cmd.zip"
  else
    shasum -a 256 "dist/$cmd.zip"
  fi
done
