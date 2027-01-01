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
- [x] ET-18 · Progress view + theme polish (split from ET-17): countdown no longer wraps, active minutes rounded up, current-week titles not grey, on-palette secondary buttons, two-line start button — ui, P2
  _Proof: ./gradlew testDebugUnitTest -Phandover.page=<local page>_
- [x] ET-19 · Data durability leftovers: reconcile bundle/user after a crash between import moves, fsync the directory after a rename, re-show a repeated save error — data, P3
  _Proof: ./gradlew testDebugUnitTest --tests '*DataDurabilityTest*'_
- [x] ET-13 · Engine fixes: per-side exercises timed for both sides, one shared session-duration estimate for progress and runner, NaN guard, pace change during rest applies to the next exercise, HOLD reps not counted as reps — engine, P1
  _Proof: ./gradlew testDebugUnitTest_
- [x] ET-16 · Spec scripts: refuse -v/--trace in spec-cloud.sh, restrict host to https *.elasticninja.com, recover from a corrupt token cache — scripts, P1
  _Proof: bash scripts/spec-cloud.sh -sv /readyz (expect exit 2)_
- [x] ET-14 · Data hardening: no warm-up and too many week-4 landings in the programme, sessions back to back; write failures surface via writeError; fsync before rename; timestamped .corrupt files; import write order; reject empty sessions; restrict ids to [A-Za-z0-9_-]{1,64}; tests for hostile numbers — data, P1
  _Proof: ./gradlew testDebugUnitTest_
- [x] ET-15 · UI hardening: auto-pause on ON_STOP (no catch-up burst), bounded import read, dataExtractionRules excluding app data, writeError snackbar, perSide labels — ui, P1
  _Proof: ./gradlew testDebugUnitTest_
- [x] ET-17 · UI polish from the emulator run + ui-reviewer: exercise counter counts per-side halves, skipped-session headline, countdown wrapping, <1 active min — ui, P2
  _Proof: ./gradlew testDebugUnitTest -Phandover.page=<local page>_

### EPIC BACKEND — Backend: upload results (later)

- [~] ET-20 · Upload results to the backend, sending only the keep-list fields — backend, P3, in progress
- [~] ET-21 · Backend auth and an offline retry queue for unsent sessions — backend, P3, in progress
- [x] ET-62 · Upload: runner that drains the outbox through the results API — app, P1
  Pure Kotlin UploadRunner plus results-reply parsing for POST /v1/results per docs/backend-api.md; takes an injected send function and token source; applies Outbox.onOutcome; handles accepted/duplicate/rejected per result, 401 refresh-once, 401 account_gone, 429 Retry-After, 413 split, 5xx backoff; no WorkManager or UI yet. Acceptance: JVM tests for every reply path; nothing sent without consent and a signed-in user. Depends on ET-20, ET-21.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease_
- [x] BE-3 · Backend: Google sign-in and access tokens — P1
  POST /v1/auth/nonce and POST /v1/auth/google as in docs/backend-api.md, tested with generated keys and a fake key server, no real Google accounts. Depends on BE-2.
  _Proof: cd backend && go test -race ./..._
- [~] BE-14 · Backend: sign-in limit per internet address — P1, in progress
  Done means: owner has seen the price and plan, limit active on dev, no client addresses logged.
- [x] ET-58 · Docs: agree and commit the backend API contract (docs/backend-api.md) — docs, P1
  Contract drafted by the Android session and sent to the backend session over the agent bus 2026-12-26: Google sign-in ID token verified by the backend, backend-issued access and rotating refresh tokens, keep-list-only results upload idempotent on sessionId, account deletion, minimal personal data. Commit once both sides agree.
  _Proof: docs/backend-api.md_
- [x] BE-5 · Backend: results upload — P1
  POST /v1/results, idempotent on (user, resultId), keep-list fields only, with the limits and error rules in docs/backend-api.md. Uses the app's real export JSON as a fixture. Server side of ET-20. Depends on BE-4.
  _Proof: cd backend && go test -race ./..._
- [x] BE-13 · Backend: 48-hour refresh window, activity field, clean-up of 50 a day — P1
  Done means: schema version 2 on dev, code on dev, the laptop session given the commit.
  _Proof: cd backend && go run ./cmd/smoke https://api.trainer-dev.elasticninja.com_
- [x] BE-4 · Backend: refresh and logout — P1
  POST /v1/auth/refresh and /v1/auth/logout with the rotation rule in docs/backend-api.md, one table test per rule plus concurrent refreshes. Depends on BE-3.
  _Proof: cd backend && go test -race ./..._
