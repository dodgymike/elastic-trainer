# Elastic Trainer

An Android app that helps an ordinary person get ready for one sport or event in a set number of
weeks. It ships with a 28-day programme (generated at build time from a local designer file that is
not in this repo) and a 5-week programme, and you can load your own plan from a JSON file.

| Progress | Swipe between exercises | Animated figure |
|---|---|---|
| ![progress](docs/screenshots/50-tabs-progress.png) | ![swipe](docs/screenshots/51-swipe-head.png) | ![figure](docs/screenshots/52-figure-reps-a.png) |

| Run whole day | Large text and TalkBack bar |
|---|---|
| ![run whole day](docs/screenshots/52-figure-dayrun-work.png) | ![accessibility](docs/screenshots/53-a11y-bar-font13-360dp.png) |

The screenshots use demo data, not a real programme.

## What it does

- **Four bottom tabs:** Progress (days done, the trail map, "Start today's exercises"), Exercises
  (week and day pickers, one exercise per page), How it went (pain log, scores, achievements) and Settings.
- **Swipe between exercises:** Exercises shows one exercise card per page, with an indicator of the place
  ("Exercise 3 of 6"), how many are done and left, and about how many minutes to go. Previous and next
  buttons work too, and a summary page follows the last exercise. Each card has how-to text, an easier
  option and a weight or reps box with "last time".
- **Animated figures:** the exercise figure moves while its timer runs. Tap it to freeze it, tap again to
  go on. With "Remove animations" on, the frames show still.
