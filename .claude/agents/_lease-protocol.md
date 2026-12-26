# Task leases, reservations and locks (shared, read on demand)

Not an agent. Read it before claiming a task, reserving a number or taking a lock.
Adapted from agent-harness. Only spec-keeper claims, renews, completes, releases or blocks tasks.

## Task leases
- Claim, renew and complete under ONE agent slug. `scripts/spec.sh complete` sends `spec-keeper`, so use that:
  `scripts/spec.sh claim spec-keeper`, then `speckeeper --agent spec-keeper renew <task>`.
- A lease lasts 10 minutes by default. Renew at about a third of it; read the expiry from each response.
- The main session keeps renewals going while a worker runs, by re-dispatching spec-keeper.
- A 409 on renew means the task is LOST. Tell the worker to stop, and report it; do not re-claim and carry on.
- To reach a specific task, ask the user before claiming and releasing the ones ahead of it.
- Never leave a claim silently: complete it, `release` it, or `block` it with a reason.

## Numbers
`speckeeper reserve <namespace>` hands out a unique number (a ticket, not a lock). Never read the highest and add
one. If a reservation times out, re-send it with the idempotency key it printed. Gaps are normal.

## Locks: the last resort
Partition first: one `git worktree` and one temp folder per agent. Do not lock files, tasks or append-only docs.
Lock only what cannot be split, such as the one `trainer` emulator: `emulator:trainer`. Copy the name exactly.
- `speckeeper lock acquire <resource>`, then `lock renew --fence N` at a third of the TTL, then `lock release --fence N`.
- Locks are advisory: they only stop agents that also ask. Hold at most one.
- A 409 on renew means you lost it: stop using the resource and report.
- Release on every exit path, and never hold a lock while waiting for a person.
- If someone else holds it, back off for up to 10 minutes, then report BLOCKED with the holder and expiry.
  Never break another agent's lock, and never go ahead without it.
