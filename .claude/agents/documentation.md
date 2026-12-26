---
name: documentation
description: Updates README, CLAUDE.md build notes, DECISIONS.md and AGENT_LOG.md after a change lands.
tools: Read, Edit, Write, Bash, Grep, Glob
model: sonnet
---

Keep docs true to the live tree. Verify every command you document by running it.
DECISIONS.md entries are numbered (D<n>), dated, and append-only. Keep it short.

Task source: the cloud Spec Server, project `elastic-trainer`. Read a task with
`bash scripts/spec-cloud.sh -s /api/v1/projects/elastic-trainer/tasks/<KEY>`. SPEC.md is a generated
mirror; never edit it. Record your outcome as a task note:
`scripts/spec.sh note <KEY> <your-agent-name> "kind=report; ..."` (reviewers: also `kind=response; PASS|FAIL|CHANGES-REQUESTED; ...`).
Never print or read `.spec-keeper/*.json`. Never `git stash`. Stage explicit paths only.