- [x] BE-12 · Backend: per-account limits for results and sign-ins — P1
  Done means: 5,000 stored results and 500 new a day per account, 20 newest sign-ins kept, reviewed, on dev.
  _Proof: cd backend && go run ./cmd/smoke https://api.trainer-dev.elasticninja.com_
- [x] ET-57 · Repo: move the Android project into android/ for a monorepo with backend/ — build, P1
  Owner request 2026-12-26: the backend is built by the elastic-trainer-melk session in backend/. Move the Gradle project (app/, gradle/, gradlew*, settings/build.gradle.kts, gradle.properties, keystore.properties.example) into android/ in one atomic commit; update scripts/, CLAUDE.md, README, docs and the handover path logic; tests, release build and the content guard still pass.
  _Proof: (cd android && ./gradlew testDebugUnitTest lintVitalRelease)_
- [x] BE-6 · Backend: account deletion and the daily clean-up — P1
  DELETE /v1/me, finishing interrupted deletions, and deleting accounts unused for 24 months. Depends on BE-5.
  _Proof: cd backend && go test -race ./..._
- [x] BE-9 · Backend: certificate, custom domain and DNS for dev — P2
  api.trainer-dev.elasticninja.com through Terraform, after the owner's yes. Depends on BE-8.
  _Proof: cd backend && go run ./cmd/smoke https://api.trainer-dev.elasticninja.com_
- [~] BE-10 · Backend: end-to-end test with the app on the owner's phone — P1, in progress
  One real sign-in, upload and account deletion against dev. Depends on BE-9 and ET-59.
- [x] BE-2 · Backend: DynamoDB store for users and sign-in records — P1
  internal/store: table access, find-or-create user in one transaction, conditional writes, expiry checked in code. Tested against DynamoDB Local. Depends on BE-1.
  _Proof: cd backend && go test -race ./..._
- [x] BE-7 · Backend: Terraform service module and dev environment, plan only — P1
  infra/modules/service and infra/envs/dev, validated and planned. Nothing is applied. No environment-specific values in git. Depends on BE-6.
  _Proof: terraform test (in each infra folder)_
- [x] ET-59 · App: Google sign-in with Credential Manager and secure token storage — app, P1
  Sign in with Google (serverClientId = the backend Web client ID), exchange the ID token at POST /v1/auth/google, store backend tokens encrypted with an Android Keystore key, excluded from backup; refresh on 401; sign out; delete account. Adds the INTERNET permission (DECISIONS entry). Depends on: ET-58 (the contract task).
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease_
- [x] ET-67 · Upload: handle the server's storage cap (storage_full) and daily cap
  The backend will cap each account at 5,000 stored results and 500 new results a day (owner decision 2026-12-27). POST /v1/results: a batch that crosses the total cap gets 200 with the overflow rejected as storage_full; an account already at the cap gets 403 storage_full for the whole request; the daily cap gets 429 with Retry-After (at most 24 h). The app holds storage_full results on the phone and says so plainly; contract section 4 and a DECISIONS entry record it.
  _Proof: (cd android && ./gradlew testDebugUnitTest)_
- [x] BE-8 · Backend: first dev deploy and smoke test — P1
  Apply the saved dev plan after the owner's yes, then run the smoke test. Depends on BE-7.
  _Proof: cd backend && go run ./cmd/smoke (with the dev address)_
- [x] BE-11 · Backend: move storage to PostgreSQL — P1
  Replace the DynamoDB store with PostgreSQL (Aurora) behind the same interface: schema, one-transaction account deletion, a one-time database setup tool, and the same behaviour tests. Replaces the storage part of BE-2.
  _Proof: cd backend && go test -race ./..._
- [x] ET-64 · Upload: 'Upload my results' switch and background upload job — app, P1
  Per-account upload switch in Settings (shown when signed in, off by default, kept out of backup per D28/D29); results saved while the switch is on are queued; a WorkManager job runs UploadRunner with a network constraint and the runner's next-run hint; AccountEvents wired to the outbox (sign-out keeps 30 days, account gone/deleted purge) and to UploadSettingsStore.onAccountRemoved; real results sender over HttpTransport with a ~1 MB reply cap; OutboxSaver applied under OutboxStore's lock. Depends on ET-59, ET-62.
  _Proof: (cd android && ./gradlew testDebugUnitTest)_
- [~] BE-16 · Backend: website sign-in and read endpoints — P1, in progress
  Contract section 5b of docs/backend-api.md: cookie session, GET results with paging, and GET progress. GET progress depends on BE-15.
