#!/usr/bin/env bash
# Checks the Terraform without AWS: clean environment, fake credentials, AWS calls sent to a closed port.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# Every folder directly under modules/ and envs/ that holds .tf files, modules first, in byte order.
export LC_ALL=C
dirs=()
for path in "$root"/modules/*/ "$root"/envs/*/; do
  compgen -G "$path*.tf" >/dev/null || continue
  path=${path%/}
  dirs+=("${path#"$root/"}")
done
((${#dirs[@]})) || {
  echo "NO TERRAFORM FOLDERS in $root" >&2
  exit 1
}

cache=${TF_PLUGIN_CACHE_DIR:-$work/plugin-cache}
mkdir -p "$work/home" "$work/tmp" "$cache"
cache=$(cd "$cache" && pwd)

# TF_DATA_DIR is private too, so a real initialised .terraform is neither read nor changed.
tf() {
  env -i PATH="$PATH" HOME="$work/home" TMPDIR="$work/tmp" TF_DATA_DIR="$work/data/$dir" \
    TF_PLUGIN_CACHE_DIR="$cache" CHECKPOINT_DISABLE=1 \
    AWS_ACCESS_KEY_ID=fake AWS_SECRET_ACCESS_KEY=fake AWS_EC2_METADATA_DISABLED=true \
    AWS_CONFIG_FILE=/dev/null AWS_SHARED_CREDENTIALS_FILE=/dev/null \
    AWS_ENDPOINT_URL=http://127.0.0.1:9 AWS_REGION=eu-west-1 \
    terraform "$@"
}

dir=.
tf -chdir="$root" fmt -check -recursive

for dir in "${dirs[@]}"; do
  echo "== $dir"
  tf -chdir="$root/$dir" init -backend=false -input=false -lockfile=readonly
  tf -chdir="$root/$dir" validate
  compgen -G "$root/$dir/tests/*.tftest.hcl" >/dev/null || {
    echo "NO TESTS in $dir" >&2
    exit 1
  }
  for file in "$root/$dir"/tests/*.tftest.hcl; do
    grep -q '^run "' "$file" || {
      echo "NO RUNS in $dir/tests/${file##*/}" >&2
      exit 1
    }
  done
  tf -chdir="$root/$dir" test -no-color | tee "$work/test.log"
  # A test file without runs succeeds.
  if grep -q '^Success! 0 passed' "$work/test.log"; then
    echo "NO TESTS RAN in $dir" >&2
    exit 1
  fi
done
