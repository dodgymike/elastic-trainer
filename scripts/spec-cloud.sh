#!/usr/bin/env bash
# spec-cloud.sh — authenticated curl shim for the cloud Spec Keeper (api.spec.elasticninja.com),
# project slug `elastic-trainer`. Drop-in for `curl … http://localhost:8080/api/v1/…`: it takes the first
# argument that starts with `/api/` as the request path (if none, the LAST argument starting with
# `/`, so `-o /dev/null /api/...` and `-sf /readyz` both work), prepends the cloud host, adds a Bearer token
# (minted and cached by scripts/spec_token.py from the gitignored .spec-keeper/elastic-trainer.json) and a real
# User-Agent, and passes every other argument to curl. It prints the response body and exits
# non-zero on a non-2xx status.
#
#   bash scripts/spec-cloud.sh -s /api/v1/projects/elastic-trainer/export > SPEC.md
#   bash scripts/spec-cloud.sh -s -X POST /api/v1/projects/elastic-trainer/tasks/claim-next \
#        -H 'Content-Type: application/json' -d '{"agent":"implementer"}'
#   bash scripts/spec-cloud.sh -sf /readyz
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
HOST="${SPEC_CLOUD_HOST:-https://api.spec.elasticninja.com}"
UA="elastic-trainer-agent/1.0"
case "$HOST" in   # the token may only go to the Spec Server, over https
  https://spec.elasticninja.com|https://*.spec.elasticninja.com|https://api.spec.elasticninja.com) ;;
  *) echo "spec-cloud: refusing host $HOST" >&2; exit 2;;
esac
for a in "$@"; do   # verbose/trace modes would print the Authorization header
  case "$a" in
    --verbose|--trace*|--libcurl*) bad=1;;
    --*) bad=0;;
    -*v*) bad=1;;   # -v or a short-flag cluster such as -sv
    *) bad=0;;
  esac
  [ "$bad" = 1 ] && { echo "spec-cloud: refusing $a (would print the token)" >&2; exit 2; }
done

path=""; idx=-1; i=0
for a in "$@"; do   # path = first arg starting /api/; else the LAST arg starting with /
  case "$a" in
    /api/*) if [ "${path#/api/}" = "$path" ]; then path="$a"; idx=$i; fi;;
    /*) if [ "${path#/api/}" = "$path" ]; then path="$a"; idx=$i; fi;;
  esac
  i=$((i+1))
done
[ -n "$path" ] || { echo "spec-cloud: no /path argument found" >&2; exit 2; }
passthru=(); i=0
for a in "$@"; do
  [ "$i" -ne "$idx" ] && passthru+=("$a")
  i=$((i+1))
done

if [ "${SPEC_CLOUD_DRY_RUN:-}" = 1 ]; then   # print the resolved request, never touch the token
  echo "URL=$HOST$path"
  for a in ${passthru[@]+"${passthru[@]}"}; do printf '%s\n' "$a"; done
  exit 0
fi

# The server silently ignores JSON fields without a JSON Content-Type: add one when a body is sent.
has_body=0; has_ct=0
for a in ${passthru[@]+"${passthru[@]}"}; do
  case "$a" in -d|--data|--data-raw|--data-binary|-d*) has_body=1;; esac
  case "$a" in [Cc]ontent-[Tt]ype:*) has_ct=1;; esac
done
[ "$has_body" = 1 ] && [ "$has_ct" = 0 ] && passthru+=(-H "Content-Type: application/json")

_call() {
  # The Bearer header goes in through a curl config on a pipe (printf is a bash builtin), so the
  # token never appears in any process's argv where `ps` could show it. stdin stays free for -d @-.
  curl -sS -A "$UA" -w $'\n%{http_code}' --config <(printf 'header = "Authorization: Bearer %s"\n' "$1") \
    ${passthru[@]+"${passthru[@]}"} "$HOST$path"
}

tok=$(python3 -I "$HERE/spec_token.py") || { echo "spec-cloud: auth failed" >&2; exit 4; }
resp=$(_call "$tok"); code=$(printf '%s' "$resp" | tail -1)
if [ "$code" = "401" ]; then   # token lapsed: drop the cache, re-mint once, retry
  rm -f "$HERE/../.spec-keeper/token.json"
  tok=$(python3 -I "$HERE/spec_token.py") || exit 4
  resp=$(_call "$tok"); code=$(printf '%s' "$resp" | tail -1)
fi
printf '%s' "$resp" | sed '$d'
case "$code" in 2*) exit 0;; *) echo "spec-cloud: HTTP $code for $path" >&2; exit 5;; esac