- [x] ET-61 · Upload: swap imported plans' ids for random codes before upload — P3
  Owner decision 2026-12-26 (D28): programmeId, sessionId and exerciseId from a plan loaded from a file are replaced with stable random ids, kept on the phone (excluded from upload, included or excluded from backup deliberately), before any upload; built-in programmes upload their fixed codes. Needs a mapping store, tests, privacy review.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease_
- [~] BE-15 · Backend: store which programme days are done — P1, in progress
  Contract section 5a of docs/backend-api.md: the changes and clear endpoints, their limits, and cover by account deletion, the inactive-account sweep and the re-delete after a backup restore.
- [x] BE-1 · Backend: Go service skeleton with a health check, running locally — P1
  Go module in backend/ with cmd/api (Lambda entry point), cmd/local (plain HTTP server for development) and internal/httpapi. GET /v1/health returns 200. Strict JSON reading, the contract's error format and request logging without bodies or tokens. No AWS resources. Done when the server runs locally, the tests pass and backend/scripts/check-no-secrets.py is clean. See backend/DESIGN.md.
  _Proof: cd backend && go test -race ./..._

### EPIC POSTRUN — Post-run routine

- [x] ET-69 · UI: ask what the user wants to do when the app opens
  Owner decision 2026-12-27. A start screen shown on every fresh app open (not when returning to a running timer) with four choices: todays training, post-run full, post-run short, just look at progress. A way back to the choices from the home screen.
  _Proof: (cd android && ./gradlew testDebugUnitTest)_
- [x] ET-68 · Content: post-run routine data and figures
  Owner decision 2026-12-27. Built-in programme post-run-v1 with sessions full (12 moves, about 14 min) and short (about 5 min): fixed exercise codes, doses, cues, easier options, safety text and a wrist-guard tip (wrist guards cut snowboarding wrist injuries by about three-quarters; one line in the safety notes). Figure poses for the new moves. Research summary with sources in docs/research/post-run.md. DECISIONS entry.
  _Proof: (cd android && ./gradlew testDebugUnitTest)_
- [x] ET-70 · UI: run the post-run routine
  Owner decision 2026-12-27. Depends on ET-68 and ET-69. Reuse the exercise cards, timers, spoken reps and Run whole day for post-run-v1. Finished post-run sessions are logged separately in How it went and never tick programme days or count toward N of 28. Wrist-guard tip in the safety notes.
  _Proof: (cd android && ./gradlew testDebugUnitTest)_
- [x] ET-71 · Upload: send the activity type
  Owner decision 2026-12-27. BLOCKED on the backend. Optional result field activity (training | post_run); the app sends it only after the backend dev deploy accepts it. Add to the upload allow-list (ResultExport.UPLOAD_FIELDS), DECISIONS entry, contract section 4, privacy text.
  _Proof: (cd android && ./gradlew testDebugUnitTest)_

### EPIC REDESIGN — Redesign from the designer handover

- [x] ET-56 · Build: release build with R8 and a local signing config — build, P2
  A release APK for the owner's phone: R8/minify with keep rules verified (kotlinx.serialization, the timer service), signing from a gitignored keystore.properties when present (never committed), versionCode/versionName, and a scripts/release.sh. The keystore itself is the owner's to create.
  _Proof: ./gradlew assembleRelease testDebugUnitTest lintVitalRelease -Phandover.page=<local page>_
- [x] ET-41 · UI: pain log and advice banner — ui, P1
  Depends on: ET-24, ET-37.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease -Phandover.page=<local page>_
- [x] ET-36 · Privacy: backup includes progress by owner choice; upload keep-list excludes health data — data, P1
  Backup rules updated (D11); a test that pain scores, notes, weights, name and custom achievements never appear in the upload export. Depends on: ET-34.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease -Phandover.page=<local page>_
- [x] ET-38 · UI: exercise diagrams on Compose Canvas — ui, P1
  Depends on: ET-22, ET-37.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease -Phandover.page=<local page>_
- [x] ET-35 · Timer: controller running exercises on TimerPlan with rep voice — audio, P1
  A finished run ticks the exercise (rep runs too, 20 s default rest, adjustable); records SessionResult. Depends on: ET-23, ET-25, ET-29, ET-30.
  _Proof: adb shell am start-foreground-service -n com.elasticninja.trainer/.timer.TimerService -a com.elasticninja.trainer.timer.START --es demo reps (screen off: reps counted and spoken; +300 rest extends the wake lock; pause flushes speech)_
- [x] ET-28 · Model: programme model v2 and loader — model, P1
  A parity test against the generated programme for all 28 days; gym falls back to home; doses parsed via DosePlanner. Depends on: ET-22, ET-23.
  _Proof: ./gradlew testDebugUnitTest --tests '*HandoverProgrammeLoaderTest*'_
