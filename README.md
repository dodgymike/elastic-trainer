# Elastic Trainer

An Android app that helps an ordinary person get ready for one sport or event in a set number of
weeks. It ships with a 28-day programme (generated at build time from a local designer file that is
not in this repo) and a 5-week programme, and you can load your own plan from a JSON file.

| Home: trail map and week | Day card | Timer, counting reps |
|---|---|---|
| ![home](docs/screenshots/44-home.png) | ![day card](docs/screenshots/45-day-card.png) | ![timer](docs/screenshots/46-timer-reps.png) |

| Run whole day | Settings |
|---|---|
| ![run whole day](docs/screenshots/48-run-day-button.png) | ![settings](docs/screenshots/47-settings.png) |

The screenshots use demo data, not a real programme.

## What it does

- **Programme and progress in one view:** a trail map of every day, week tabs, and a card per day
  with how-to text, exercise diagrams, an easier option and a weight or reps box with "last time".
- **Per-exercise timers:** timed holds and rests use beeps and countdowns; rep exercises are counted
  out loud. Pace (seconds per rep) and rest can be adjusted live and are remembered per exercise.
  The timer keeps running with the screen locked, in a foreground service with a notification.
- **Run whole day:** chains the day's exercises hands-free, with a get-ready before each one,
  overall elapsed and remaining time, and a summary at the end.
- **Pain log:** a score and note per body area per day, with advice to stop for the day when scores are high.
- **Scores and achievements:** test scores per week, plus built-in and your own goals.
- **Settings:** switch programme (a plan with jumping asks for confirmation first), load a plan from a file,
  start date, keep the screen on, your name, clear all progress (with confirmation).

## Build, test, run

```
. scripts/env.sh                     # JDK 17 + ~/Library/Android/sdk on PATH
./gradlew testDebugUnitTest          # JVM unit tests
./gradlew assembleDebug              # build the APK (app/build/outputs/apk/debug/)
scripts/emulator.sh                  # boot the 'trainer' AVD headless (API 35, arm64)
scripts/install-run.sh               # build, install and launch on the running emulator
scripts/screenshot.sh <name>         # save docs/screenshots/<name>.png
```

Toolchain setup is in [CLAUDE.md](CLAUDE.md). The default programme is generated at build time from the
designer's page in `design/handover/` (gitignored). Point the build at a page with
`-Phandover.page=<path to index.html>`. With `-Phandover.page=` (blank) there is no page: the build
still succeeds, the 17 tests that need the real text are skipped, and the app falls back to the
5-week plan. Without the property, the build looks for `design/handover/index.html`.

Release build (R8, your own signing key): `scripts/release.sh <page>`; see [docs/release.md](docs/release.md).

## Installing on a phone

1. On the phone, enable Developer options (Settings, About phone, tap Build number 7 times), then turn
   on USB debugging.
2. Connect it by USB and accept the prompt on the phone.
3. Run `adb devices` to check it is listed, then `adb install -r app/build/outputs/apk/debug/app-debug.apk`.

`-r` keeps your saved data when updating. Android 13 and later asks for notification permission before the first
timer so the lock-screen timer can show.

## Your own programme

Settings, then **Load a plan from a file**. The format and limits are in
[docs/import-format.md](docs/import-format.md), with checked examples in [docs/examples/](docs/examples/).

## Privacy

- Your progress, pain scores and notes stay on the phone, in the app's private storage.
- Android cloud backup and device transfer include that data (a choice recorded in D11), so it can
  follow you to a new phone through your Google account. Details are in [docs/architecture.md](docs/architecture.md).
- When the results backend arrives, only the fields in `ResultExport.UPLOAD_FIELDS` may leave the device,
  and a test asserts that list. No names, emails, location, device identifiers, notes or pain
  data are uploaded.

## More

[docs/architecture.md](docs/architecture.md) explains the code and storage. [CLAUDE.md](CLAUDE.md) has the
development protocol; tasks live on the Spec Server and [SPEC.md](SPEC.md) mirrors them. Decisions are in
[DECISIONS.md](DECISIONS.md).
