# Elastic Trainer

> Checkbox legend: `[ ]` todo · `[~]` in progress · `[x]` done · `[-]` superseded/cancelled.

## Backlog

### EPIC BOOT — Bootstrap: repo, protocol, toolchain

- [~] ET-1 · Repo bootstrap: CLAUDE.md/AGENTS.md protocol, agent roster, SPEC/DECISIONS/AGENT_LOG, Spec Server helper scripts — docs, P1, in progress
- [ ] ET-2 · Gradle + Android skeleton (Kotlin, Compose, minSdk 26, compileSdk 35) that builds and launches on the emulator — build, P1

### EPIC MVP — MVP: programme, progress view, session runner

- [ ] ET-3 · Domain model: Exercise (how-to, reps or timed hold, defaults for sets/reps/rep-seconds/rest-seconds), Programme, PlannedSession, SessionResult, all JSON-serializable — model, P1
- [ ] ET-4 · Bundled 5-week snowboard prep programme and exercise list as an assets JSON file — content, P1
- [ ] ET-5 · TrainerRepository: seed on first run, atomic JSON persistence, results, per-exercise rep/rest timing overrides, with unit tests — data, P1
- [ ] ET-6 · SessionEngine pure state machine: ready, work (reps at interval or timed hold), rest, next set/exercise, pause/skip/back, elapsed and remaining time, with unit tests — engine, P1
- [ ] ET-7 · Speaker: TextToSpeech wrapper that counts reps out loud and announces phases — audio, P1
- [ ] ET-8 · Progress view: event countdown, completion %, week-by-week sessions with done/next state, totals, all on one screen — ui, P1
- [ ] ET-9 · Session runner view: (a) what to do, (b) exercise timer, (c) reps counted out loud, (d) set rep timing, (e) set rest timing, plus overall session time; save the result on finish — ui, P1
- [ ] ET-10 · Import exercise list + programme from a JSON file via the system file picker, with validation and unit tests — data, P1
- [ ] ET-11 · Result export with an explicit upload keep-list (ResultExport.UPLOAD_FIELDS), plus a test asserting exactly those fields — privacy, P1
- [ ] ET-12 · Emulator scripts plus a verification run with screenshots of both views (mid-session and finished) — verify, P1

### EPIC BACKEND — Backend: upload results (later)

- [ ] ET-20 · Upload results to the backend, sending only the keep-list fields — backend, P3
- [ ] ET-21 · Backend auth and an offline retry queue for unsent sessions — backend, P3

