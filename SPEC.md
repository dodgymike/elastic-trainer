# Elastic Trainer

> Checkbox legend: `[ ]` todo · `[~]` in progress · `[x]` done · `[-]` superseded/cancelled.

## Backlog

### EPIC BOOT — Bootstrap: repo, protocol, toolchain

- [x] ET-1 · Repo bootstrap: CLAUDE.md/AGENTS.md protocol, agent roster, SPEC/DECISIONS/AGENT_LOG, Spec Server helper scripts — docs, P1
  _Proof: scripts/spec.sh mirror_
- [x] ET-2 · Gradle + Android skeleton (Kotlin, Compose, minSdk 26, compileSdk 35) that builds and launches on the emulator — build, P1
  _Proof: . scripts/env.sh && ./gradlew assembleDebug_

### EPIC MVP — MVP: programme, progress view, session runner

- [x] ET-3 · Domain model: Exercise (how-to, reps or timed hold, defaults for sets/reps/rep-seconds/rest-seconds), Programme, PlannedSession, SessionResult, all JSON-serializable — model, P1
  _Proof: ./gradlew assembleDebug_
- [x] ET-4 · Bundled 5-week snowboard prep programme and exercise list as an assets JSON file — content, P1
  _Proof: ./gradlew testDebugUnitTest_
- [x] ET-5 · TrainerRepository: seed on first run, atomic JSON persistence, results, per-exercise rep/rest timing overrides, with unit tests — data, P1
  _Proof: ./gradlew testDebugUnitTest_
- [x] ET-6 · SessionEngine pure state machine: ready, work (reps at interval or timed hold), rest, next set/exercise, pause/skip/back, elapsed and remaining time, with unit tests — engine, P1
  _Proof: ./gradlew testDebugUnitTest_
- [x] ET-7 · Speaker: TextToSpeech wrapper that counts reps out loud and announces phases — audio, P1
  _Proof: ./gradlew testDebugUnitTest_
- [x] ET-8 · Progress view: event countdown, completion %, week-by-week sessions with done/next state, totals, all on one screen — ui, P1
  _Proof: ./gradlew testDebugUnitTest_
- [x] ET-9 · Session runner view: (a) what to do, (b) exercise timer, (c) reps counted out loud, (d) set rep timing, (e) set rest timing, plus overall session time; save the result on finish — ui, P1
  _Proof: ./gradlew testDebugUnitTest_
- [x] ET-10 · Import exercise list + programme from a JSON file via the system file picker, with validation and unit tests — data, P1
  _Proof: ./gradlew testDebugUnitTest_
- [x] ET-11 · Result export with an explicit upload keep-list (ResultExport.UPLOAD_FIELDS), plus a test asserting exactly those fields — privacy, P1
  _Proof: ./gradlew testDebugUnitTest_
- [x] ET-12 · Emulator scripts plus a verification run with screenshots of both views (mid-session and finished) — verify, P1
  _Proof: scripts/emulator.sh && scripts/install-run.sh_
- [~] ET-18 · Progress view + theme polish (split from ET-17): countdown no longer wraps, active minutes rounded up, current-week titles not grey, on-palette secondary buttons, two-line start button — ui, P2, in progress
- [ ] ET-19 · Data durability leftovers: reconcile bundle/user after a crash between import moves, fsync the directory after a rename, re-show a repeated save error — data, P3
- [x] ET-13 · Engine fixes: per-side exercises timed for both sides, one shared session-duration estimate for progress and runner, NaN guard, pace change during rest applies to the next exercise, HOLD reps not counted as reps — engine, P1
  _Proof: ./gradlew testDebugUnitTest_
- [x] ET-16 · Spec scripts: refuse -v/--trace in spec-cloud.sh, restrict host to https *.elasticninja.com, recover from a corrupt token cache — scripts, P1
  _Proof: bash scripts/spec-cloud.sh -sv /readyz (expect exit 2)_
- [x] ET-14 · Data hardening: no warm-up and too many week-4 landings in the programme, sessions back to back; write failures surface via writeError; fsync before rename; timestamped .corrupt files; import write order; reject empty sessions; restrict ids to [A-Za-z0-9_-]{1,64}; tests for hostile numbers — data, P1
  _Proof: ./gradlew testDebugUnitTest_
- [x] ET-15 · UI hardening: auto-pause on ON_STOP (no catch-up burst), bounded import read, dataExtractionRules excluding app data, writeError snackbar, perSide labels — ui, P1
  _Proof: ./gradlew testDebugUnitTest_
- [~] ET-17 · UI polish from the emulator run + ui-reviewer: exercise counter counts per-side halves, skipped-session headline, countdown wrapping, <1 active min — ui, P2, in progress

### EPIC BACKEND — Backend: upload results (later)

- [ ] ET-20 · Upload results to the backend, sending only the keep-list fields — backend, P3
- [ ] ET-21 · Backend auth and an offline retry queue for unsent sessions — backend, P3

### EPIC REDESIGN — Redesign from the designer handover

- [~] ET-22 · Data: extract the 28-day programme from the designer page. Acceptance: scripts/extract-handover.mjs evaluates only the data slice in a Node vm; output is assets/programmes/first-chair-28d.json plus assets/diagrams/first-chair-poses.json; a JVM test checks 4 weeks x 7 days, every exercise key resolves, and the doses match. — data, P1, in progress
- [~] ET-25 · Timer: keep timing and beeping with the screen locked. Acceptance: foreground service of the correct type with a notification showing time left and Stop; time worked out from the wall clock; beeps duck music; vibration at the end; unit tests on the step clock; emulator check with the screen off. — engine, P1, in progress
- [~] ET-23 · Engine: turn a dose into timer steps. Acceptance: engine/DosePlanner.kt is a port of the page's plan(); a unit test for every distinct timed dose in the programme; rest and pack give no timer; tests count up. — engine, P1, in progress
- [~] ET-26 · UI: light theme and week colours from the handover. Acceptance: the handover colour tokens, week 1-4 colours and shapes, at least 48 dp targets, and a screenshot. — ui, P2, in progress
- [~] ET-24 · Data: pain advice word for word. Acceptance: data/PainAdvice.kt is a port of painNote(), using the higher of today and the previous day; tests at 3, 4, 5 and 6 for both areas. — data, P1, in progress

