# Agent log

Append-only. One line per gate decision or skipped step, with a justification.

- 2026-12-26 bootstrap: gathered conventions from peer sessions (mic array, rss-feed-reader, rds-research) and ~/source/agent-harness. No code yet, so no reviewer/security gate for the docs-only bootstrap commit.
- 2026-12-26 fan-out: ET-6 (engine, opus), ET-4/5/10/11 (data, sonnet), ET-7/8/9 (ui, opus) run as parallel implementers in separate worktrees with disjoint file ownership; contracts fixed in f09d579/7dbfff5. Review gates run after the merge.
- 2026-12-26 reviewer (opus) on engine+data: CHANGES-REQUESTED (perSide ignored, estimate mismatch, programme safety, write failures, fsync, NaN). Fixed in round 2 (ET-13/14/15, parallel worktrees); re-verify found R1 (lost result on failed save), R2 (rotation paused), R3 (side logs duplicated), all fixed in 381ce0e by the orchestrator (small cross-cutting change; a re-review is pending in ET-17's gate).
- 2026-12-26 security (opus): PASS, lows filed and fixed (ET-14/15/16).
- 2026-12-26 test-engineer step for ET-12 run by the orchestrator directly: the emulator is a single shared device, so parallel agents were told not to use it.
- 2026-12-26 disk: the emulator needs ~7.4 GB; peers deleted nothing of the user's; rds-research cleared its own scratch (3 GB); the user approved clearing the npm, uv and pip caches.
- 2026-12-26 ET-26: ui-reviewer CHANGES-REQUESTED (2 P1: dialog button contrast, paused state unreadable on light; 10 P2). All 12 fixed in 770cb87. Re-check done by the orchestrator against screenshots 32-34 and ContrastTest instead of a second ui-reviewer run: the P1s were mechanical contrast fixes, measured by the test. Merged fb7061f, 166 of 166.
- 2026-12-26 ET-27 (docs only): reviewer/security/test gates skipped. No code; the orchestrator checked the diff for accuracy against the owner answers and for 0 health terms.
- 2026-12-26 ET-22/ET-24 security: three rounds each. Round 1 found a vm escape (page code reaching the host process); round 2 found it again via dynamic import(), plus ReDoS and hangs. Resolution: the build runs no page JavaScript (static literal parser for the programme, static text parse for pain copy); poses are regenerated only by hand inside macOS sandbox-exec with env -i. Round 3 PASS for both. Merged 0e2e9ba and 0207ef4, 270 of 270.
- 2026-12-26 security agent posted a Spec Server note directly on ET-25 (only spec-keeper should write); content was correct, so it was kept, and later gate briefs say "don't write to the Spec Server".
- 2026-12-26 ET-30: first attempt (separate Stopwatch) dropped after review: it duplicated StepClock's CountUp, against D12. Redone on StepClock, reviewer PASS, merged fa7cceb, 246 of 246.
- 2026-12-26 ET-28: security gate skipped. It only maps an already-validated bundled asset onto data classes (no IO beyond a capped asset read, no new permissions or storage); the reviewer ran the deny-list guard and a phrase-overlap scan (0 programme wording). Merged bf3e3bf, 299 of 299.
- 2026-12-26 ET-32: reviewer PASS, security PASS; P2s (generic stop line when copy is missing, catch-all fallback) folded in before merge 12c05eb, 283 of 283.
- 2026-12-26 ET-31: security gate skipped. Pure domain code (no IO, storage, logging or permissions); the reviewer confirmed no IO/logging in domain/progress and ran the deny-list guard. Merged 2e2c29f, 324 of 324.
- 2026-12-26 ET-33: security gate skipped. Pure domain code (no IO, storage, logging or permissions); the reviewer confirmed no logging/IO and ran the deny-list guard. Merged c0c2da6, 378 of 378.
- 2026-12-26 ET-50: security gate skipped. Audio focus only (no data, storage, permissions or new components); the reviewer ran the deny-list guard twice. Merged 5abef76, 388 of 388.
- 2026-12-26 ET-52: no re-review after 9253e17. Both gates PASSED 0f8af85; 9253e17 applies only their requested P2/Low fixes (each with a test). Merged a7955cd, 457 of 457.
- 2026-12-26 ET-43: security gate skipped. Stateless Compose components only (no storage, permissions, network or logging); input caps and sanitising were reviewed by the code gate; scores and goals stay out of the upload via ET-36's keep-list test. Merged ffcf440, 473 of 473, lintVitalRelease clean.
- 2026-12-26 ET-38: security gate skipped. Drawing-only Compose component plus a debug gallery (DUMP-protected, absent from the release manifest); no data, storage, permissions or network. Merged f454e09, 486 of 486, lintVitalRelease clean.
- 2026-12-26 ET-51: security gate skipped (routes an existing catalog id between in-memory objects; no storage format, permission, network or upload change; fallback log has no data). Follow-up 490d667 applied only the reviewer's two P2s, not re-reviewed. Merged 481b66a.