- **Per-exercise timers:** timed holds and rests use beeps and countdowns; rep exercises are counted
  out loud (spoken reps). Rep pace (seconds per rep) and rest can be adjusted live and are remembered per exercise.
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
(cd android && ./gradlew testDebugUnitTest)   # JVM unit tests
(cd android && ./gradlew assembleDebug)       # build the APK (android/app/build/outputs/apk/debug/)
scripts/emulator.sh                  # boot the 'trainer' AVD headless (API 35, arm64)
scripts/install-run.sh               # build, install and launch on the running emulator
scripts/screenshot.sh <name>         # save docs/screenshots/<name>.png
```

Toolchain setup is in [CLAUDE.md](CLAUDE.md). The default programme is generated at build time from the
designer's page in `design/handover/` (gitignored). Point the build at a page with
`-Phandover.page=<path to index.html>` (absolute, or relative to `android/`, e.g.
`../design/handover/index.html`). With `-Phandover.page=` (blank) there is no page: the build
still succeeds, the 17 tests that need the real text are skipped, and the app falls back to the
5-week plan. Without the property, the build looks for `design/handover/index.html`.

Release build (R8-shrunk, about a tenth the size of debug): `scripts/release.sh <page>`; see
[docs/release.md](docs/release.md). **Warning:** the app can only be updated by a build signed with the
same key. Switching to a build signed with your own key means uninstalling, which deletes the app's data
(progress, settings, logs), and Android backup does not restore it across a key change. The doc explains how to
keep a private copy and a same-key optimised build.

## Installing on a phone

1. On the phone, enable Developer options (Settings, About phone, tap Build number 7 times), then turn
   on USB debugging.
2. Connect it by USB and accept the prompt on the phone.
3. Run `adb devices` to check it is listed, then `adb install -r android/app/build/outputs/apk/debug/app-debug.apk`.

`-r` keeps your saved data when updating. Android 13 and later asks for notification permission before the first
timer so the lock-screen timer can show.

## Your own programme

Settings, then **Load a plan from a file**. The format and limits are in
[docs/import-format.md](docs/import-format.md), with checked examples in [docs/examples/](docs/examples/).

## Backend (in progress)

A results backend is being specified in [docs/backend-api.md](docs/backend-api.md): sign in with Google,
and upload only the fields on the keep-list. Results upload only when you're signed in and have switched on "Upload my results"; builds without `backend.url` never connect. The repo holds the app in `android/`
and the service in `backend/` (ET-57, D33).

Signing in is optional. The app now has the INTERNET permission for it, plus `ACCESS_NETWORK_STATE` and
`RECEIVE_BOOT_COMPLETED`, which WorkManager adds so background uploads wait for a network and survive a restart
(normal permissions: no prompt; present in every build, unused without a backend; D34). The Settings "Account" section
only appears in a build given both `backend.url` and `google.webClientId` (as `-P` options or in a gitignored
`android/backend.properties`; D30); without them the app never connects. Release builds refuse
a backend URL that is not https.

## Privacy

- Signing in with Google sends only Google's sign-in token and a one-time code from our server. Google also puts
  your email, name and photo in that token; the app never reads or keeps them, and the server drops them. The phone
  keeps only the server's account number and a sign-in token, encrypted with a key that stays on the phone, and
  they are never backed up (D30).
- What the server will keep (the planned design, D28): a scrambled code for your Google account (a keyed hash, never
  the account id itself) and when the account was created and last used, plus any results you choose to upload and
  when the server received each one, your plan's days done and the phone time of each day's latest change if you agree to upload them, and, for each plan, its code and the time of your latest Delete
  all progress done while signed in (for built-in plans, even ones you never uploaded). It also keeps a record of each sign-in (a random id, dates and state) for at
  most 60 days after its last use and at most a year after sign-in (normally removed within a day after that), a request count for the last active minute to
  limit abuse, and, after a deletion, the random user id and dates for 14 days (up to 28 if a backup is restored).
  Your data is stored on AWS in Ireland. Amazon's network (CloudFront) passes your requests on and may handle them
  briefly in other countries, and uses your internet address briefly to limit how many requests one address can make. Accounts unused for 24 months are deleted (normally within a day; a large backlog is cleared at 50 a day); deleted data can remain in backups for up to
  7 days. It does not store your internet address.
- Your progress, pain scores and notes are kept on the phone, in the app's private storage. Only what the bullets
  below describe is uploaded: never pain scores, notes, test scores or weights.
- After-run sessions (the post-run stretches) are kept on the phone, included in backup like progress and removed by
  "Delete all progress" (D40). A session uploads (D44) once when you finish it, leave it, or close the app on it (then 12 hours after its last save):
  when, full or quick, how long it took, whether you finished, and for each move which one it was, its sets, reps,
  time and whether you skipped it. Only with "Upload my results" on and signed in with the account that switched it
  on, from when that account last signed in; and, if you switched it on before, only after you answer a one-time
  notice.
- Android cloud backup and device transfer include that data (a choice recorded in D11), so it can
  follow you to a new phone through your Google account. Details are in [docs/architecture.md](docs/architecture.md).
- Uploading results is possible but opt-in per account: signing in uploads nothing, and the "Upload my results"
  switch in Settings is off by default, off for any other account and off again on a new phone. Only results saved
  while it is on are uploaded, in the background when there is a network. Switching it off stops uploads; results
  waiting to upload stay on the phone. Signed-out results are kept 30 days, then wiped; a deleted account's are
  wiped at once (D28, D34).
- Only the fields in `ResultExport.UPLOAD_FIELDS` and `EXERCISE_UPLOAD_FIELDS` for results and
  `PROGRESS_CHANGE_FIELDS` and `PROGRESS_CLEAR_FIELDS` for days done (with the plan's id or random code in the
  address) may leave the device, and tests assert those lists. For results: a random `resultId`, the session and programme ids, start and finish times,
  active seconds, whether it was completed, whether it was training or an after-run session (D44), and per exercise its id, sets, reps, work seconds and whether it was skipped. No names, emails, location, device identifiers, notes, pain scores, test scores or weights are uploaded.
  For plans loaded from a file, the programme, session and exercise ids are replaced with random codes kept on the
  phone before any upload.
- With uploads on and once you agree, the app also uploads your plan and which of its days you've marked done, with
  the time your phone noted each change, so you can see them on the website. They stay on our server until you
  delete your online account. Delete all progress, while signed in, normally removes them too; signing out or turning
  uploads off doesn't.
- After sign-out the phone keeps, for at most 30 days and never backed up, your account number, the plan codes and
  the times of the last day changes it sent, so a later Delete all progress is stamped correctly; deleting your
  online account removes them at once.
- "Delete all progress" while signed in also asks our server to remove your days done, even if uploads are off. The
  server then keeps, for each of your plans, only the time you asked, until you delete your online account. If the
  server refuses that time, the app asks again with an earlier time the server should accept, so a day marked on
  another phone just after it may stay, and a day you mark here just after it may be sent with a time just after that
  one instead of when you marked it. The times sent with days done are your phone's: if another account signs in on
  this phone and agrees, it sends the days and times already marked here. If the server keeps refusing for a week,
  the app stops asking and Settings tells you; Delete my online account then removes them.
- The website reads your uploaded results and days done into the open page's memory only; nothing goes into browser
  storage. Sign out hides them at once, even if the server doesn't answer. Google's sign-in script loads when the
  sign-in page opens. The browser tab title on an exercise page shows the exercise name, which the browser may keep in
  its history and synced tabs.

## More

[docs/architecture.md](docs/architecture.md) explains the code and storage. [CLAUDE.md](CLAUDE.md) has the
development protocol; tasks live on the Spec Server and [SPEC.md](SPEC.md) mirrors them. Decisions are in
[DECISIONS.md](DECISIONS.md).
