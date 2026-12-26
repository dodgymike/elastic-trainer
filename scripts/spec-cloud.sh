#!/usr/bin/env bash
# spec-cloud.sh — authenticated curl shim for the cloud Spec Keeper (api.spec.elasticninja.com),
# project slug `elastic-trainer`. Drop-in for `curl … http://localhost:8080/api/v1/…`: it takes the first
# argument that starts with `/api/` as the request path (if none, the LAST argument starting with
# `/`, so `-o /dev/null /api/...` and `-sf /readyz` both work), prepends the cloud host, adds a Bearer token
# (minted and cached by scripts/spec_token.py from the gitignored .spec-keeper/elastic-trainer.json) and a real
# User-Agent. Only an allow-list of curl flags is accepted (see below). It prints the response body and exits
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
# The token may only go to the Spec Server: exact https host, no path/query/userinfo tricks.
case "$HOST" in
  https://spec.elasticninja.com|https://api.spec.elasticninja.com) ;;
  *) echo "spec-cloud: refusing host $HOST" >&2; exit 2;;
esac

# Strict allow-list: anything else could print the token (-v, --trace, -K file) or send it
# elsewhere (extra URLs, --url, --resolve, --connect-to, -x, -k). Exactly one /path positional.
die() { echo "spec-cloud: refusing $1" >&2; exit 2; }
path=""; passthru=()
while [ $# -gt 0 ]; do
  case "$1" in
    -s|-S|-f|-sS|-Ss|-sf|-fs|-Sf|-fS|-sSf|-sfS|-Ssf|-Sfs|-fsS|-fSs) passthru+=("$1");;
    -X|-H|-d|--data|--data-raw|--data-binary|-o)
      [ $# -ge 2 ] || die "$1 without a value"
      case "$1:$2" in -X:*[!A-Z]*) die "method $2";; esac
      passthru+=("$1" "$2"); shift;;
    /*) [ -z "$path" ] || die "a second path $1"
        case "$1" in *://*|//*) die "$1";; esac
        path="$1";;
    *) die "$1 (not an allowed curl option)";;
  esac
  shift
done
[ -n "$path" ] || { echo "spec-cloud: no /path argument found" >&2; exit 2; }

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
