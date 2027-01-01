# Architecture

The Gradle project is `android/` (D33) with one module, `android/app/`, package `com.elasticninja.trainer`. Kotlin, Jetpack Compose, minSdk 26, target 35 (D1).

## Packages

| Package | What it holds |
|---|---|
| `model` | v1 serializable types: `Exercise`, `SessionItem`, `PlannedSession`, `Programme`, `ProgrammeBundle`, `SessionResult`, `UserState`. `model/v2` has the day-based programme (`ProgrammeV2`). |
| `data` | Repositories and storage: `FileTrainerRepository` (v1 plan, user state, import), `ProgrammeStore` and `ProgrammeCatalog` (programmes and per-programme progress), `BundleValidator` (import limits), `ResultExport` (upload keep-list), `AtomicFiles`, `StorageLayout`, `V1Migration`, `TimerResults` (saves timer runs). `data/handover` loads the generated designer programme. |
| `upload` | The on-device upload outbox (D29): `Outbox` (pure rules: who may queue, per-account batches, retry and backoff, 30-day purge after sign-out); `OutboxStore` (one atomic JSON file under `noBackupFilesDir`, cleared by "Clear all"); `UploadSettings`/`UploadSettingsStore` (the upload switch, tied to the account that turned it on, and that account's after-run agreement, D44, and its days-done agreement, D46, also under `noBackupFilesDir`). `UploadFeatures.SEND_ACTIVITY` gates the `activity` field and after-run uploads (D44). `UploadIds.kt` (D28): before any upload, `UploadPrep.prepare` swaps the ids of plans loaded from a file for stable random ids kept in `noBackupFilesDir/upload/`, then calls `ResultExport.toUploadBatches`; `ProgrammeOrigin.isBuiltIn` keeps codes only for built-in plans' known ids (`BuiltInIds`) and fails closed if the record of imports is lost. `DaysDone.kt` (D46, ET-78): the days-done sync, run after results in the same job. `SEND_DAYS_DONE` gates it and is on since ET-80: with uploads on, agreeing to the one-time days-done notice sends the days already done (stamped at the agreement), later changes follow, "Delete all progress" while signed in queues a clear whatever the upload switch says (given up after repeated refusals, ET-95, with a line in Settings), and the last sent times are kept through sign-out for at most 30 days (ET-98). `UploadRunner` drains one account's queue (D31). `UploadCoordinator` (D34) queues saved results while the switch is on, reacts to account events, and schedules the job from the pure `UploadSchedule` rules; `UploadAdapters.kt` holds the outbox saver, session tokens and `POST /v1/results` sender; `UploadWork.kt` the WorkManager job (unique work `upload`, network required). |
| `account` | Optional Google sign-in (D30): `BackendConfig` (build-time URL and Web client id; blank hides it), `AuthApi` over an `HttpTransport` (`HttpURLConnection`), `AccountSession` (access token in memory, single-flight refresh, rotated refresh token saved first), `FileTokenStore` + `KeystoreCipher` (AES-GCM file in `noBackupFilesDir`), `GoogleIdTokens` (Credential Manager), `AccountEvents` (implemented by `UploadCoordinator`). `LogoutRetry` + `LogoutWork.kt` (D34): a logout the server could not confirm is retried by WorkManager (unique work `logout`) with the old token sealed in `noBackupFilesDir`. |
| `domain` | Pure rules for the v2 screens: `progress` (ticks, test scores, pain log, achievements, `ProgressState`) and `safety` (day advice and safety panel). |
| `engine` | `SessionEngine`, a pure state machine with injected time (D4), plus `StepCompiler`, `SessionPlanner` and `DosePlanner`, which turn doses into steps. |
| `timer` | The workout timer: `TimerService` (foreground service), `TimerCore` and its cores, `Beeper`, `FocusPlan`, notification text (D10, D12). |
| `audio` | `Speaker` (Android Text-to-Speech for counting reps and announcing steps), `FocusHolder` (shared audio focus), `SpeechScript`. |
| `ui/home` | The v2 home, four tabs (`HomeTab`: Progress, Exercises, How it went, Settings; D24). Trail map, week tabs, day cards, timer panel, whole-day panel, settings. `HomeViewModel` owns the state. |
| `ui/home` `ExercisePager` | Pure page logic for the swipe between exercises on Exercises (D25): page order, done/left/minutes counts, the page to open and `advanceAfterTimer`. The tab shows it with a `HorizontalPager`. |
| `ui/home` `TimerItemRef`, `timerItem` | `HomeViewModel.timerItem(tag)` maps a running timer's tag to the day item (and its position) it belongs to, so the pager follows a timer and the figure shows the right exercise (D25, D26). |
| `ui/session` (v1) | The original session runner, kept for the 5-week plan (D20). |
| `ui/progress` (v1) | The original progress screen for the 5-week plan. |
| `ui/components`, `ui/theme` | Trail map, exercise diagrams, pain log, scores, achievements, safety section; colours and contrast helpers. |
| `ui/components` figures | `FigureMotion` (pure timing for the moving figure, freeze rules), `DiagramMorph` (blends two drawn poses) and `MovingFigure` (the composable; tap freezes it, animations-off shows frames still) (D26). |

## Storage layout

Everything is JSON under the app's private `filesDir` (D2). No database.

```
files/
  bundle.json        v1 programme bundle (the imported or built-in 5-week plan)
  user.json          v1 user state: dates, results, pace/rest overrides, name, keep-screen-on
  import.journal     present only while an import is being committed
  programmes/
    selection.json   which programme is selected (only when chosen)
    progress-<id>.json   one per programme: ticks, scores, pain log, weights, start date
    routine-log.json     after-run sessions (post-run-v1, full/short), apart from programme progress (D40)
  post-run-safety-seen   empty marker: the post-run safety text has been shown once (not backed up, D40)
  tmp/               temp files before their rename
  quarantine/        corrupt files set aside as <name>.corrupt-<millis>, at most 3 per name
```

- **Atomic writes:** write a temp file in `tmp/`, fsync, rename over the target, fsync the directory (D2, D14).
- **Journal:** an import writes `import.journal` (bundle plus user state); its rename is the commit point. The
  next start finishes a committed import only if `user.json` is unchanged since the commit (D14).
- **Set-aside copies:** an unreadable or invalid file is moved to `quarantine/` instead of being overwritten or
  deleted; a progress file over 256 KB is set aside unread (D14, D16).

## Timer service and cores

`TimerService` is a `specialUse` foreground service so a workout keeps timing with the screen locked (D10). It
drives a `TimerCore` (D12), so there is one timing model:

- `StepClock` runs the designer's timed plans (beeps and countdowns, no voice).
- `EngineCore` runs rep doses on `SessionEngine` with spoken counting; its beeps replay `StepClock` exactly (D13).
- `DayChain` wraps the per-card cores to run a whole day hands-free: get-ready, exercise, next (D22).
- `TimerHub` is the process-wide holder between the service and the UI: the current state, plus finished runs
  and pace/rest edits that wait until the UI has saved them durably and acknowledged them (D13, D14).
- `RecordGate` decides whether a run's result and edits are reported at all; the debug preview runs with
  `record = false`, so nothing it does reaches storage (D20). Post-run timers also run with `record = false`: the
  post-run screen saves its own session to `routine-log.json`, so they never file under a programme (D40). Finishing
  every move, leaving the screen with a saved record, or (at app start) a record last saved 12 hours ago makes it final: `AppContainer.postRunFinal` offers it to `UploadCoordinator.onPostRunFinal` (the start-up case to `finaliseStalePostRuns`),
  which queues it once (`Outbox.enqueueOnce`) as an `activity: post_run` result, only with `UploadFeatures.SEND_ACTIVITY`
  on and the account's after-run agreement given (D44). Saves as it goes never queue; a record whose first save comes while
  it could not upload is marked decided (`onPostRunStarted`), and sign-in, sign-out, Clear all and an outbox reset move the
  sweep's start forward.

## Build-time handover generation

The designer's local page and its text are not in git (D9). The Gradle task `generateHandoverAssets` runs
`scripts/generate-handover-assets.sh` on `design/handover/index.html` (gitignored; checked against the pin in
`design/handover.sha256`) and writes assets to `android/app/build/generated/handover/`, which are packaged into the APK. Code uses generic ids.
Tests that need the real text skip when it is absent. `-Phandover.page=<path>` (absolute, or relative to `android/`) points the build at a page;
`-Phandover.page=` (blank) means none, and the app falls back to the 5-week plan (D14).
`scripts/check-no-health-text.sh <denylist>` fails if a tracked file contains a denylisted term.

## Backup rules

Cloud backup and device transfer include `user.json`, `bundle.json` and `programmes/`; they exclude the journal,
`tmp/`, `quarantine/`, databases, prefs and caches (D11). `res/xml/data_extraction_rules.xml` (API 31+) and
`res/xml/backup_rules.xml` (API 30 and below) carry the rules and `BackupRulesTest` pins them. The upload
keep-list is separate: only `ResultExport.UPLOAD_FIELDS` may ever leave the device (D5).
The upload outbox and upload consent live in noBackupFilesDir and are never backed up or transferred (D29).
So does the days-done sync file, `upload/days-done.json` (D46, ET-78; 512 KB cap).
So does the sign-in token file, `account.v1` (D30), and a logout waiting to be retried, `logout-pending.v1` (D34).

## Release build

`buildTypes.release` turns on R8 (`isMinifyEnabled`, `isShrinkResources`, `android/app/proguard-rules.pro`) and takes its
signing from a local `android/keystore.properties` (gitignored; the keystore lives outside the repo), or the debug key with
`-Prelease.debugSign=true`; otherwise the APK is unsigned. Debug is fixed at versionCode 1; release uses
`-PversionCode` or the git commit count. `scripts/release.sh [page]` builds it. Switching signing keys deletes the
app's data. See `docs/release.md` and D27.

## Monorepo and backend

The repo holds `android/` (this app's Gradle project) and `backend/` (the service), with shared `docs/`,
`design/` and `scripts/` at the root (ET-57, D33). Run Gradle as `(cd android && ./gradlew …)`. The app has the INTERNET permission
since ET-59 (D30), and WorkManager's ACCESS_NETWORK_STATE and RECEIVE_BOOT_COMPLETED since ET-64 (D34), but sends
nothing unless the user signs in; the contract is `docs/backend-api.md`.

## Decision index

| Topic | Entries |
|---|---|
| Stack, storage, engine | D1, D2, D4 |
| Spec Server, commits, repo format | D3, D6, D8 |
| Upload keep-list, backup, privacy | D5, D11, D16, D28, D29, D30, D34 |
| Rep pace and rest precedence | D7 |
| Designer handover and programmes | D9, D14, D21 |
| Timer service and cores | D10, D12, D13, D20, D22 |
| Home screen pieces | D15, D17, D18, D19, D21 |
| Accessibility pass | D23 |
| Four tabs and navigation | D24 |
| Swipe between exercises | D25 |
| Moving figures | D26 |
| Release build | D27 |