- [x] ET-63 · Data: plain message when an import or save fails — app, P3
  Refused imports and failed saves show a fixed plain sentence instead of exception text (which can contain a storage path); detail goes to a log line with the exception class only. Found in the ET-61 review.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease_
- [x] ET-52 · Data: clear-all scope and storage hardening from the ET-34 reviews — data, P2
  - Clear all follows the page: removes ticks, scores, notes and results and resets the start date to today; keeps the event date and pace/rest preferences. It also deletes the v1 quarantine copies (user.json.corrupt-*, import.journal.corrupt-*), a leftover import.journal and tmp/user.json*; pending timer runs finished before the clear are dropped.
  - The TimerResults collector catches non-cancellation exceptions per pass (and a test drives a throwing pass).
  - After repeated read failures, quarantine the unreadable progress file, and surface ProgrammeStore.writeError in the UI.
  - A journal IOException leaves the journal for retry (quarantine only on a decode failure).
  - Tighten the journal size cap (one byte-based constant, about 3 MB).
  Depends on: ET-34.
  _Proof: ./gradlew testDebugUnitTest_
- [x] ET-39 · UI: trail map — ui, P2
  Depends on: ET-22, ET-37.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease -Phandover.page=<local page>_
- [x] ET-49 · Engine: ET-29 review cleanups — engine, P2
  - a 1-2 s countdown rule (record in DECISIONS or revert)
  - non-work steps over 600 s become standalone holds
  - 0 s non-work steps
  - field-wise merge of keyed and bare overrides
  - seconds() overflow returns null
  - Step requires kind.isWork == isWork
  - tests: kind per table row, consecutive non-work steps, 0 s and >600 s steps, skip/previous on compiled plans, a v1 READY speech regression, the per-side engine run
  
  Depends on: ET-29.
  _Proof: ./gradlew testDebugUnitTest --tests '*StepCompilerTest*'_
- [x] ET-22 · Data: extract the 28-day programme from the designer page — data, P1
  Acceptance: scripts/extract-handover.mjs evaluates only the data slice in a Node vm; output is assets/programmes/first-chair-28d.json plus assets/diagrams/first-chair-poses.json; a JVM test checks 4 weeks x 7 days, every exercise key resolves, and the doses match.
  _Proof: bash scripts/test-handover-extractor.sh && ./gradlew testDebugUnitTest_
- [x] ET-48 · Session: Run whole day chains the cards hands-free with overall timing — session, P2
  Depends on: ET-42.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease -Phandover.page=<local page>_
- [x] ET-50 · Timer: audio focus and pending-result polish from the ET-35 review — audio, P2
  - cap pendingResults (e.g. the last 50) or make acknowledge a required consumer step
  - hold speech focus 1-2 s after the queue empties, instead of per line, so music does not pump on every rep
  - one shared focus holder for Beeper and Speaker, checking on a device that a tone is not ducked under speech
  - an EngineCore test for msUntilNextCue after a stop/start cycle
  Depends on: ET-35.
  _Proof: adb shell am start-foreground-service -n com.elasticninja.trainer/.timer.TimerService -a com.elasticninja.trainer.timer.START --es demo reps --ei repMs 3000 (dumpsys audio: one focus entry per set, empty in rests)_
- [x] ET-33 · Domain: test scores and achievements — domain, P2
  Change column, test columns weeks 1/2/4, 6 auto + 6 own + custom. Depends on: ET-31.
  _Proof: ./gradlew testDebugUnitTest --tests '*ResultsAndAchievementsTest*'_
- [x] ET-25 · Timer: keep timing and beeping with the screen locked — engine, P1
  Acceptance: foreground service of the correct type with a notification showing time left and Stop; time worked out from the wall clock; beeps duck music; vibration at the end; unit tests on the step clock; emulator check with the screen off.
  _Proof: adb shell am start-foreground-service -n com.elasticninja.trainer/.timer.TimerService -a com.elasticninja.trainer.timer.START --ez demo true (screen off + deviceidle force-idle: finished at +185.007 s; screenshots 35, 36)_
- [x] ET-44 · UI: settings: name, start date, programme choice with caution, keep screen on, import, clear all — ui, P1
  Depends on: ET-34, ET-37.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease -Phandover.page=<local page>_
- [x] ET-34 · Data: storage, programme catalog and selection, migration from v1 — data, P1
  Progress per programme; 28-day default; 5-week flagged with a caution; v1 import via adapter; builds without the handover fall back to the 5-week plan. Depends on: ET-28, ET-31, ET-19 (fold in).
  _Proof: ./gradlew testDebugUnitTest --tests '*DataDurabilityTest*' --tests '*ProgrammeStoreTest*'_
