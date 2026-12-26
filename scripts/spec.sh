#!/usr/bin/env bash
# spec.sh — spec-keeper verbs for project `elastic-trainer` on the cloud Spec Server.
#   scripts/spec.sh start <KEY> [agent]                    status -> in_progress
#   scripts/spec.sh complete <KEY> <sha> <tests> <proof>   mark done with evidence
#   scripts/spec.sh note <KEY> <author> <body>             append a journal note
#   scripts/spec.sh claim [agent]                          claim-next (atomic)
#   scripts/spec.sh mirror                                 regenerate SPEC.md from /export
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
B=/api/v1/projects/elastic-trainer
call() { bash "$HERE/spec-cloud.sh" -s "$@"; }
body() { python3 -I -c 'import json,sys; a=sys.argv[1:]; print(json.dumps(dict(zip(a[::2],a[1::2]))))' "$@"; }
cmd=${1:-}; shift || true
case "$cmd" in
  start)    body status in_progress agent "${2:-spec-keeper}" | call -X POST "$B/tasks/$1/status" --data @- ;;
  complete) body commit_sha "$2" test_summary "$3" proof_cmd "$4" agent spec-keeper repo elastic-trainer \
              | call -X POST "$B/tasks/$1/complete" --data @- ;;
  note)     body author "$2" body "$3" | call -X POST "$B/tasks/$1/notes" --data @- ;;
  claim)    body agent "${1:-implementer}" | call -X POST "$B/tasks/claim-next" --data @- ;;
  mirror)   call "$B/export" > "$HERE/../SPEC.md" && echo "SPEC.md regenerated" ;;
  *) sed -n 2,8p "$0"; exit 2 ;;
esac