- [x] ET-27 · Docs: record D9 (programme options, handover kept local, generated content) and D11 owner choices — docs, P1
  Covers: the design adopted; 28-day default plus 5-week selectable with a caution; both timer styles; per-card timers plus Run whole day; fresh start; Google backup INCLUDED (owner choice); keep-screen-on toggle default on; the public repo means owner-specific content is generated at build time from the local handover; keep-list unchanged. Depends on: none.
  _Proof: git show 506a1d1_
- [x] ET-53 · UI: four screens with bottom navigation: Progress, Today, How it went, Settings — ui, P1
  Owner request 2026-12-26. Split the single home into four bottom-nav screens. 1 Progress: title, days done / ready-from line, trail map (tapping a day opens it on Today), safety notes. 2 Today: week tabs, day strip, day head, Home/Gym, Run whole day, day cards with timers, stop advice banner, mark day done. 3 How it went: the pain log for the selected day plus its advice, test scores, achievements. 4 Settings: the current settings panel as a full screen (programme choice, start date, keep screen on, name, load a plan, delete all). The v1 5-week screens are unchanged. Depends on: ET-45 (partial).
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease -Phandover.page=<local page>_
- [x] ET-60 · UI: day-run time left visible in compact landscape — ui, P3
  At landscape font 2.0 the day-run panel's time left sits below the fold. Put the time-left line above the tip in the left column, time-left number first and larger: 'About 14:10 left · 0:03 done'. From the ET-45 part three ui review.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease_
- [ ] ET-47 · Verify: handover done-means checklist on emulator and Pixel 9 Pro — verify, P1
  Needs the owner. Depends on: ET-46.
- [x] ET-46 · Docs: README, import format, architecture — docs, P2
  Depends on: ET-45.
  _Proof: README.md docs/architecture.md_
- [x] ET-23 · Engine: turn a dose into timer steps — engine, P1
  Acceptance: engine/DosePlanner.kt is a port of the page's plan(); a unit test for every distinct timed dose in the programme; rest and pack give no timer; tests count up.
  _Proof: ./gradlew testDebugUnitTest --tests '*DosePlannerTest*'_
- [x] ET-65 · Data: plain wording when a plan file isn't valid — app, P3
  The "Not a valid programme file: ..." message echoes the first line of the JSON parser error (internal class names, "at path: $"); replace it with plain sentences ("Not a valid plan file." plus, where available, a line number), keep content-validation messages. Follow-up from the ET-63 review.
  _Proof: (cd android && ./gradlew testDebugUnitTest lintVitalRelease)_
- [x] ET-37 · UI: app shell, home screen, view model and component stubs — ui, P1
  Depends on: ET-26, ET-31, ET-33, ET-34, ET-35.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease -Phandover.page=<local page>_
- [x] ET-51 · Timer: carry the programme id in each completed run — timer, P3
  So a run is filed under the programme it ran in, not the selection at save time (ET-34 review). Depends on: ET-34, ET-50.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease -Phandover.page=<local page>_
- [x] ET-30 · Engine: count-up stopwatch for timed tests — engine, P1
  Clock-based; limits 120/60/120; Time's up, Again, Save N sec. Depends on: ET-23.
  _Proof: ./gradlew testDebugUnitTest --tests '*StepClockTest*'_
- [x] ET-26 · UI: light theme and week colours from the handover — ui, P2
  Acceptance: the handover colour tokens, week 1-4 colours and shapes, at least 48 dp targets, and a screenshot.
  _Proof: ./gradlew testDebugUnitTest; screenshots docs/screenshots/32-34_
- [x] ET-40 · UI: day card — ui, P1
  Ticks, how-to sheet, easier option, weight box with Last time, Home/Gym switch, mark day done, Count reps button. Depends on: ET-37, ET-38.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease -Phandover.page=<local page>_
- [x] ET-32 · Domain: safety copy rendered from generated copy — domain, P1
  Depends on: ET-24.
  _Proof: ./gradlew testDebugUnitTest --tests '*SafetyDomainTest*'_
- [x] ET-43 · UI: test scores, achievements and safety sections — ui, P2
  Depends on: ET-32, ET-33, ET-37.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease -Phandover.page=<local page>_
- [x] ET-29 · Engine: compile TimerPlan onto SessionEngine, keeping rep counting — engine, P1
  Step labels, isWork, skippable get-ready, trailing easy step, overrides keyed programme:exercise; replaying every timed dose matches. Depends on: ET-23.
  _Proof: ./gradlew testDebugUnitTest --tests '*StepCompilerTest*'_
- [x] ET-54 · UI: swipe between exercises with done/left and time-left indicator — ui, P1
  Owner request 2026-12-26: "I want to swipe between exercises, with an indicator of how much time + number of exercises done and left". On the Exercises tab, the day's exercises become a horizontal pager (one exercise per page) with prev/next buttons for accessibility, a header "Exercise N of M", a done/left count, a segmented progress indicator and about-N-min-left from the unticked exercises. A final page sums up the day (mark done, log how it went). It follows a running whole-day run and moves on after a finished single timer. Depends on: ET-53.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease -Phandover.page=<local page>_
- [x] ET-42 · UI: timer panel in both styles; retire the old session runner — ui, P1
  Keep-screen-on toggle default on. Depends on: ET-25, ET-35, ET-37.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease -Phandover.page=<local page>_
- [x] ET-55 · UI: animate the exercise figure while exercising — ui, P2
  Owner request 2026-12-26: "I want the figures to be animated while I exercise". Show the current exercise's figure in the timer and whole-day panels and animate it from the timer state: in time with the rep pace for rep sets, a steady loop for timed movements, steady for holds, still during get-ready/rest, frozen when paused. Smooth joint interpolation between the two pose frames; respects Remove animations. Depends on: ET-53.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease -Phandover.page=<local page>_
- [x] ET-66 · UI: paused chip keeps long exercise names to their own width in landscape — ui, P3
  In the day-run panel in landscape, the PAUSED chip now sits in the header row and narrows the title column, so a long name can wrap one more line when paused and push the time left under the fade at font 2.0; put the chip beside the "Timed N of M" line only. Follow-up from the ET-60 review.
  _Proof: (cd android && ./gradlew testDebugUnitTest lintVitalRelease)_
- [x] ET-31 · Domain: day progress rules — domain, P1
  Ticks/done, mark day done, firstOpen, openStart, week tap, 28-day count, weekDone days 1-6, Ready to ride from, Last time. Depends on: ET-28.
  _Proof: ./gradlew testDebugUnitTest --tests '*DayProgressTest*'_
- [x] ET-24 · Data: pain advice word for word — data, P1
  Acceptance: data/PainAdvice.kt is a port of painNote(), using the higher of today and the previous day; tests at 3, 4, 5 and 6 for both areas.
  _Proof: bash scripts/test-extractors.sh_
- [x] ET-45 · UI: accessibility pass — ui, P2
  Depends on: ET-38, ET-39, ET-40, ET-41, ET-42, ET-43, ET-44.
  _Proof: ./gradlew testDebugUnitTest lintVitalRelease_

### EPIC STRAVA — Strava posting (parked)

- [ ] ET-73 · Strava: post finished days and post-run sessions — P3
  One post per day marked done and per post-run routine, POST /v1/strava/posts with postId, kind, resultIds (max 50, each in at most one post), title key, UTC offset minutes. Statuses posted/duplicate/unknown (unknown is final). Outbox retries on 429/503. Depends on ET-71. PARKED until the owner has a Strava subscription and says go; see DECISIONS.md D41.
- [ ] ET-72 · Strava: connect and disconnect in the app — P3
  Settings "Post to Strava" switch (off by default, only while Upload my results is on). Connect with Strava via POST /v1/strava/connect, Custom Tab, deep link with one-time code, POST /v1/strava/complete, GET /v1/strava/status, DELETE /v1/strava (note shown: activities already posted stay on Strava). Strava branding. PARKED until the owner has a Strava subscription and says go; see DECISIONS.md D41.

### EPIC WEBSITE — Progress website (D45)

- [x] ET-85 · Web: stats engine — P2
  Weekly sessions and minutes, streaks, per-exercise trends, skips, after-run apart. Depends on ET-81.
  _Proof: (cd web && npm ci && npm test)_
- [x] ET-82 · Web: e2e harness with mock API, CSP server, axe and screenshots — P2
  End-to-end harness for the website. Depends on ET-81.
  _Proof: (cd web && npm ci && npm test && npm run e2e)_
- [x] ET-81 · Web: scaffold, theme tokens, contrast test, D47 — P2
  web/ with Vite + TypeScript + Preact, tokens from the app theme, contrast test, gitignore, config example.
  _Proof: (cd web && npm ci && npm run typecheck && npm test)_
- [x] ET-74 · Contract v0.3: web session, read API, days-done write — P2
  Agree with the backend session the web cookie session, GET /v1/web/results and /v1/web/progress, PUT /v1/progress/{programmeId}, CSRF/Origin rules, CSP and caching; add invented example JSON under docs/examples.
  _Proof: bash scripts/check-no-health-text.sh design/handover/denylist.txt_
- [x] ET-99 · Treat the CDN's per-address limit (bare 403) like a 429 across app and site
  The backend's CloudFront limit is now 600 requests per network address in 5 minutes, counting every request. A 403 with no JSON error code comes from it and can hit any call. App and website: treat it like a 429 without Retry-After (sign-out keeps its retry queued; uploads and days-done back off; never treat it as signed-out). Owner-approved wording (2027-01-01): one general message everywhere, including sign-in: "Too many requests from this network. Wait a few minutes, then try again." Privacy phrase in app account text, website sign-in page and README changes to "It also uses your internet address briefly to limit how many requests one address can make. We don't store it." Update DECISIONS D52/D53 and docs/backend-api.md. Agreed with backend session (bus 4905).
  _Proof: git show --stat 5aff25b_
- [x] ET-96 · Upload: stamp a days-done clear no earlier than accepted changes — P2
  Raised by the backend review (BE-15). The first Delete all progress clear is stamped at phone time, so after a fast clock is corrected it can be earlier than changes the server already accepted, and those days stay. A clear must never be stamped below the newest change or clear this phone has had accepted for that programme, on the first try too, keeping ET-93 and ET-95 behaviour. Behind SEND_DAYS_DONE.
  _Proof: cd android && ./gradlew testDebugUnitTest_
- [x] ET-75 · Decisions: D46, uploading which programme days are done — P2
  Field set programmeId, daysDone, updatedAtEpochMs as a snapshot; everything else in progress state stays on the phone; flag SEND_DAYS_DONE; notice wording pending owner approval. Depends on ET-74.
  _Proof: bash scripts/check-no-health-text.sh design/handover/denylist.txt_
- [x] ET-90 · Web: Stats view — P2
  Stats view. Depends on ET-88.
  _Proof: cd web && npm test_
- [x] ET-86 · Web: trail map port — P2
  Port the trail map component to the website. Depends on ET-81.
  _Proof: (cd web && npm ci && npm test)_
- [x] ET-83 · Web: API client and session state — P2
  Strict parsing to the keep-list, paging, no browser storage. Depends on ET-74, ET-81.
  _Proof: (cd web && npm ci && npm test && npm run e2e)_
- [ ] ET-91 · Docs: website build, privacy and deploy handoff — P2
  Website build, privacy and deploy handoff docs. Depends on ET-89, ET-90, ET-80.
- [x] ET-98 · Upload: keep the days-done floor through sign-out; honest notice — P2
  Owner decisions 2027-01-01 (given directly in the Android session): (1) keep one max stamp per account and server programme id through sign-out so Delete all progress after signing back in is never stamped below what the server holds; stored in noBackupFilesDir/upload, never backed up, removed on account delete and account_gone and at most 30 days after sign-out. (2) Change the days-done notice sentence to: They stay on our server until you delete your online account. Delete all progress, while signed in, normally removes them too; signing out or turning uploads off doesn't. (3) Security L2: ignore a saved server reference that fails plausibility bounds. (4) Docs nit: server-time trade-off wording says too loose or too tight. Behind SEND_DAYS_DONE.
  _Proof: cd android && ./gradlew testDebugUnitTest_
- [x] ET-76 · Upload: keep-list for days done — P2
  PROGRESS_UPLOAD_FIELDS and ProgressExport with keep-list tests and id swap. Depends on ET-75.
  _Proof: (cd android && ./gradlew testDebugUnitTest)_
- [x] ET-97 · Upload: days-done floor hardening after ET-96 — P3
  Follow-ups from the ET-96 reviews, all behind SEND_DAYS_DONE: (1) a refused batch clears the merged unanswered floor and can drop an older unanswered stamp; store floor sources separately. (2) cap unanswered stamps at server time + 24 h minus 1 s so changes moved to S+1 keep room before in_future. (3) cap an accepted clear's sentMs when it joins the answered floors. (4) one bogus server Date loosens the cap for a run. (5) later Delete all sends clears for programmes cleared before (harmless, note only). (6) floors are lost at sign-out, so a backfill or clear after signing back in can be stamped below what the server holds. (7) several changes can share clearedMs + 1 after an accepted clear ahead of the phone clock.
  _Proof: cd android && ./gradlew testDebugUnitTest_
- [ ] ET-94 · Web: sign-in follow-ups — P3
  From the ET-87 gates: merge auth/session.ts and the ET-83 client's error classifiers (401 and Retry-After differ); hide 'Try again' and clear the old notice once Google's button is ready; one-row desktop header at 720 px and up plus a web-01-signedin-1280 screenshot; sign-in card notes order and secondary style; record the Google button's 200 px minimum and add a 320 px signed-out check; tab bar order and 200% zoom wrapping; contract section 6 'No per-IP limit in v1' to change once BE-14 is live, and name POST /v1/web/session under the code-less 403 limit; one screenshot env var; extend no-storage test to src/auth; path-scope the api-client e2e console allowances; cover the nonce renew timer and GIS load timeout with page.clock. Two copy suggestions need the owner's OK: 'Checking whether you're signed in…' and 'Couldn't sign out. Try again.'
- [x] ET-93 · Upload: re-stamp and retry a days-done clear the server refuses — P2
  Owner decision 2026-12-28 (D46): when POST /v1/progress/{id}/clear gets 400 (usually clearedAtEpochMs more than 24 h ahead of the server), the app re-stamps the clear with a time the server accepts (for example the reply's Date header, else the last accepted server time) and retries with backoff, instead of dropping it. Must not loop forever on a 400 for another reason. Before ET-80. Behind SEND_DAYS_DONE.
  _Proof: (cd android && ./gradlew testDebugUnitTest)_
- [x] ET-95 · Upload: give up on a days-done clear the server keeps refusing — P2
  Owner decision 2027-01-01 (given directly in the Android session): a "Delete all progress" clear that the server keeps refusing for a reason other than the phone clock gets a give-up point instead of retrying daily forever. After the give-up point the clear is dropped, the changes held behind it for that programme are released, only the error code is logged, and Settings tells the user plainly (wording needs owner approval before merge). Builds on ET-93. All behind SEND_DAYS_DONE.
  _Proof: cd android && ./gradlew testDebugUnitTest_
- [x] ET-89 · Web: History view — P2
  History view. Depends on ET-88.
  _Proof: cd web && npm test_
- [x] ET-92 · Account: say 'too many sign-in attempts' on an edge 403 — P2
  A 403 without the backend's JSON error body from /v1/auth/nonce or /v1/auth/google (the planned per-address sign-in limit at CloudFront) shows 'Too many sign-in attempts. Try again in a few minutes.' and keeps everything; the backend's own JSON 403s keep their meaning. Wording needs owner approval. Agreed with the backend session in bus 4414/4415.
  _Proof: (cd android && ./gradlew testDebugUnitTest)_
- [x] ET-87 · Web: sign-in view with Google Identity Services — P2
  Sign-in view using Google Identity Services. Depends on ET-82, ET-83.
  _Proof: (cd web && npm ci && npm test && npm run e2e)_
- [x] ET-79 · UI: days-done notice and switch text — P2
  One-time notice and switch help text, wording pending owner approval. Depends on ET-77.
  _Proof: (cd android && ./gradlew testDebugUnitTest)_
- [x] ET-88 · Web: app shell and Progress view — P2
  App shell and Progress view. Depends on ET-84, ET-85, ET-86, ET-87.
  _Proof: cd web && npm test_
- [x] ET-84 · Web: names generated from the local handover at build time — P2
  Gitignored output, generic fallback, dist check script. Depends on ET-81.
  _Proof: (cd web && npm ci && npm test)_
- [x] ET-77 · Upload: days-done agreement in upload settings — P2
  Per-account agreement and SEND_DAYS_DONE flag (off). Depends on ET-75.
  _Proof: (cd android && ./gradlew testDebugUnitTest)_
- [ ] ET-100 · Network-limit follow-ups from ET-99 — P3
  Follow-ups raised in ET-99 reviews, not fixed there:
  (a) Use a longer first wait (about 5 minutes) when the reason is the network limit, since uploads, days done and logout retries start at 30 s inside the 5-minute window.
  (b) Android auth path: read `error` the way ResultsReply does, so a body like {"error":"forbidden","message":5} isn't taken as the limit.
  (c) Website: a plain 429 on reads could show the too-many-requests text instead of "Couldn't load your results." The Load more limit text could end "Then press Load more." (needs owner approval of wording).
  (d) Cleanup: sessionStateOf in web/src/api/session.ts is test-only; SignInLimitedTest.kt and test names still say SignInLimited.
  (e) From earlier reviews, ET-80 low UI items: heading semantics on delete dialogs, ScrollingBody for the delete-account dialog, a misleading log line, preview flag docs.
- [x] ET-78 · Upload: days-done sync job — P2
  Latest snapshot per account and programme, PUT on the upload worker, consent re-checked, account_gone purge. Depends on ET-74, ET-76, ET-77.
  _Proof: (cd android && ./gradlew testDebugUnitTest)_
- [x] ET-80 · Upload: turn on days-done uploads — P2
  Flip the flag after owner wording approval and backend deploy. Depends on ET-78, ET-79.
  _Proof: cd android && ./gradlew testDebugUnitTest_

