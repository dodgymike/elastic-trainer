# Decisions

Numbered, dated, append-only.

- **D1 (2026-12-26) Stack: Kotlin + Jetpack Compose, single `app` module, minSdk 26, target 35.**
  Native Android was the user's request. Compose keeps the two views simple. One module is
  enough until the backend lands.
- **D2 (2026-12-26) Storage: JSON files via kotlinx.serialization, not Room.**
  The data is small: one programme and a few dozen results. JSON matches the import format
  and the future upload payload. Writes are atomic (temp file + rename). Revisit if querying grows.
- **D3 (2026-12-26) Task state lives on the cloud Spec Server** (project `elastic-trainer`, writer role,
  enrolled from a single-use link the user gave). SPEC.md is the /export mirror. The backlog was seeded
  with individual POSTs, not /import (/import silently overwrites).
- **D4 (2026-12-26) The session engine is a pure Kotlin state machine with injected time.**
  This makes timing and rep counting deterministically testable. The ViewModel ticks it.
- **D5 (2026-12-26) Upload keep-list.** Only `ResultExport.UPLOAD_FIELDS` may leave the device,
  enforced by a test. Peer agents recommended deciding this before the backend exists.
- **D6 (2026-12-26) No auto-commit hook** (the agent-harness has one). The user asked for atomic
  commits, and a peer reported that the hook landed unreviewed work.
- **D7 (2026-12-26) The user's rep-pace and rest choices beat programme values.** Precedence for rest:
  user override > session item > exercise default (sets/reps/hold stay item > default). Requirement (e)
  is "allow me to set the rest timing", and the engine agent found that item rest silently overrode
  the saved setting.
- **D8 (2026-12-26) The repo uses SHA-256 object IDs.** The user created the GitHub repo as SHA-256,
  which can't accept pushes from a SHA-1 repo. The local history (36 commits) was rebuilt with
  fast-export/fast-import, and every commit pair was verified identical (metadata, parents, file
  bytes). `docs/sha1-to-sha256.tsv` maps the old ids still cited in older messages, AGENT_LOG and
  Spec Server notes. The SHA-1 backup (bundle + .git) is in ~/source/elastic-trainer-sha1-backup/.
- **D10 (2026-12-26) The workout timer is a `specialUse` foreground service, not `shortService` or `health`.**
  It must keep timing and beeping with the screen locked for a whole workout. `shortService` times out
  after about 3 minutes. `health` fits "fitness" in name, but on Android 14+ it needs a sensor
  permission first (ACTIVITY_RECOGNITION or BODY_SENSORS at runtime, or HIGH_SAMPLING_RATE_SENSORS),
  and the timer reads no sensors. `specialUse` needs only FOREGROUND_SERVICE_SPECIAL_USE plus a
  `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` description, and has no time limit. A Play listing would need a
  written justification for it; revisit `health` if the app ever reads sensors. A partial wake lock
  (with a timeout) is held only while the timer runs. Time comes from `elapsedRealtime`, so time asleep counts.
  Tones use USAGE_ASSISTANCE_NAVIGATION_GUIDANCE (CONTENT_TYPE_SONIFICATION), not USAGE_ALARM (amended
  after review): the silent ringer does not mute it, it plays in headphones when they are connected, it
  follows the media-style volume, and with AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK music ducks instead of
  stopping. A tone is skipped if focus is refused (e.g. during a call). Vibration keeps alarm usage.
  The notification channel is IMPORTANCE_DEFAULT with no sound or vibration, because Pixel hides LOW
  ("silent") notifications from the lock screen. The lock screen gets a generic public version
  ("Workout timer" plus the step and time left), never the exercise title.
- **D9 (2026-12-26) The designer's handover is the design source; its text stays out of git.**
  - The 28-day programme is the default. The 5-week programme stays selectable behind a caution,
    because it includes jumping and hopping.
  - Both timer styles: the designer's beeps and countdowns for timed doses, plus our spoken rep
    counting with the pace and rest steppers for rep doses.
  - Per-exercise card timers, plus an optional "Run whole day" that chains them hands-free.
  - Fresh start: no transfer from the web page.
  - The repo is public and auto-pushed, so the handover (`design/handover/`, gitignored) and any
    owner-specific wording (28-day programme text, pain-advice and safety copy) are NEVER committed.
    They are generated at build time into `app/build/generated/handover/assets` from the local
    handover. Code uses generic ids (area1/area2). Tests needing the real text skip when it is absent.
    A build without the handover falls back to the 5-week programme.
    `scripts/check-no-health-text.sh` guards tracked files against a local deny-list.
- **D11 (2026-12-26) Owner choices for the redesign.**
  - Android cloud backup and device transfer INCLUDE progress, pain scores and notes. This reverses
    the earlier exclude-everything rules; ET-36 implements it.
  - The upload keep-list (D5) is unchanged and never includes health data, weights, name or custom
    achievements.
  - Keep-screen-on is a toggle, default on.
  - Progress is kept per programme.
  - "Clear all" asks for confirmation.
  - A start date and "Ready to ride from" replace the event countdown.
  - The page's quirks are copied as they are.
  - (2026-12-26, ET-31) One deliberate departure: an impossible start date (e.g. month 13 or Feb 30) reads as
    no start date, instead of the page's JS Date rollover into a later month. Safer, and a date picker never sends one.
  - (2026-12-26, ET-36) Backup is ON (`allowBackup=true`) by the owner's choice, for cloud backup and device
    transfer (API 31+, `data-extraction-rules`) and full backup on API <= 30 (`backup_rules`). INCLUDED (domain
    `file`): `user.json`, `bundle.json` and the `programmes/` folder (`progress-*.json`, `selection.json`).
    Not included (so never backed up): `import.journal`, `tmp/`, `quarantine/`, databases, shared prefs, external
    storage, cache, `no_backup`. An `<include>` turns the default off, and an `<exclude>` outside an include is a
    lint-fatal no-op, so there are no excludes (`BackupRulesTest` pins that). Encryption: cloud backup sets
    `disableIfNoEncryptionCapabilities="true"` (API 31+); the API 28-30 includes carry `requireFlags="clientSideEncryption"`.
    On API 26-27 there is no platform flag, so cloud backups are not guaranteed end-to-end encrypted. Device transfer
    has no encryption flag (a local copy the user starts); on API 28-30 the flag likely holds back device transfer
    (the transfer transport does not report client-side encryption there). The upload keep-list (D5) is unchanged. `progress-*.json` holds pain scores and
    notes (ET-41), which is the owner's choice: backed up, never uploaded. `UploadKeepListTest` and `BackupRulesTest`
    pin both. A future auth token (ET-21) goes in `noBackupFilesDir` or a Keystore-encrypted file, never `user.json`
    or `programmes/`.
- **D12 (2026-12-26) SessionEngine stays the single engine; the timer service drives a `TimerCore`.**
  `timer/TimerCore` is the interface (start/stop/reset/tick/snapshot, msUntilNextCue, isRunning/isFinished).
  `TimerService` and `TimerHub` depend only on it. `StepClock` implements it for designer timer plans, and
  ET-35 adds a SessionEngine-backed core, so whole sessions run inside the service with one timing model
  instead of two engines that drift apart. The service wakes at the next whole-second or cue boundary
  (`msUntilNextCue`) rather than polling every 200 ms.
- **D13 (2026-12-26) Engine-core timer runs (ET-35).** `timer/EngineCore` runs compiled Steps (readyMs = 0) and
  rep doses on SessionEngine inside the service; its beeps and step changes replay StepClock exactly (tested on
  every Steps row of the dose table), so the two cores cannot drift. The service owns the voice (a lazily
  created Speaker, shut down in onDestroy), so reps are counted with the screen off. A rep run keeps the v1
  5 s "Get ready", which announces the first set. A live rest edit is saved as the exercise's rest only for a
  real Rest between rep sets: compiled Switch sides, Easy, Get ready and the page's timed-set Rest keep the
  page's timings, and the switch between the sides of a rep pair is not the between-sets rest. The lock-screen
  line is built from StepKind and counts, never from labels.
  Amended after review: finished runs and persistable rest edits wait in `TimerHub.pendingResults` /
  `pendingRestOverrides` (StateFlows) until the consumer acknowledges them, instead of a SharedFlow that drops
  values with no collector; they are in memory only until ET-34 persists them. The wake lock is re-acquired
  for the time left after every command. The voice ducks music like the tones (navigation-guidance speech,
  transient may-duck focus while lines play), and pause, reset and close flush it.
  Amended (ET-50): Beeper and Speaker share one reference-counted `audio/FocusHolder` (a single transient
  may-duck, navigation-guidance request; a refused request skips the cue). Speaker keeps its count 1.5 s after its
  queue empties, and the service holds one count for the whole of a rep-counted work step (`timer/FocusPlan`),
  because a 3 s rep pace is longer than the linger and music would otherwise dip on every rep. Rests and timed
  holds use per-cue focus plus the linger. `pendingResults` keeps the last 50 runs.
- **D17 (2026-12-26) Trail map spacing (ET-39).** The page's week-1 row puts adjacent days about 22dp apart on a
  380dp map, too close for a 48dp touch target. `TrailLayout` widens the rows (week 1 spans 110 to 510 page units,
  later weeks fan out to 35..585) so neighbours are at least 40dp apart, and draws markers at radius 14 instead
  of 11. This is a deliberate deviation from the page for touch accuracy. Taps pick the nearest day within 24dp
  (measured in pixels), more than 6 weeks or 7 days shrink the marker and the per-day slope so markers never touch.
  At 360dp wide week 1 is about 35dp apart (40dp at 380dp); taps still resolve to the nearest marker. TalkBack
  nodes are Buttons of up to 48dp that can overlap; nothing relies on them not overlapping. Selection is spoken
  in the state text ("Selected, ..."), never via selected/checked flags, which would announce a toggle.
- **D15 (2026-12-26) Score cell input (ET-43).** The cell filters as you type, so what is shown is what is stored:
  ',' becomes '.', only digits and one '.' are kept (no minus; the page has min=0), and an edit that would pass
  8 characters is rejected, not truncated. Stored text must still match `^-?(\d+(\.\d+)?|\.\d+)([eE][+-]?\d+)?$`
  and be finite, else "". "1." stores "1" and settles to "1" when focus leaves. A focused field ignores the stored
  value (saves arrive late from IO and must not eat keystrokes); an unfocused one shows it. The domain still
  handles negatives. The UI stops offering "add" at 100 own goals (soft cap; the domain has none). `recordTestScore`
  takes an optional `position` so the timer ticks the opened item; without it the first feeding item is ticked.
  Custom goal rows are not keyed: CustomAchievement has no id and the rows hold no local state, so index order is
  safe; adding an id would change the stored shape for no gain.
- **D14 (2026-12-26) Programme catalog, per-programme storage and the v1 upgrade (ET-34, with ET-19).**
  - `ProgrammeCatalog` lists the 28-day designer programme (the default, when its asset loads) and the v1
    5-week bundle (flagged with a caution, reason in a string resource). Without the handover only the 5-week
    plan exists and is selected. The choice is saved in `programmes/selection.json`; an automatic choice is not
    saved, so a later build with the handover still defaults to the 28-day programme.
  - v2 progress lives in one file per programme id (`programmes/progress-<id>.json`, a hashed name for any
    other id): `ProgressState` stored opaquely with AppJson, plus a content hash, per-day item-key signatures
    and the mode (home/gym). Decoding is lenient: a field that fails is retried entry by entry, then dropped
    to its default. When the content hash changes, ticks are cleared only for days whose item keys changed
    (ticks are item positions); done days, weights and the rest are kept. Clearing needs `confirm = true`.
  - The v1 plan's progress stays in `user.json`. On load, `V1Migration` moves bare-id overrides under the
    bundle's programme id (keyed values win field by field); dates and results are untouched. Overrides are
    saved as `programme:exercise` and the first keyed write inherits the bare value.
  - Import writes one journal file (bundle + user) whose rename is the commit point; the next load finishes
    a committed import, so a crash between the two file moves no longer resets the dates. Every rename is
    followed by a directory fsync (best effort where the platform refuses). Write errors carry an id, so the
    same failure twice shows twice.
  - Timer runs from `TimerHub` are stored as results under the selected programme (run id = result id, so a
    retry never duplicates) and rest edits as keyed overrides, each acknowledged only after a durable save.
    Ticking the matching day item is left to the v2 screens, which can map a run's groupId to an item.
  - Amended after review (2026-12-26): a committed import is replayed only while user.json is byte-for-byte
    what it was at commit time (SHA-256 kept in the journal); user.json carries the import's `importId`, so an
    applied import's leftover journal is just deleted. A failed delete is an error, never ignored; a rollback
    that cannot fully undo keeps the journal and says the import may finish on the next start. A journal's
    bundle is re-validated and its size capped before use. A v1 import filters only bare keys and keys of
    the outgoing or incoming v1 programme; other programmes' overrides are untouched.
  - Layout (`StorageLayout`): temp files in `files/tmp/`, quarantined files in `files/quarantine/` (at most 3
    per name), so backup rules can exclude them by folder; stale temp files (over 10 minutes) are swept on load.
    `import.journal` stays at the root. Hashed progress names use `progress-~<hex>.json` ('~' is not an id
    character, so no plain id collides). Progress files over 256 KB are quarantined unread; a file that cannot
    be read is never saved over. Day signatures are compared whenever stored; `own` ticks clear when the
    own-achievements list changes.
  - Owner defaults: with no saved selection, a user with results on the v1 plan stays on it (and that is
    saved). "Clear all" (`AppContainer.clearAllProgress(confirm)`) deletes every progress file and also the v1
    results and overrides in user.json, since results feed the upload export.
  - Timer results retry failed saves with backoff (5 s doubling to 60 s). A run is filed under the programme
    selected when it is saved, not when it started; carrying the programme id is follow-up ET-50.
- **D16 (2026-12-26) Pain data stays private on screen (ET-41).** Release builds call
  `setRecentsScreenshotEnabled(false)` on API 33+ so the recent-apps thumbnail never shows pain scores
  (owner default; debug builds keep thumbnails so screenshots and testing still work; checked with
  FLAG_DEBUGGABLE, so no BuildConfig is needed). The advice banner is not a live region: when stop advice
  appears, TalkBack hears only a generic "Stop for today. Check the advice.", never an area or score;
  the full advice is read only when the user moves focus to it. Stored pain entries are cleaned on load
  (scores clamped to 0-10, negatives dropped, note capped at 1000 without splitting a surrogate pair); entries
  for days the programme no longer has are kept, as done days and weights are, so a shortened re-import never
  deletes notes. The note field asks the keyboard not to learn from it (IME_FLAG_NO_PERSONALIZED_LEARNING,
  autocorrect off).
  - Amended (ET-52, 2026-12-26): "Clear all" now follows the page's "clear everything". It removes every tick,
    score, note and saved result: v2 progress files are deleted (so the v2 start date is blank again, as on the
    page) and user.json loses its results and gets today as its start date. The event date and the pace/rest
    overrides are preferences and stay (this replaces "also the overrides" above). It also deletes
    `quarantine/user.json.corrupt-*`, `quarantine/import.journal.corrupt-*`, a leftover `import.journal` and
    `tmp/user.json*`, so no old copy can bring results back. The clear time is stamped in `TimerResults`
    (saves pause meanwhile) and pending timer runs that finished earlier are acknowledged without saving.
    Both times are wall-clock readings, so a device clock change between a run's finish and the clear can
    keep or drop a run on the wrong side. A failed leftover delete is reported via `writeError`; the clear
    still counts as done. `tmp/import.journal*` is deleted as well.
    A timer save pass that throws counts as failed (only the exception type is logged) and keeps backing off.
    A progress file that fails to read 3 times in a row is moved to quarantine (a rename often works when a read
    does not) and a new record starts, with a `writeError` saying so. A journal read error leaves the journal
    for the next start ("will be retried"); only an oversize, undecodable or invalid journal is quarantined.
    The retry only applies the import if user.json is unchanged before the next launch; any save in between
    makes the journal stale, and it is deleted.
    The journal cap is one byte limit, `BundleValidator.MAX_CHARS * 3` + 1 MB for the user state, checked on
    the UTF-8 bytes at write and at replay.
  - Amended (ET-51, 2026-12-26): a timer run carries the programme id selected when it started
    (`CompletedRun.programmeId`, passed to `TimerService.start`) and is filed under it even if the selection
    changed before the save. An empty or no-longer-catalogued id falls back to the current selection (logged
    without data). The id is not an upload field; `ResultExport.UPLOAD_FIELDS` is unchanged.
- **D18 (2026-12-26) Exercise diagrams: side by side, steady size, darker greys (ET-38).**
  `ui/components/ExerciseDiagram` draws the pose asset like the designer page's SVG, with these choices:
  - `animate` defaults to false because the page draws the frames side by side and never animates them.
    Opting in shows both frames in one slot: a hard cut (150 ms fade) every 1.5 s, the current frame
    number underneath, a stop on frame 2 after 3 cycles, and tap to pause/resume (replay once finished).
    With "Remove animations" on (animator scale 0, watched live) it falls back to side by side.
  - The layout always reserves two slots, at most 308 dp wide (2 x 150 + 8, the page's maximum) and
    `maxHeight` (160 dp) high, centred; a single frame takes the left slot. Every diagram is the same
    size whatever its frame count, and two frames are numbered "1" and "2" underneath.
  - Colours differ from the page for contrast on the cell background (#E6EEF4): far limbs and the ground
    line #728B9B (page #8BA3B3 and #B3C6D3, both under 3:1), props the theme outline #5F7888 (page
    #6D8594). A unit test checks 3:1. Weights are drawn after the near arm, not with the other props,
    so a held weight is not hidden behind the hand.
  - `contentDescription` is required but nullable (null = decorative, hidden from TalkBack); two-frame
    diagrams get "2 steps. " in front, and callers describe the start and end positions in plain words.
- **D19 (2026-12-26) Day card details (ET-40).** The card follows the page (tip, action button, collapsible
  "How to" with the full text, the easier option lower-cased after "Easier:", and a weight/reps box with
  "Last time" only for moves that log weights), with these choices:
  - Rep doses get a "Count reps" button (D9's spoken counting); the page shows no button for them. Rest and
    pack still get none. The choice is a pure rule (`DayCardRules.action`), unit-tested.
  - The "How to" sheet is hidden only when it would be empty (no text, no easier option, no weight box).
    Its open state is kept per day and item, like the page's `openMore`, and survives rotation.
  - The weight box has a visible "Weight or reps" label, "Last time" as its supporting text and a TalkBack
    label that names the move ("Weight or reps for ..."), like the page's aria-label. "Last time" is also shown
    in the card body while the sheet is closed. A long paste is cut to 40 characters, not dropped.
  - The sheet title lists what is inside ("How to", "How to · easier way", "How to · easier way · weight"),
    with the chevron inline after the last word. Diagrams are decorative for TalkBack (the card names the move).
  - The done button reads "Mark as not done" when the day is done (it said "Undo"), as on the page.
  - Amended after review (2026-12-26): stop advice is seen wherever you are. The day's advice is worked out
    once in HomeContent; the stop announcement (`PainStopAnnouncer`, split out of `PainAdviceBanner`) runs outside
    the LazyColumn, keyed by day, so it fires even when the banner has scrolled out of composition. Below the pain
    log a notice says the stop advice is at the top, with a "Show me" button that scrolls there. While stop advice
    is active the card action is outlined, not filled. The action is hidden until a timer callback is passed
    (ET-42), so no dead button ships. From font scale 1.5 the dose sits under the name, so names never break
    mid-word. The selected "No score" chip is outlined with a tick instead of filled, so it reads quieter.
  - Deferred to ET-45: landscape and wide screens keep the single column (two-column cards come with ET-45).
- **D20 (2026-12-26) Timer panel in both styles; the v1 runner stays for the 5-week plan (ET-42).**
  - Timed doses run the designer's timer on StepClock (beeps and countdowns, no voice). Rep doses run on EngineCore
    with the spoken count, Skip and live pace and rest steppers; in a rep set the big figure is the rep, with the
    step time on the small line. The service gained ADJUST_PACE (0.5 s steps within 1-10 s, the v1 runner's limits).
    Pace and rest edits carry the run's programme id (`OverrideTarget`) through TimerHub and are saved under it,
    falling back to the selection when it is no longer catalogued, like runs (D14, ET-51). Rest moves 5 s a press.
  - Hard to lose: the close button asks "End this exercise?" once time has run (Keep going is the default), and a
    stopped test asks to save first. Reset shows only when paused. Copy is Pause / Resume / Do it again.
  - A run carries a tag from the request that started it (`TimerState.tag`); only that run's finish ticks the item,
    as on the page, and the panel then says it was ticked off. A stopped count-up's Save writes the week's score and
    ticks the item; the panel closes only after a durable save, otherwise it stays with an error. After a process
    restart a finished run is still saved but not ticked.
  - The screen stays on (View.keepScreenOn) while the timer runs and for up to 5 minutes while paused, when the
    toggle allows it. The panel takes the toggle as a parameter; HomeScreen passes true (default on, D11) until
    ET-44 wires the setting.
  - Before the first Start (Android 13+, permission not granted) a sheet explains the lock-screen notification;
    Allow asks for it, and the timer starts once that returns. `UserState.timerNoticeAsked` (default false) keeps it
    from being asked again after a restart.
  - TalkBack: only the step line (and a stepper's value after a press) is a live region; it changes on a step, pause
    or finish, never per second or rep. Large fonts fold the steppers into one 48dp row that opens them.
  - The debug preview starts timers with `record = false`: no result, pace or rest edit reaches storage.
  - The old runner (`ui/session`, its route and the Progress screen's Start) is kept. A user with v1 results stays on
    the 5-week plan (D14) and that plan still opens the v1 Progress screen, whose runner does whole sessions (several
    exercises, logs per side, an end summary) that the per-item panel does not. Retire it once the 5-week plan opens
    in the v2 home; then `ui/session` and its tests can go.
- **D21 (2026-12-26) Settings storage and the programme caution (ET-44).**
  - The name and keep-screen-on live in `user.json` (`UserState.name = ""`, `keepScreenOn = true`), not in the
    per-programme progress: they are preferences of the person, so they survive a programme switch, an import and
    "Clear all" (like the event date and overrides in D14/ET-52). Old files decode with the defaults. The name is
    capped at 40 characters without splitting a surrogate pair; control and format characters (bidi overrides and
    isolates, direction marks, zero-width) and line/paragraph separators are dropped, on input and again on load.
    It is shown in the title as on the page and never exported: `ResultExport` takes only results and
    `UPLOAD_FIELDS` is unchanged (UploadKeepListTest carries a marker name). Device backup includes it (D11).
  - Keep-screen-on is honest today: the v1 session runner sets FLAG_KEEP_SCREEN_ON only while it is on; the timer
    panel reads `HomeViewModel.keepScreenOn`.
  - The start date stays in each programme's progress (`ProgressState.startDate`), so it is optional per programme
    and "Clear all" blanks it, as on the page (the v1 plan's start date resets to today, ET-52).
  - A catalog entry flagged `caution` is only selected after a confirm dialog that names the reason and says, in
    generic words, to choose it only if jumping and landing feel comfortable and to ask a coach or health
    professional if unsure. The UI gate is `ProgrammeSwitch.allowed`; the write path re-checks the catalog entry
    (`ProgrammeSwitch.canSave`) so no caller can select a caution plan without the confirmation. While a caution
    plan is selected a banner with an info icon shows at the top of its home screen (the v1 progress screen for the
    5-week plan), saying how to change plan on that screen.
  - Switching saves any queued change first under the home lock and refuses if that save fails, so a tick is never
    left pending against the old programme. Name writes coalesce to the newest text under one mutex. A re-route
    after a switch only navigates when the route changes (the home reloads itself in place).
- **D22 (2026-12-26) Run whole day (ET-48).** `timer/DayChain` is a `TimerCore` that wraps the per-card cores
  (StepClock for timed doses, EngineCore for rep doses, built by the same `TimerStarts` requests as each card's Start),
  so there is no second engine. It is pure with injected time: a get-ready (10 s, or 5 s before a rep dose, which keeps
  its own 5 s "Get ready") beeps its last 3 s and speaks "First/Next: <name>. Get ready." while running (a paused run
  says it on resume, since pausing flushes the voice; a running Skip says "Skipped. Next: <name>."). An item's own
  Finished and "Done." are dropped, so the run ends once. Pause, Skip (the whole exercise; during a get-ready, the one
  announced), Restart day (paused, with a confirm; ticks stay) and End (with the confirm) act on the run. Count-up tests
  are left out because they need a Save by hand; rest, pack and text-only items have no plan. The button is outlined,
  sits under the day head, names the count and the estimated minutes, and hides for a done day or a day with nothing
  to run. While stop advice shows, a one-line note takes its place and `startDayRun` refuses as well.
  - `TimerSnapshot.chain` (ChainInfo) carries the exercise number, name, tip, the run's elapsed time (pauses excluded)
    and an estimate of time left (the rest of this part, then each later get-ready plus its exercise's length at the
    start). The lock-screen line is unchanged (step kind and counts only); the name appears in the panel and the voice.
  - The day run has its own panel (`DayRunPanel`; it reuses the timer panel's bar, steppers and buttons): the place
    ("Exercise 2 of 5") and the name come first, a get-ready shows "Get ready · 0:07" without the per-item figures, and
    the end shows "Day run over", the total session time, how many were ticked and Close. Its one TalkBack live region
    changes once per exercise ("Exercise 2 of 5: <name>") and at the end.
    The session's time sits above the tip and leads with what is left: "About 14:10 left" (larger), then
    "0:03 done" (smaller, muted), in every layout; one TalkBack phrase, "About 15 minutes left, 3 seconds done"
    (whole minutes rounded up, seconds only under a minute), read on focus and never live. Landscape uses 4dp gaps,
    and puts PAUSED beside the "Timed N of M" line only (not beside Close, which narrowed the whole title column
    and let a long name wrap one more line, ET-66; the chip is laid over the count line in a Box, so the exercise
    keeps one live node in every phase, and landscape names stop at 1 line above font 1.15, else 2), so the time left clears the scroll fade at font 2.0 on a
    360dp-tall screen; only the time left must show there: "done" and the tip may sit under the fade by design.
    In that compact layout the get-ready countdown (titleMedium) is briefly outranked by the time left (titleLarge).
    A day over an hour fits one line at font 1.3 on 360dp (the figure gives way); a longer line wraps after
    "About" (ET-60).
  - Only exercises that ran to their end are listed in `finishedPositions`; the home ticks those (same run tag and
    programme checks as a card) and nothing for skipped ones. Rep results are queued one per exercise with their own
    start time (`RunResult.startedAtClockMs`) and drained through `RecordGate`, so the preview (record = false) still
    stores nothing. The wake lock covers the day left but is capped at 3 hours and re-taken at each exercise boundary.
    A late tick (the device did not wake) starts the next get-ready late rather than shortening it.
- **D23 (2026-12-26) Accessibility pass over components, the timer and the day run (ET-45, part one).** Checked at
  font 1.0, 1.3 and 2.0, 360dp and default width, portrait and landscape, with uiautomator dumps for labels, order
  and 48dp targets, and WCAG contrast for the theme pairs (all text pairs 4.5:1 or more).
  - Week tabs and the day strip size to their room instead of a fixed size: a tab label shrinks only as far as its
    longest word needs to fit (it never breaks mid-word), the day circles grow with the font up to the cell, and
    "Today" shrinks to fit its cell. TalkBack labels are unchanged.
  - From 600dp wide a day card puts the diagram left and the tip, action and How-to sheet right.
  - The weight box's name moves into the label slot: a description on the field itself is not exposed, because the
    field merges its children. It now reads the typed value and "Weight or reps for <name>", without a duplicate.
  - Day run: the home count line is not a live region while a day run is open, and a stepper value becomes live only
    after a stepper press (keyed per exercise), so the run header is the one thing that speaks at a change. The
    spoken text comes from `DayRunUi.announce` only. The button's count and minutes come from the one run it would
    start (`DayRun.estimate`). The done screen has a "Total time" label, no X, and says "All N done. Nice work."
    ("Done. Nice work." for one); "Tick any you did in today's list". The restart dialog asks "Start from the first
    exercise?" with a filled Cancel. The get-ready countdown is a step smaller than the name (two in the compact
    layout, landscape or font scale 1.5 and up, where Android scales big sizes less).
  - Left for the four-screen restructure: getting to the first card's action sooner (a jump link or a shorter
    header) and the "Show me" scroll (a computed row index, then the advice brought into view and focused). Both
    were tried and work on the emulator (TalkBack follows a requested focus); they belong to the new screen layout.
  - Deferred: the "A goal of your own" placeholder clips at font 2.0 on 360dp; trail-map day nodes overlap
    (taps resolve to the nearest marker, as in ET-39); the progress bar track is decorative (time is in text).
  - Part two (2026-12-26), from the final check. The bar and rail decide their label mode by measuring, not by
    font scale: when any whole label (bold, as when selected) is wider than its item, all four go to two lines,
    shrunk only as far as the longest word needs (`tabLabelsNeedTwoLines`), so "How it went" is never cut
    mid-word (it was at font 1.3 on 360dp). The rail measures itself with every label shown; when that is taller
    than its room (landscape, font 2.0, 360dp tall) only the selected item keeps its label and the others' icons
    carry the name for TalkBack (`railHidesLabels`). Non-breaking spaces keep numbers with their words in the
    pace and rest chip and values, "N timed" and "N min" on Run whole day, "about N min" and "of N" under the
    rep count. "Load a plan from a file" is centred when it wraps.
  - Left for later: the space before "of N" under the rep count comes from Kotlin concatenation in
    TimerPanel/DayRunPanel. Done since part two: the day-run "of N" lines (ET-54's "Timed 2 of 5" strings), the bar
    track contrast (D26's 1dp edge), and the three items below (part three).
  - Part three (2026-12-26). Focus after navigation: a `NavMove` carries `focusDay` (true for `freshExercises`,
    and for `HomeNav.logWent()`); `HomeNav.takesDayFocus` lets only the tab the move went to take it. Exercises
    then requests focus on the day title (a heading), How it went on its day header, one frame after the tab is
    laid out, and the request is dropped once used, or when another tab shows (`HomeNav.keepFocusRequest`). It is
    held in plain `remember`, so a rotation or restore never moves focus, and a bar tap never asks (TalkBack keeps
    its own default there, the first week tab). The heading takes input focus only while a request is armed and
    until focus leaves it (`DayFocus`), so keyboard and Switch Access users meet no dead stop. Checked with TalkBack
    on the emulator: its focus box was on the title after "Start today's exercises" and after a map tap (still
    there 10 s later), and on the day header after "Log how it went". With a keyboard, Tab skips the title after a
    bar tap, and after a fresh open moves on from it and Shift+Tab skips it. TalkBack's verbose log showed the
    day header spoken once after "Log how it went", also when entering snaps a later day back to today (the live
    region changes and focus arrives together): one utterance, then an empty speech queue.
  - Scroll hint: in landscape both timer panels' columns (`HintedScrollColumn`) draw a 40dp fade to the panel
    colour (solid from 12dp down) and a 28dp chevron on the solid part while more is below (`scrollHintShows`), gone at the end. Drawn only,
    with no semantics or touch handling, so TalkBack and taps pass it by. Checked at landscape font 2.0, 360dp tall:
    the day run's left column (its clock was cut with no sign) and the timer's open steppers.
  - The rail's label room is `80.dp - 8.dp - 2.dp` (2dp slack for rounding); the bar's room depends on Material 3's
    internal item padding (not public API); a test on `barLabelRoom` documents that assumption, to re-measure
    after a BOM bump. "Exercise N of M" keeps its numbers with "of" (non-breaking spaces), shown and spoken.
- **D24 (2026-12-26) Four screens with bottom navigation (ET-53).** The owner asked for the plan's settings on a
  screen of their own and the home split by purpose. The v2 home now has a Material 3 bar with Progress,
  Exercises, How it went and Settings (icon plus label, 80dp items, selected state for TalkBack; in landscape a
  rail at the side so the day keeps its height). The v1 5-week screens are unchanged.
  - Progress: title (with the name), caution banner, set-aside notice, the count line, a full-width 56dp button
    "Start today's exercises" ("See today's exercises" once that day is done; without a start date it opens the
    first day not done, as at launch; when a start date puts today before the plan or after its last day it reads
    "Open the next exercises", so it never claims a day is today), the trail map and the safety notes.
  - Opening a day from outside Exercises (a map tap or that button) selects it and opens Exercises at its top
    (`NavMove.freshExercises`: its saved scroll is dropped while it is not shown). A bar tap keeps each tab
    where it was.
  - Exercises (renamed from "Today", which stays the day-strip marker): week tabs, or from font scale 1.5 a "Week 1
    of 4" stepper; the day strip; "Back to today" (an outlined 48dp button with a back arrow) when another day is selected and there is a dated
    today;
    the day's title with a short line ("Today · about 20 min"; the date for another day) and Home/Gym beside it
    (no "Training at" label); Run whole day (still gated on `run != null`, from the one remembered
    `DayRun.estimate`; it says "N timed", the items the run takes, so it never contradicts "N of M exercises
    ticked"; the "run is off" note replaces it while stop advice shows); the stop advice; the cards;
    "Show me" and Mark day done (once done, "Log how it went" opens that tab). The stepper shows "Done ✓" beside a
    done week, as the tabs do. "Show me" scrolls to an index looked up in one ordered row list (`ExercisesRow`),
    brings the stop row into view and moves focus (and TalkBack) to it.
  - How it went: the selected day with 56dp previous/next buttons (across weeks), its place without the minutes
    and a status ("✓ Day done" or "3 of 5 exercises ticked"); Next stops at a dated today (free without a start
    date). Entering it on a day after today goes back to today; only a real entry counts (the tab last shown is
    saved, so rotation and process restore keep the day), and when that changes the day, Exercises next opens at
    its top, as after a map tap (`HomeNav.enterWent`).
    Then the pain log ("Pain scores", day-neutral) with its advice under it, so advice never moves the pickers,
    then scores and achievements. The stop announcement runs once in the tab host, outside every tab and list,
    keyed by day, so it is heard whichever tab shows and never twice.
  - Settings: the ET-44 panel as a screen, without its frame; the header gear is gone. Done is removed: the name
    saves as it is typed and the other settings save when changed, so it had nothing to do; the bar and back
    leave the screen. The import help now says a file replaces the 5-week plan slot (or the last file loaded), not the
    plan in use, which is what the import does. One snackbar host at the scaffold serves all tabs.
  - The timer and day-run panels sit at the scaffold, above the bar, so they stay visible and running on every
    tab; keep-screen-on is unchanged. Their measured height plus 16dp is each tab's bottom padding, so Mark day
    done, achievements and Delete all progress can be scrolled above an open panel. The count line still drops
    its live region during a day run.
  - The tab is kept with `rememberSaveable` (rotation and process death); each tab keeps its scroll and fields
    while another shows (a saveable state holder). System back from Exercises, How it went or Settings goes to
    Progress; from Progress it leaves. Selected day and mode stay in `HomeViewModel`, shared by all tabs.
  - Bar labels: one line at full size; from font scale 1.5 up to two lines, all at one size shrunk only as far as
    the longest single word needs, so no word breaks. `fitWords` is a shared component, never below 40% size and
    unchanged when there is no room. At those sizes every label takes two lines' height, so the icons line up
    when one label wraps.
  - Not unit-tested: the per-timer reset of a stepper's live region (`key(timer.tag)`) is Compose state and the
    project has no Compose UI test setup, so it is left to review.
- **D26 (2026-12-26) The exercise figure moves while its timer runs (ET-55).** The owner asked for the figures to
  be animated while exercising. Both timer panels now show the running exercise's figure beside the totals row
  (the single panel's elapsed/left, the day run's session line), the row with room to spare.
  - What it does comes from the timer snapshot alone (`FigureMotion.from`, pure and unit-tested): a rep work step
    goes frame 1 -> 2 -> 1 once per rep at the rep pace, restarting at frame 1 on each counted rep (the service
    publishes at every count), so the count lands on frame 1 and a pace change goes on from the current pose at the
    new rate. A late count holds the figure on frame 1 rather than starting a rep early. Timed work with two
    frames loops every 1.8 s, or every 4.5 s in a work step longer than 20 s (`TimerSnapshot.stepMs`, the step's
    full length), so a long move does not look rushed; with one frame it is treated as a hold (the data has no
    other hold signal) and swells 7% over 2.4 s, enough to see. Get-ready, rest, switch, easy, a day run's get-ready (the next exercise's figure) and
    the end show frame 1 still; paused or not yet started freezes the pose where it is.
  - Two frames with the same shapes, joints, inks and fills morph joint by joint (`DiagramMorph`); any other pair
    cross-fades in the middle fifth of the move. The cycle eases in and out ((1 - cos 2πp) / 2).
  - Performance: the phase is a float state read only in draw and advanced by `withFrameNanos` while the motion
    runs and the screen is started (lifecycle STARTED), so the panel does not recompose per frame and nothing is
    drawn with the screen locked. Frame updates are capped at about 30 fps (28 ms apart), which is smooth for a
    stick figure and halves the work on 60 Hz screens. Coming back mid-rep re-syncs at the next count.
  - Size (`FigureSizing`): portrait up to 120dp, taking only the width the totals leave (never under 48dp); 96dp
    on a short portrait screen and from font 1.3 on 400dp and wider (at 120dp it outgrew the totals and pushed
    them into a scroll); 72dp from font 1.3 under 400dp wide (96dp still clipped there); landscape 96dp from
    360dp tall, else 64dp; 64dp from font 1.5 on 400dp and wider; hidden from font 1.5 under 400dp wide and in
    landscape at font 1.5, where the controls need the room. It stays 16dp clear of the controls below, and the
    hold's swell is clipped to the light cell's rounded shape.
  - The day run's totals are two short labels, "Done" and "Left (about)", each over a bare clock on one line, so
    they fit beside the figure (the single panel keeps "Elapsed" and "Left"); the compact line reads
    "Done 0:12 · Left (about) 17:02". TalkBack still hears the full sentence.
  - The timer bar keeps its #5A7489 track (3.08:1 on the panel), but the fill (#FF8A5C) is only 2.11:1 against
    it, and no single track colour reaches 3:1 against both the panel and the fill. So a 1dp panel-coloured edge
    marks where the fill ends: 6.49:1 against the fill and 3.08:1 against the track.
  - A tap on the moving figure freezes it and a second tap lets it go on (WCAG 2.2.2, pause moving content). A
    figure that is not moving ignores taps. A freeze holds through the reps of one work step and ends at the next
    step or exercise, a rest, a get-ready, a pause or the end, so the next work moves again unasked. While frozen a
    16dp pause mark sits in the cell's bottom-right corner, in the far-limb grey #728B9B (3:1 on the cell; the
    panel's light grey would vanish on the light cell). The tap is touch only: the figure stays decorative, so
    TalkBack neither reads it nor puts it in the focus order; the panel's Pause stops the whole run for everyone.
  - "Remove animations" (animator scale 0) shows the frames still, side by side and smaller. The figure is
    decorative (no description, no live region), since the panel already names the exercise and the step.
  - One lookup serves the pager and the panel: `HomeViewModel.timerItem(tag)` gives a `TimerItemRef` (programme,
    day, and the card's position, or null for a whole-day run, whose current item comes from the chain). After a
    process restart the run is unknown and the figure is left out. The Exercises pager's card for the item whose
    own timer is open moves its figure too (`DiagramSlot(motion =)`), until that run finishes.
  - The debug preview's invented poses were reshuffled so it has a two-frame rep, a two-frame loop and a one-frame
    hold to show.

- **D27 (2026-12-26) Release build with R8 and a local signing config (ET-56).** The owner wants a build for
  the phone that is smaller and closer to what ships. The release type turns on R8 (`isMinifyEnabled`,
  `isShrinkResources`, `proguard-android-optimize.txt` plus `app/proguard-rules.pro`): about 1.9 MB against
  17.9 MB for debug.
  - Keep rules: kotlinx.serialization, AndroidX and Compose ship their own; AGP keeps manifest components
    (including `timer.TimerService`). The app adds `-keepnames` for its own exceptions (shown by `simpleName` on
    the load-error screen and in logs) and, labelled belt-and-braces, its `$$serializer`s and
    `Companion.serializer()`. Handover assets are read by file name from `assets/`, which shrinking never touches.
  - Signing: a gitignored `keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`;
    template in `keystore.properties.example`), looked up in the checkout and then the main checkout (so worktree
    builds find it). A missing key, a relative `storeFile`, one inside the repo or a missing file fails release
    tasks only (`preReleaseBuild`), naming the key, never its value; debug builds are unaffected. Without the file
    the APK is unsigned, never silently debug-signed; `-Prelease.debugSign=true` signs it with the debug key
    for local testing. The keystore lives outside the repo (public, auto-pushed); `*.jks`, `*.keystore`, `*.p12`,
    `*.pfx` and `keystore.properties*` (except the example) are gitignored.
  - Versions: debug is fixed at versionCode 1 (`0.2-debug`), so a debug build from any worktree or older branch
    installs over another without a downgrade failure. Release takes `-PversionCode=N`, else
    `git rev-list --count HEAD`, so each newer commit can update the last install; a shallow clone or missing git
    FAILS the release build (a wrong, low versionCode would block later updates silently), as does a
    `-PversionCode` that is not a positive integer. `versionName` is
    `0.2.<versionCode>` (overridable). Going from a release back to debug needs `adb install -r -d`.
  - Data: a key change means uninstalling, which deletes the app's data, and Android backup does not restore it
    across a key change. Until there is an export/import path the docs recommend the debug build or the
    debug-signed release (same key, `install -r`), and give `run-as` copy and stdin-streamed restore
    commands (plain debug build only) for a private copy outside the repo, plus keeping `mapping.txt` per installed build.
  - `scripts/release.sh [page]` clears old release APKs, builds, and prints the APK path, size, mapping file and
    signing state via `apksigner verify --print-certs` (certificate name and digest only). How-to: `docs/release.md`.
- **D25 (2026-12-26) Swipe between exercises (ET-54).** The owner asked to swipe between exercises with how much
  time and how many exercises are done and left. Exercises now shows one exercise per page (`HorizontalPager`) under
  the week selector, day strip, day head with Home/Gym, the stop advice and Run whole day (or its "off" note), which
  stay outside the pages; the vertical list of cards is gone. The page logic is pure and unit-tested
  (`ExercisePager`); `DayCard`, the slots and the timers are unchanged.
  - The indicator over the pager reads "Exercise 3 of 6", "2 done · 4 left" ("All 6 done") and "About 12 min to go",
    between 56dp previous and next buttons (TalkBack users cannot swipe a pager reliably), with one segment per
    exercise: filled once ticked, taller with a dark outline for the one shown. A segment tap jumps there while there
    are at most 6 and each is at least 48dp wide ("Exercise N: name", plus ", done"); otherwise the bar is a picture,
    hidden from TalkBack, and swipe or previous/next move. In landscape the three run on one line, the place in bold.
    Done and left count every item of the day, as How it went's "N of M exercises ticked" does. The next card peeks
    in at the right edge (24dp end padding, 8dp between pages) as a hint that the pages swipe.
  - Minutes to go add up the unticked items with the day run's figures (D22): for each item a day run takes, its
    get-ready plus its timer's own length; count-up tests, rest, pack and text-only items count 0, as the run leaves
    them out. So with nothing ticked it equals the Run whole day button (a test asserts it). Rounded up to whole
    minutes, hidden at 0, and hidden during a whole-day run on that day, whose panel owns the time; the run panel's
    place says what it counts ("Timed 2 of 5", "Next up: timed 2 of 5"), since the run takes only the timed items.
  - Once any item the run takes is ticked, the button reads "Start the day over · N timed · M min": the run still
    starts from its first exercise. Starting from the first unticked one would need a start index through DayChain,
    its restart, ticks and the estimate; not worth it for this change.
  - The indicator's text is one polite live region ("Exercise 3 of 6: name. 2 done, 4 left, about 12 minutes to go";
    "Day summary." on the last page). It is live only for 1.5 s after a page settles, so a page change is spoken once
    and a tick on the same page (which updates the counts at once) is not; it is never live during a whole-day run on
    that day, whose panel is the one that speaks (D23), nor after an auto-advance, which moves focus to the new page. Checked with TalkBack on the emulator by counting speech
    requests (page change: spoken; tick: nothing), not by ear.
  - A summary page follows the last exercise: what is still to do, then while items are left (and the day is not
    done) a filled "Back to <first unticked>" with Mark day as done outlined; otherwise Mark day as done (or the
    day-done state). Log how it went shows in both, also before the day is done. Done, left and minutes stay in the
    indicator above it.
  - The page opened: the first unticked item (the summary when all are ticked) when a day is opened from Progress or
    the trail map (D24's fresh Exercises); otherwise the page each day was left on, kept per day in a saveable map
    (rotation, tab changes and process restore), keyed by programme id and day. After a single card's timer ticks its
    item the pager moves to the next unticked item after it (else the first unticked one, else the summary), once per
    run, only on that day and only while that item's page is still shown (`ExercisePager.advanceAfterTimer`, with
    `HomeViewModel.timerItem`). It then closes that finished timer panel if it is still shown (the tick stays), so the
    only filled button is the shown page's. Pages have a faint 1dp outline so the peeking next card reads as one; the
    summary has no end padding. Counts, minutes and the button's figures keep number and word together (non-breaking
    spaces); the day run speaks "Timed 2 of 5: name", as its panel reads. While a whole-day run on that day is open the pager follows its exercise, including
    the get-ready before it, and shows the summary when the run ends (a `timerItem` with no position, D26).
  - Layout: one vertical scroll holds the head, the indicator and the pager, whose height is the screen less the
    indicator (at least 40% of it). Dragging a page up first scrolls the head away, so the indicator ends up pinned
    over the page; each page scrolls on its own after that (large fonts, landscape, an open timer's room at the foot).
    Landscape keeps the two-column card inside each page. While stop advice shows, each page starts with the "stop
    advice is at the top" notice; "Show me" scrolls the head back and focuses the advice, so `ExercisesRow` and its
    computed row index are gone (the advice is always in the head).
  - Debug preview: `--ei page N` opens that page of the first day shown, until a day is opened afresh.

- **D28 (2026-12-26) Backend decisions from the owner (ET-58).** Given by the owner directly in the Android session.
  - Hosting: AWS eu-west-1 (Go on Lambda, API Gateway, DynamoDB, KMS, Terraform), designed in `backend/DESIGN.md`.
  - Retention: accounts unused for 24 months are deleted; deleted data can remain in backups for up to 7 days.
  - The backend stores a keyed hash (HMAC with its KMS key) of the Google `sub`, never the plain value. Google
    also sends email, name and picture in the ID token; the backend and the app discard them.
  - `resultId` (= `SessionResult.id`, a random id set once at save) joins the upload as its idempotency key, because
    `sessionId` repeats across workouts. Owner-approved; the keep-list change and its test land with ET-20.
  - (2026-12-26, ET-20) Code: `ResultExport.toUploadBatches` builds the `{"results":[...]}` bodies (at most 50 results
    and 256 KB each) and `ResultExport.check` leaves out and reports results the backend would reject; `UploadBatchTest`
    pins them against the shared `docs/examples/upload-batch.json`.
  - (2026-12-26, owner) Ids from imported plans (`programmeId`, `sessionId`, `exerciseId` of a plan loaded from a file)
    are swapped for stable random ids kept on the phone before upload, since their text is chosen by the plan's
    author; built-in programmes upload their fixed codes. Not yet implemented (its own task).
  - (2026-12-26, ET-61) Implements the line above, in `upload/UploadIds.kt`. `UploadPrep.prepare` (via
    `UploadIdStore.prepare` and `AppContainer.prepareUpload`, the only callers of `toUploadBatches`) swaps ids with
    `UploadIdMap` ("x-" + 22 base64url chars, per programme), then batches. A result keeps its ids only if its programme
    is built in, no import has used that id, and its session and every exercise id are known built-in codes of that
    programme (`BuiltInIds`: the shipped 5-week seed or the generated 28-day plan); otherwise all are swapped, which
    also covers imports never recorded (older imports, a restore). Every import is recorded before it commits, or is
    refused. The table is in noBackupFilesDir/upload/; "Clear all" deletes it and marks a loaded import again. An
    undecodable table is set aside, replaced by a fail-closed flag (nothing built in until "Clear all"), and the
    set-aside copy, which holds original imported ids, is then deleted.
  - Signing in uploads nothing: a separate "Upload my results" switch in Settings, off by default, turns uploads on.
  - Results queued for a signed-out account, or one the server reports deleted, stay on the phone 30 days, then
    are wiped (at once when the server says the account is gone).

- **D29 (2026-12-26) The upload outbox (ET-21, part one: no network, no sign-in yet).**
  - `upload/Outbox` is pure (clock and random injected); `OutboxStore` keeps it as one JSON file, written atomically
    like the rest of data/. An entry holds the `resultId`, the account id it was queued for, when it was queued,
    attempts, the next attempt time and an error code. The result body is not copied: it stays in the result store.
  - A result is queued only while someone is signed in and the upload switch is on for that account, and only once.
    Upload reads only the signed-in account's entries, at most 50 a batch, and none while the switch is off.
  - Accepted and duplicate remove the entry. Rejected, and any 4xx other than 401 and 429, keep it held with a code
    and never retry it automatically. A 401 asks for one token refresh and retry; a second one stops. A 429 waits for
    `Retry-After` (at most 24 h; 0 or less counts as missing) or backs off, at least 30 s. 5xx and network errors back off: 30 s doubling to 6 h, with the
    delay drawn between half and all of it so phones do not retry in step.
  - Stored error codes are short machine codes; a server reason that is not one is stored as `rejected`, so no free
    text is kept.
  - A signed-out account's entries stay 30 days from the first sign-out, then are purged; signing in again stops the
    countdown. If the clock went back, a sign-out time in the future counts as now, and a wait longer than 24 h is
    due now. "Account gone" from the server and deleting the account purge at once (D28). "Clear all progress"
    deletes the outbox file and its temp and set-aside copies; a file that will not delete is overwritten empty.
  - Location: `noBackupFilesDir/outbox/`, never under `filesDir` (`OutboxStore.location` refuses it). It holds account
    ids, and a queue restored on another phone would send under an account that may not be signed in there. The
    backup rules are include-only for `filesDir`, so they need no change; `BackupRulesTest` checks no rule names them.
  - `AppContainer.outbox` and `AppContainer.uploadSettings` are the only store instances; two would not share a lock.
  - Owner decisions, given 2026-12-26 after review of the first commit:
    - The upload switch starts off on a new phone: it is not restored by backup or device transfer. It is stored
      in `noBackupFilesDir/upload/` with the account that turned it on (`enabledForUserId`); another account signing
      in sees it off, and it cannot be on with nobody signed in. `uploadEnabledFor(userId)` is the only question
      asked. An `upload` field that the first commit wrote to user.json is read and ignored.
    - Turning the switch off stops uploading at once but keeps queued entries, unsent. They go again if it is turned
      back on for the same account. The 30-day purge and "Clear all progress" still apply to them.
  - "Clear all progress" empties the outbox but keeps the upload choice. When an account is gone or deleted,
    `UploadSettingsStore.onAccountRemoved` turns the switch off if it was given for that account.
  - Part one has no caller for `purgeExpired`, `signOut` or `accountGone`; part two runs the purge at app start and
    from the upload job.

- **D30 (2026-12-26) Google sign-in and the backend-token client (ET-59, part one).** Contract v0.2
  (`docs/backend-api.md` sections 2, 3 and 6); the backend and the Web OAuth client do not exist yet.
  - Config: gradle properties `backend.url` and `google.webClientId` (`-P`, else a gitignored `backend.properties` in
    the checkout or the main checkout) become `BuildConfig.BACKEND_URL` / `GOOGLE_WEB_CLIENT_ID`. Blank (the default)
    hides the account features; only plain URL and client-id characters are accepted (any build fails otherwise),
    and release builds fail on a non-https URL (`preReleaseBuild`). At run time `account/BackendConfig` again allows
    only https, or `http://10.0.2.2:<port>` in a debug build (whose debug-only network config permits cleartext to
    that host alone). Real values are never committed.
  - Permission: `android.permission.INTERNET`, added for this. It is a normal permission (no prompt). The app makes
    no network call unless the build has both values and the user taps "Sign in". Every request carries a fixed
    `User-Agent: elastic-trainer/<versionName>` in place of the platform default, which names the device model and
    build. The server necessarily sees the phone's IP address; per the backend design it does not store it.
  - Dependencies: `androidx.credentials:credentials` and `credentials-play-services-auth` 1.3.0 plus
    `com.google.android.libraries.identity.googleid:googleid` 1.1.1, the libraries Google documents for "Sign in
    with Google" through Credential Manager (the older Play services sign-in API is deprecated). An R8 keep rule
    from the Credential Manager guide keeps its reflectively loaded provider. HTTP uses the platform
    `HttpURLConnection` (no OkHttp): five small JSON calls do not justify another library, and tests use a fake
    `HttpTransport` instead of MockWebServer.
  - Sign-in: `POST /v1/auth/nonce`, then Credential Manager with `GetSignInWithGoogleOption` (the option Google pairs
    with a user-tapped button: it always shows the account chooser; `serverClientId` = the Web client id, `setNonce`),
    then `POST /v1/auth/google { idToken }`. No account on the phone and a setup problem get different messages.
    The button is outlined and labelled "Sign in" without Google's "G" mark (its official asset was not added); the
    help text says it uses your Google account. Leaves the phone at sign-in: the Google ID token and (inside it, and earlier from the server) the
    nonce; nothing else. The credential's email, display name and photo are never read, stored or logged; only
    `idToken` is taken from it. Replies are parsed into the token fields and `userId`; any other field is dropped.
  - Tokens: the access token stays in memory only. The refresh token and `userId` are one AES-256-GCM sealed file,
    `noBackupFilesDir/account.v1`, with a non-exportable Android Keystore key (`et_account_v1`), written by
    temp + fsync + rename. `noBackupFilesDir` is outside every backup rule (`BackupRulesTest` checks no rule
    could reach it). A file that definitely will not decrypt or parse (new phone, key lost, tampering) counts as signed
    out and is deleted; a transient read or Keystore error leaves it for the next start. Any failure to save
    (IO, `GeneralSecurityException`, `ProviderException`, ...) counts as not saved: sign-in then fails and revokes
    the new session with logout. An encrypt that hits an invalid key (`KeyPermanentlyInvalidatedException`) deletes
    the key and makes a new one, once. If sign-out or deletion cannot delete the file, the key is destroyed so the
    leftover can never be read, and the next start removes it.
    Tokens and bodies are never logged (`toString` of requests, replies and stored state leaves them out).
  - Refresh: one at a time (a `Mutex`); a caller that waited gets the token the other just fetched. The new refresh
    token is saved durably before the new access token is used; if the save fails the new access token is dropped
    and the old refresh token is kept (it still works under rule c). A lost reply keeps the old token and the retry
    gets the same new one (rule c). A bare 401 from refresh signs out (`AccountEvents.signedOut`); 429 (Retry-After as
    seconds or a date, capped at 24 h, optional) and 5xx keep the session. A 401 on a normal call refreshes once and
    retries. Errors are decided by status; the JSON error body is optional (API Gateway errors have none).
  - Account gone (contract section 6): only status 401 with error exactly `account_gone`, on any call or on refresh,
    signs out and fires `accountGone`; on `DELETE /v1/me` (or its refresh) it means an earlier delete got through and
    fires `accountDeleted`. A 404 is never "gone", including one from refresh during a delete: it is a failure.
  - Waking up (contract section 6): a 503 on nonce, sign-in, refresh or delete means the backend is waking; it is
    "try again later" (`ServerWaking`, with Retry-After when sent), Settings says "The server is waking up. Try
    again in a moment.", and a refresh 503 keeps the session. The 20 s read timeout leaves room for a slow first reply.
  - Cancellation: the Settings actions run on the application scope (`AccountController`), so rotating or leaving
    Settings does not cancel them, and their result is shown when the screen is back. Once the server has replied,
    the local commit (save, state, event) runs `NonCancellable`. Sign-in keeps only a weak reference to the Activity
    and uses it just for the account chooser step (if the screen is gone by then, sign-in ends as cancelled).
    Connect and read timeouts are 20 s each; there is no overall coroutine timeout, since it cannot interrupt a
    blocking `HttpURLConnection` read.
  - Account events: `AccountEvents { signedIn, signedOut, accountDeleted, accountGone }` with `NoAccountEvents` as
    the default in `AppContainer`; the outbox task wires it. Sign out calls `POST /v1/auth/logout` (best effort) and
    clears local state. "Delete my online account" (confirmed) calls `DELETE /v1/me`: 204 fires `accountDeleted`.
  - Settings: an "Account" section, only when both values are set: "Sign in", or "Signed in with Google" (which
    account is not kept or shown) with "Sign out" and, on its own line, "Delete my online account". Buttons show
    "Signing in…" etc. with a spinner while working; the status text is a polite live region. No upload switch here
    (another task). Debug builds can show the section over an invented in-memory account
    (`HomePreviewActivity --es account signedin`) for screenshots.
- **D31 (2026-12-26) Upload runner retry rules (ET-62).** `UploadRunner.runOnce` drains the signed-in account's due
  outbox entries through `POST /v1/results`. Pure Kotlin; network, tokens, results, id swap and saving are injected.
  - Nothing is sent, and no token is asked for, with uploads off, nobody signed in, or nothing due. Before every
    request consent is checked again and the token is asked for with the account it belongs to; a token for another
    account (or none) stops the run before anything more is sent.
  - Exceptions from the sender count as no reply, except cancellation, which propagates with nothing saved. The
    reply, its body and exception messages are never logged; the real sender stops reading after about 1 MB.
  - Bodies come only from `UploadPrep.prepare` (the app passes `prepareUpload`), so imported ids are always swapped.
  - 200: accepted and duplicate ids leave the outbox, rejected ones are held with their reason (accepted wins over
    rejected). A missing or malformed 200 body, or a batch id the reply leaves out, is a retryable server failure.
  - 401 with `error` exactly `account_gone`, or a refresh that says the account is gone: purge that account and stop.
    Any other 401 refreshes the token once per run and retries the batch once; a second 401 backs off and stops.
    A refresh that says signed out marks the sign-out (30-day rule) and stops, entries kept.
  - 429 waits for `Retry-After` (Outbox caps and defaults it). A 503 honours `Retry-After` when present (the
    backend waking up), with the same cap; other 5xx, no reply, a failed refresh or an unexpected status back off
    and stop. 400 holds the batch with the server's code and stops.
  - Any other 4xx (403, 404, 405, 409, ...) holds nothing: the run stops, entries stay as they were, and the next-run
    hint is at least 1 h away. A gateway 404 from a wrong address or an undeployed stage must never park the whole
    queue. So D29's "keep it held" for a 4xx now applies only to 400 (and to a single result still too large).
    (Amended 2027-01-01, ET-99: a 403 with no JSON `error` code is the CDN's per-address limit and is handled as a
    429 without `Retry-After`; see D53.)
  - 413 sends each half again, down to one result, which is then held locally as `too_large`.
  - Results missing from the store are held as `result_missing`; local check failures are held with their reason.
    If building the bodies fails for any reason except cancellation, nothing is sent and the run backs off.
  - Each answered batch is saved before the next is sent. The save takes a change, not a whole state, so results
    queued during a run are not overwritten; a failed save stops the run. The app's adapter must apply the change
    under OutboxStore's lock and return the saved state.

- **D32 (2026-12-27) Backend storage moves to PostgreSQL (Aurora).** Confirmed by the owner directly in the Android
  session, after the backend session proposed it. The API contract's requests and replies don't change. Because the
  database pauses when idle, the first request after a quiet spell can be slow or get `503` with `Retry-After`; the
  app retries later and a 503 from refresh never signs out (contract section 6). The privacy wording (deleted data
  stays in backups for up to 7 days) holds unless the backend session reports otherwise.

- **D33 (2026-12-27) Monorepo layout: the Android project lives in `android/` (ET-57).** `android/` holds the Gradle
  project (settings, root build, `gradle.properties`, `gradle/` with the wrapper and `libs.versions.toml`, `gradlew`,
  `app/`, `keystore.properties.example`). `backend/`, `docs/`, `design/`, `scripts/` and the agent files stay at the
  root. Gradle runs as `(cd android && ./gradlew …)`; scripts `cd` there themselves and work from any cwd. The build
  finds `design/` and `scripts/` one level up; `-Phandover.page=` is absolute or relative to `android/`
  (`../design/handover/index.html`). The gitignored `local.properties`, `keystore.properties` and `backend.properties`
  now live in `android/` (a worktree build still falls back to the main checkout's `android/` copy). The move was a
  pure `git mv` commit, separate from the path fixes, so rename detection follows the files in later merges.

- **D34 (2026-12-27) "Upload my results" switch, queueing and the background upload job (ET-64).**
  - Switch: in Settings, Account, only while signed in. Off by default, stored per account in noBackupFilesDir
    (`UploadSettingsStore`), so it is off for any other account and off again on a new phone. Its help says what goes
    (when you trained, which plan and session, how long it took and whether you finished, and per exercise its sets,
    reps, time and whether you skipped it; never names, notes, pain scores, test scores or weights) and that switching
    off stops uploads and keeps results not yet sent on the phone until it is switched back on. A line shows "N results
    waiting to upload" or "Nothing waiting to upload" while on, "N results not uploaded…" while off (nothing while off
    and empty). These counts, and the sign-out message, count only results that can still be sent; held ones (refused
    by the server, too large, or no longer stored) get their own line, "N couldn't be uploaded". Signing out with
    results waiting says they stay 30 days, then are deleted, and how to send them.
  - Queueing: `FileTrainerRepository` offers each durably saved result (timer runs and v1 sessions) to
    `UploadCoordinator.onResultSaved`, which queues it only for the signed-in account with the switch on. Default:
    results saved before the switch went on are not backfilled. The owner can change this default.
  - (review) Saves go through the same ordered queue as account events (the caller waits, at most 10 s), and
    `Outbox.enqueue` never clears a sign-out mark and queues nothing for a marked account (checked under the outbox
    lock); only sign-in clears it. Amends D29's "queuing drops the sign-out mark": a save racing a sign-out could
    otherwise erase the 30-day clock.
  - Account events (`UploadCoordinator` implements `AccountEvents`, run in order on the app scope): signed in →
    `Outbox.signIn`; signed out → `Outbox.signOut` (30-day clock); account gone or deleted → that account's entries
    purged and its switch off (`onAccountRemoved`). The runner's `AccountGone` stop (a `401 account_gone` from
    `POST /v1/results`) also turns the switch off and ends the session (`AccountSession.accountGone`: tokens and file
    cleared, signed out, `accountGone` fired once).
    `Outbox.purgeExpired` runs at app start and before each run.
  - Adapters: `StoreOutboxSaver` (`OutboxStore.apply`: read, change, write in one step under the store's lock, returns
    the saved state); `SessionUploadTokens` (a token with the account signed in before and after fetching it; every
    refresh failure except signed out or account gone is `Unavailable`; `AccountSession.refreshAfter401` forces one
    single-flight refresh); `HttpUploadSender` (`POST /v1/results`, bearer, the fixed User-Agent, a transport capped at
    about 1 MB where more counts as no reply, Retry-After as seconds or a date rounded up). Nothing logs replies,
    bodies, tokens or exception messages.
  - Job: WorkManager unique work `upload`, network CONNECTED, scheduled after a queued result, sign-in, switch-on and
    app start when something is due, delayed to the runner's hint and never sooner: after a 429, 5xx, no reply,
    another 4xx or a failed save, the hint is a floor that new results do not pull forward (in memory; a new process
    keeps an already scheduled job with KEEP). The worker runs `UploadRunner.runOnce` for the signed-in account, always
    returns success and schedules its next run from the hint (APPEND_OR_REPLACE from inside the job), so WorkManager's
    own retry is unused. No usable token waits 5 min. Switching off, signing out and account removal cancel it. With
    no `backend.url` there is no coordinator: nothing is queued and no job runs. The rules are the pure
    `UploadSchedule`.
  - New dependency: `androidx.work:work-runtime-ktx` 2.10.0. Reason: uploads and logout retries must run when the app
    is closed, wait for a network and survive reboots; WorkManager is the platform's supported way and the contract
    names it (section 5). It brings its own R8 rules and starts through androidx.startup.
  - Logout retry (contract section 2 after 960b361): tokens are cleared on the phone at once. On a 503, 429, other 5xx
    or no reply, the old refresh token goes to `noBackupFilesDir/logout-pending.v1`, sealed with its own Keystore key
    (`KeystoreCipher("et_logout_v1")`, never backed up or logged), and WorkManager unique work `logout` (network
    CONNECTED) retries `POST /v1/auth/logout` at most 5 times, waiting for Retry-After or 30 s doubling. The file holds
    one entry per signed-out token family (at most 10, the newest; a file over 64 KB is discarded), and an entry older
    than 60 days is dropped, since its family has ended by itself by then (contract section 2). Requests go out without
    the retry lock, and sign-out hands the token over after releasing the session lock, so signing out never waits on
    the network or the retry job. A token is deleted only on success, on a 401 or another final
    answer, or after its last attempt. (review) It is kept through a new sign-in and through Clear all progress, since
    a logout revokes only its own family and forgetting it would leave that family alive for 60 days. At app start the
    job is scheduled (KEEP) whenever the file holds anything, in case WorkManager was not ready when it was written.
  - "Clear all progress" still empties the outbox (D29); a pending logout is kept.
  - Permissions merged by work-runtime into every build, with or without a backend (all normal permissions: no
    prompt, not shown as a runtime choice): `ACCESS_NETWORK_STATE` (to hold a job until there is a network),
    `RECEIVE_BOOT_COMPLETED` (to put scheduled jobs back after a restart; its receiver is off until a job needs it),
    and `WAKE_LOCK` / `FOREGROUND_SERVICE` (already declared by the timer). Its components (job service, alarm and
    constraint receivers, a diagnostics receiver guarded by the system-only `DUMP` permission) do nothing without a
    scheduled job, and none is scheduled without `backend.url`.

- **D35 (2026-12-27) Backend review: accepted trade-offs and wording.** From the code, security and privacy reviews of
  the backend at 2095c12.
  - A refresh with the previous generation while the new pair is unused returns the current pair (contract rule c).
    It covers lost replies on poor signal; the cost is that a stolen previous token works until the new pair is used,
    when reuse revokes the family. Accepted, also recorded in backend/DESIGN.md. Superseded by D37: the owner chose a
    bounded window for this grace.
  - Expired sign-in records and deletion records go on a daily sweep, so the contract and README say "within a day"
    after the stated limits.
  - Each stored result also keeps the server's receipt time, used to spot recent activity on a restored copy; the
    contract and README now list it.

- **D36 (2026-12-27) Backend caps and what the app does at them (ET-67).**
  - Each account holds at most 5,000 stored results (about two years of daily training) and accepts at most 500 new
    results a day, so one account cannot fill the store.
  - Codes (contract section 4): a batch crossing the total cap gets 200 with the rest rejected as `storage_full`; an
    account already full gets a whole-request 403 `{"error":"storage_full"}` unless the batch is all duplicates
    (normal 200); the daily cap is a 429 with Retry-After of at most 24 h, which the app already honours (capped at
    24 h, `Outbox.MAX_RETRY_AFTER_MS`).
  - App: `storage_full` results get their own outbox state (`OutboxEntry.storageFull`), apart from held ones. They
    stay on the phone and are removed by Clear all, the account-gone purge and the 30-day sign-out purge like any
    other entry. While an account has any, nothing more is sent for it, and Settings shows one storage-full line
    counting them plus any saved since (no "waiting" line, as those will not upload either). They are released when
    the user opens the app (`UploadCoordinator.appOpened`, from MainActivity, skipped while a run is in flight; not on
    the upload job's cold start) and on a new sign-in, so a still-full server costs one request per opening, never a
    tight retry. A 403 with another code keeps the generic 4xx behaviour; one with no code is a 429 (ET-99, D53).

- **D37 (2026-12-27) Owner decisions for the backend.**
  - The refresh grace of D35 (contract rule c) gets a bound of 24-72 h (backend change); rule c is updated when the
    backend gives the exact window.
  - A per-address request limit (CloudFront + WAF) goes in front of the API, so one sender cannot block sign-in for
    everyone. WAF and CloudFront logging stay off (or exclude client IPs), so the README's "does not store your IP
    address" stays true.
  - The inactive-account cleanup deletes up to 50 accounts a day and raises an alarm for the rest, instead of
    deleting none.

- **D38 (2026-12-27) Built-in post-run routine (ET-68).** A committed routine, `post-run-v1`
  (`assets/programmes/post-run-v1.json`), with two sessions. `full` has 12 moves and about 14 minutes of exercise:
  an optional 2-minute walk, straight-knee and bent-knee calf stretches, kneeling hip, lying hamstring,
  lying buttock and side-lying thigh stretches, open book, glute bridge, bird dog, side plank on the knees and one-leg
  balance. `short` has 6 moves and about 5 minutes. Exercise codes are fixed (`pr-…`). Rests between sets are 10 s
  (the low end of the 10-15 s range) and rep paces are 3 s for bridges and 5 s for bird dog and open book. With
  rests and the 8 s side switches the timer runs about 18 and 5.5 minutes; the 14 and 5 minute labels count
  exercise time. New figures are in `assets/diagrams/post-run-poses.json`; bridge, bird dog and one-leg balance
  reuse the programme's figures.
  - The owner approved the routine and the safety text as written. The copy never claims that stretching stops
    soreness or injury: the evidence doesn't support it (see `docs/research/post-run.md` for sources).
  - The owner also decided that the "What do you want to do?" screen shows on every app open (ET-69/ET-70), that a
    finished post-run routine is logged separately and never ticks programme days, and that the safety notes carry
    a one-line wrist-guard tip.
  - `Routine` is its own model, not a `Programme`, because it has sessions rather than weeks of days. It reuses the
    v2 `Exercise`, which gains optional `equipment` and `why` fields. `DosePlanner.plan` and the rep
    `StepCompiler.compile` take an optional rest, with defaults that keep the 28-day programme's 20 s.
  - The routine and safety text are general advice for any adult, not specific to the owner, so committing them is
    consistent with D9, which keeps the designer's handover and the owner's details out of git.
  - Bundled assets share one capped reader (`CappedAssets`). The routine loader also rejects rep paces outside
    0-60 s, rests outside 0-120 s and doses with no timer.

- **D39 (2026-12-27) Start chooser: when it shows and where back goes (ET-69).** A fresh open (cold start, or the
  activity was destroyed) starts on "What do you want to do?". A fresh open while a timer or "Run whole day" is open
  (`TimerHub.state` set) skips the chooser and opens as before, so the running timer is in view at once
  (`StartGate.showChooser`). Rotation and a return from the background (also after process death with the task kept)
  keep the screen the user was on: that comes from `rememberSaveable` and the nav back stack, not from `StartGate`, and
  was checked by hand on the emulator (rotation on the chooser and on home after a pick).
  - Back: a choice opens on top of the chooser, so back from home's Progress tab (or the 5-week plan's screen) returns
    to the chooser, and back from the chooser leaves the app. The chooser works as the app's menu; leaving straight
    from home after picking would skip a screen the user just used. When the chooser was skipped, back from home
    leaves the app as before.
  - "Do something else" (a labelled action at the end of a row under the top edge, on home and on the 5-week screen;
    a swap icon, never a back arrow or the Back slot, so it is not mistaken for Back) clears the stack down to the
    chooser, so back from there always leaves. It is hidden while a timer or "Run whole day" is open. If the chooser is
    reached anyway (system back from home's Progress tab), a first card, "Back to the running timer" (larger, accent-outlined), returns to
    home, where the timer's panel shows on every tab.
  - "Today's training" does what Progress' start button does (today, else the next day to do) and its subtitle says
    what that is: "Day N · about M min", "Rest day" or "Done for today" for a dated today, "Next: Day N" without a
    start date or outside the plan (`StartGate.today`). The 5-week plan shows its next session ("Next: week W, day D",
    or "All sessions done") and opens its own screen. "See my progress" opens the Progress tab.
  - Post-run: an "After a run" heading above "Full stretch and strength" and "Quick stretch". Both call one hook,
    `onPostRun(PostRunSession.FULL | SHORT)`, which opens the routine screen on top of the chooser (ET-70, D40), so
    back returns to the chooser. `StartFeatures.POST_RUN` is on. The subtitles are worked out from the routine's
    timers (D40): About 20 min and About 7 min.
  - Layout: one column centred vertically in portrait (scrolls at large font sizes); two columns when the screen is
    wider than tall (training and progress on the left, the post-run pair on the right).
  - Settings (2026-12-27): a gear (48dp, "Settings") at the top end (above the heading, level with it in landscape)
    opens home on its Settings tab on top of the chooser; back returns straight to the chooser until another tab is
    picked. On the 5-week plan it opens that plan's screen, whose "More options" menu holds its settings (import,
    change programme).

- **D40 (2026-12-27) Post-run screen, its log and how it stays apart from programme progress (ET-70).**
  `PostRunScreen(session = "full" | "short", onClose)` ("After your run", with "Full stretch and strength" or "Quick
  stretch") opens from the start chooser, on top of it. It shows the routine's approved safety text with the
  wrist-guard tip always in view, "Run the whole routine", then the Exercises tab's pager: indicator, one card per move
  (figure moving while its timer runs, cue, Start timer / Count reps, How to sheet with the easier option, equipment
  and why) and a summary.
  - Safety text: open on the first visit only. It folds once a timer starts, Run is tapped or an item is ticked, and
    a local marker file (`post-run-safety-seen`, not backed up, never uploaded) keeps it folded on later visits. A
    tap on its header opens it again.
  - Stop advice: when today's pain log says stop (the same advice the day cards use, for the calendar's today of the
    selected programme), the stop banner shows at the top, "Run the whole routine" is replaced by "Whole-routine run
    is off today. See the advice above." (as the day's run button is) and the cards' Start buttons are drawn outlined,
    as on the day cards. Nothing else is blocked.
  - Timers: timed doses run on StepClock from `RoutineItem.timerPlan(restSeconds)`, rep doses on EngineCore from
    `RoutineItem.planItems`, so the 10 s rests and the 3 s / 5 s rep paces hold; the day-card path would use its 20 s
    rest and default pace. The run panel's pace and rest steppers work within the run; edits are not saved as
    overrides. The run panel says "Routine finished", "Start again" and "Stop the routine?" through `LocalRunWords`,
    only for this screen's own run.
  - Time shown: the chooser's "About N min" is the whole run, get-ready before each exercise included, to the nearest
    minute (a half rounds up): 1206 s gives About 20 min (full), 390 s About 7 min (short). The run button and the
    pager's minutes left round the same way, so the figures agree. The sum of the cards' own timers is 1101 s and
    335 s: ET-68's 1086 s and 330 s plus a 5 s get-ready per rep card. The approved 14 and 5 minute labels (exercise
    time) stay in the routine file and are not shown. The run buttons here and on the day ("Run whole day") have two
    lines: the action, then "N exercises · about M min" ("timed exercises" on the day, which can have untimed items).
  - The optional walk can be skipped (a "Skip this one" button on its card); a skipped walk leaves the whole run and
    still counts as complete.
  - Logging: post-run timers start with `record = false`, so `TimerResults` never files them under the selected
    programme and nothing is queued for upload. Each change (an item done, skipped or unticked, a timer closed) saves
    the session as it is under one id (`SessionResult`: programmeId `post-run-v1`, sessionId `full`/`short`, one log
    per move with sets, reps, work time and skipped; `completed` only when every move is done; `activeSeconds` is
    timer time, Restart and Again included), so process death still leaves an "ended early" record. The id and the
    statuses are kept in the screen's saved state, so a restored screen continues the same record. A session with
    nothing done is not kept. The log is `programmes/routine-log.json` (`RoutineLog`: atomic write, replace by id,
    newest 1,000 kept, a corrupt or over-4 MB file set aside, an unreadable one never overwritten). It is backed up
    like progress and removed with its leftovers by "Delete all progress". It never ticks a programme day, so the
    trail map and "N of 28 days done" do not change. Whether and how post-run sessions upload, with an activity
    field, is ET-71's decision; the upload keep-list is unchanged.
  - How it went gets an "After-run sessions" card (newest 20: the session's name, date and time with the year only
    when it is not this year, Done or Ended early, minutes of timer time) under the achievements, read from the log
    only. Progress shows the routine's riding tip under the safety notes.
  - Leaving (X or Back) asks first while a timer runs or when some but not all moves are done; the dialog says what is
    already saved. A failed save offers Try again or Leave anyway; the last saved-as-you-go record stays, and the
    dialog says so.

- **D41 (2026-12-27) Posting the app's sessions to Strava (owner's decisions, given directly in the Android session).**
  - Posted through the backend only, so the Strava client secret never ships in the app (see the earlier Strava options).
  - One Strava activity per finished training day (when the day is marked done, from its uploaded timed results) and
    one per post-run routine; never one per single exercise timer.
  - Automatic once a "Post to Strava" switch is on; off by default; queued offline like uploads.
  - Descriptive titles chosen from a fixed set and rendered by the backend (for example "Snowboard prep · Day 12",
    "Post-run stretch and strength"); sport type Workout; no exercise names, pain, notes or description text.
  - Only available while "Upload my results" is on: the backend posts from results it already stores. Post-run
    results therefore upload first (ET-71). The Strava activity follows the user's Strava privacy default.
  - The app sends the phone's UTC offset in minutes with each post so Strava shows the right local time; the backend
    uses it for that call only and does not store it (owner's yes, 2026-12-27).
  - Design agreed with the backend session (connect completes in the app with a one-time code; no Strava athlete id
    stored; a result in at most one post; an unknown outcome is final, so at worst a post is missed, never doubled).
  - PARKED: the owner has no Strava subscription yet, which Strava requires to create an API application. Nothing is
    built until the owner says so.

- **D42 (2026-12-27) Owner decisions on privacy wording and re-asking for after-run uploads.**
  - Approved Account paragraph wording: sign-in records are kept "up to 60 days after it was last used (at most a
    year)" and server clean-ups happen "normally within a day" (a backlog of inactive accounts clears at 50 a day).
    README and the backend contract match.
  - When after-run sessions start uploading (ET-71), anyone who switched uploads on under the old text gets a one-time
    notice ("Uploads now include your after-run sessions", Keep on / Turn off); after-run sessions do not upload
    until they answer.
- **D43 (2026-12-27) A timed card's run saves its result (bug fix).** StepClock never gave a RunResult, so a timed
  card run to the end (alone or inside Run whole day) saved and uploaded nothing. Now a Steps plan with an exercise
  id gives one result when the whole plan ends (never at an intermediate beep or step), shaped like EngineCore's:
  the card's groupId and exercise key, activeSeconds = the plan's length, one log via ExerciseLogs.foldSteps with
  sets = work steps (both sides of an "each" set count as one set), reps 0, workSeconds = work steps only.
  Early ends mirror EngineCore: Close or Reset before the end saves nothing; StepClock has no Skip, and Skip
  exercise in a day run abandons the exercise (no result). Count-up tests stay saved by hand; cores without an
  exercise id (demo, post-run timed cards) give none, and record = false runs are still kept out by RecordGate.

- **D44 (2026-12-27) Uploads carry the activity; after-run sessions upload (ET-71).** Implements D41's "post-run
  results upload first" and D42's re-ask, behind one switch: `UploadFeatures.SEND_ACTIVITY` (`upload/UploadFeatures.kt`),
  false until the backend accepts `activity`. While false, uploads are exactly as before ET-71: no `activity` field,
  after-run sessions never queued, no notice, the old switch text.
  - Keep-list: `activity` joins `ResultExport.UPLOAD_FIELDS` (contract section 4: `training` or `post_run`; missing
    means training). It is not stored on `SessionResult`: it comes from where the result is kept
    (`ResultExport.DERIVED`). `UploadPrep.activity` says `post_run` only for the built-in post-run routine's own results
    (programme `post-run-v1`, every id one of its codes, `BuiltInIds.routine`), decided before the id swap; anything
    else, an import that reused that id included, is `training` with swapped ids. Any other value is left out locally
    as `invalid_activity`. The shared `docs/examples/upload-batch.json` gains activities and one invented after-run
    result; the backend contract test lists `activity` as a sent field.
  - What is queued: a post-run record once it is final: when it is saved with every move done (finished), when the
    user leaves the post-run screen with a saved record (finished or ended early; `PostRunViewModel.reset`), or, at app
    start, when it was saved but never left and its last save is 12 hours old (`UploadCoordinator.finaliseStalePostRuns`,
    the app closed on the screen). Partial saves made as the session goes never queue. "Leave anyway" after a failed
    save (or leaving without saving) makes final, and so uploads, the last version that was saved; kept on purpose, as
    that version is what the log keeps. `Outbox.enqueueOnce` remembers the newest 1,000
    after-run ids (`OutboxState.queuedOnce`), so a record is queued at most once, even after it was sent or purged; a
    later save of the same record makes no second upload (the body is read from the routine log at send time, so an
    edit made before it is sent goes with it). A record that became final while it could not be queued (signed out,
    uploads off, not agreed) is remembered as decided (`Outbox.markDecided`); so is one whose first save happens while
    it could not be queued (flag off, signed out, uploads off, not agreed; `UploadCoordinator.onPostRunStarted`), so
    it never uploads later, whoever signs in. The start-up sweep only takes sessions started after the latest of: the
    agreement, the last sign-in, the last sign-out and the last Clear all (`UploadSettings.afterRunSinceEpochMs`, moved
    to now by each of those), and the last outbox reset (`OutboxState.resetAtEpochMs`, set when the outbox file is set
    aside as unreadable or emptied, since its `queuedOnce` memory is then lost). Consent is checked when the session
    happened, not only when the sweep runs, so a session done signed out or under another account and left open on
    screen never uploads under the account that signs in next. One result per session: programme `post-run-v1`, session `full`/`short`, one entry per
    move, the same allow-listed fields. Per-account queueing, the 30-day sign-out purge, the account-gone purge and
    Clear all apply as to other results; the purges keep `queuedOnce`, and Clear all wipes it along with the routine log.
  - Flag turned back off: `UploadPrep.prepare` holds a queued after-run result locally as `activity_off` instead of
    sending it without `activity`, where the server would count it as training.
  - Agreement: `UploadSettings.afterRunForUserId` (in `noBackupFilesDir/upload/` with the switch, never backed up)
    names the account that agreed to after-run uploads. Switching on under the new text sets it; a settings file
    from before has none, so an account with uploads on sees the one-time notice ("Uploads now include your after-run
    sessions", "Keep uploads on" / "Turn uploads off") over any screen, which back and outside taps do not close. Until
    it is answered, after-run sessions are not queued; training results still are. "Turn uploads off" is the switch
    going off; switching back on later agrees under the new text.

- **D45 (2026-12-28) A website to view uploaded progress (owner's decisions, given directly in the Android session).**
  - The site shows uploaded results (history, timing, stats) in the app's look. The owner chose to also upload which
    programme days are done, so the site can show days done and the trail map. That is a new upload field: it needs
    its own DECISIONS entry, keep-list test and a consent notice whose wording the owner approves before it ships.
    Pain scores, notes, weights and test scores still never leave the phone.
  - Exercise names come from the local handover at build time, as in the app; they never go in git, so only a
    machine with the handover file can build the site.
  - Hosted at trainer.elasticninja.com.
  - Sign-in: Google with the existing Web client ID; the backend sets a short HttpOnly, Secure session cookie. No
    tokens in browser JavaScript storage.
  - The backend session (melk) owns the read API, the cookie session and the hosting; this session owns the site
    and the app's day-ticks upload. Tasks are filed once the contract is agreed.
  - Owner's follow-up answers (2026-12-28): exercise and day names may sit in the site's built code, readable by
    anyone who loads it (the built site is deployed, never committed; names.json keeps only short names, no how-to,
    cues or pain copy). First agreement to upload days done sends the days already done. "Delete all progress"
    also clears the server's days-done record (uploaded results stay until the online account is deleted).
    "Streak" means weeks in a row with at least one session.

- **D46 (2026-12-28) Uploading which programme days are done (ET-75).** Carries out D45's choice to upload days done.
  - What is sent (amended ET-74, 2026-12-28, replacing a whole-state PUT snapshot): per-day changes, contract v0.3
    section 5a. The sync store keeps the last set of days done sent per account and programme, diffs it on each save
    and sends `POST /v1/progress/{programmeId}/changes` with `{ day, done, changedAtEpochMs }` for each changed day,
    stamped with the phone time it noticed the change. The server keeps each day's newest change, so late or
    repeated sends do no harm. `programmeId` goes through the same id swap as results (D28, `UploadIds`), so an
    imported plan never sends its author's ids.
  - What stays on the phone: every other `ProgressState` property: `ticks`, `startDate`, `weights`, `tests`, `own`,
    `custom` and `pain`.
  - Consent: the same "Upload my results" switch plus a new per-account agreement, kept with the switch in
    `UploadSettings` (like D42/D44's after-run re-ask). Nothing is sent until the one-time notice is answered. The
    notice wording needs the owner's approval before ET-80 turns it on; until then `UploadFeatures.SEND_DAYS_DONE`
    is false and nothing about days done is queued or sent.
  - Owner's answers (D45 follow-up): the first agreement sends the days already done: one changes request with
    `done: true` for each day done, stamped at the agreement time. "Delete all progress" sends
    `POST /v1/progress/{programmeId}/clear`, so the server's record clears (uploaded results stay until the online
    account is deleted). Sign-out drops unsent changes, since they are state and not history, and the next sign-in with the agreement
    given resends the current days done. `account_gone` purges them and stops, as for results.
  - Server side (backend tasks): stored per account and programme; included in account deletion, the inactive-account
    sweep and the re-delete after a backup restore.
  - Keep-list: adding these fields to `ResultExport`'s upload keep-list and its tests is ET-76.
  - Keep-list and agreement (ET-76, ET-77, 2026-12-28): `ResultExport` adds `PROGRESS_CHANGE_FIELDS` {`day`, `done`,
    `changedAtEpochMs`} and `PROGRESS_CLEAR_FIELDS` {`clearedAtEpochMs`}; `programmeId` goes only in the path. At most
    400 changes per request; days outside 0..999 are dropped and larger sets are split. The path id comes from
    `UploadPrep.progressProgrammeId` (same swap table as results); an id failing the contract pattern sends nothing.
    The agreement (`daysDoneForUserId`, `daysDoneAgreedAtEpochMs`) belongs to one account, survives sign-out, sign-in
    and Clear all like the switch (D29), and is dropped when uploads are switched on again, off, or the account is
    removed; only the one-time notice grants it. A built-in programme's days-done id is its raw id, while a result with
    an unknown session or exercise id gets a swapped programme id (D28), so the website must not assume they match.
  - Review points (contract v0.3.1, 2026-12-28): each day is stamped with the time the phone first noticed it done or
    not done (agreement time only for days with no stored time), so an old phone cannot revive days cleared elsewhere.
    The 51st programme gets 403 `too_many_programmes`; the app then holds only that programme's items and keeps
    uploading the rest. "Delete all progress" while signed in always sends the clear, whatever the upload switch says,
    queued and retried until it goes through or the user signs out or the account is gone (owner decision; a clear the
    server keeps refusing is given up, see ET-95 below).
  - Notice and agreement (ET-79, 2026-12-28): switching uploads on while they are already on for that account changes
    nothing, so both the days-done and after-run agreements and the after-run start time are kept; only an off-to-on
    change, another account, switching off or removing the account drops them. Only "Keep uploads on" on the one-time
    notice grants the days-done agreement, and only while `SEND_DAYS_DONE` is on. The notice cannot be dismissed and
    waits while the after-run notice is up. Declining means "Turn uploads off", which stops all uploads (bundled
    consent, as in D42). The owner approved the notice title and body on 2026-12-28; the switch help text
    (`upload_help_days_done`) still needs approval before ET-80.
  - Days-done sync job (ET-78, 2026-12-28): state is one file, `noBackupFilesDir/upload/days-done.json` (atomic, never
    backed up, 512 KB cap on read and write; `UploadSettings` also refuses to write over its cap). Per account and
    programme it holds the last-sent days, pending changes (stamped when noticed), pending clears and one wait; per
    phone it holds seen times for days 0..999 and the 50 most recently changed programmes, kept through sign-out and
    reset by Clear all. It is deleted at start when the flag is off or there is no backend. Days done go after
    results in the same job; clears go before changes, consent is re-checked before each changes request, and results
    are never sent before their D31 floor. Backfill, at first agreement and at every agreed sign-in, sends
    `done:true` for days done and `done:false` for days seen becoming not done, each with its seen time, using the
    agreement or sign-in time only when none is stored, and never a clear. "Delete all progress" while signed in
    always queues a clear for each day-based programme and each programme sent before, whatever the switch (owner
    decision); the path id is looked up before the id table is wiped, and it is retried until it goes through, the
    account is gone or the user signs out (or, for a refused clear, until ET-95's give-up). Replies: 400 to a changes request dropped with a logged code only (a 400 to
    a clear is re-stamped and retried, see ET-93 below), 401 refresh once, `account_gone` purges, 429/503 honour
    `Retry-After` (24 h cap), 403 `too_many_programmes` drops only that programme's pending items, a 403 with no
    code is a 429 without `Retry-After` (ET-99, D53), other 4xx a 1 h floor. Accepted gaps, to be confirmed by the owner before ET-80: a clear done while signed out, dropped by sign-out
    or skipped by the 10 s pre-wipe timeout never reaches the server; seen times belong to the phone, so a second
    account's backfill carries the first account's tick times.
  - Owner answers on the ET-78 gaps (2026-12-28): (1) a clear refused with 400 is re-stamped with a time the server
    accepts and retried, not dropped (to build before ET-80); (2) backfill keeps each day's real seen time, including
    times from before the agreement, which the approved notice covers; (3) a pending clear dropped at sign-out is
    accepted; (4) a clear record per built-in programme at Delete all progress is accepted; (5) seen times belonging
    to the phone, not the account, is accepted. README and help text must say (4) and (5) when ET-80 turns this on.
  - Refused clears (ET-93, 2026-12-28), carrying out answer (1); all behind `SEND_DAYS_DONE`. A clear refused with 400
    is not dropped here (ET-95 adds a give-up below). It is re-stamped to S = max(min(server time, its stamp, oldest pending change of that
    programme - 1), floor) and sent again at once, at most once per clear per run, and only if the 400 code differs
    from the one it was last re-stamped for or S is earlier than its stamp. The floor is the newest change stamp from
    this phone the server accepted (2xx) for that programme since the last Delete all progress, so the clear still
    removes those days.
    Server time is the latest `Date` header from a days-done reply in this run, ignored if before 2025-01-01 or over a
    year after phone time; with none, max(saved last server time, phone time - 48 h). Otherwise the clear is held 1 h,
    doubling on each further refusal, capped at 24 h; a hold over 25 h ahead (clock moved back) counts as due. Only
    codes are logged. Changes for that programme wait and go after the clear; a pending change stamped at or before S
    moves to S + 1 so the server does not ignore it (an exception to "stamped when first noticed"). The clear stays
    queued until it goes through, ET-95's give-up, sign-out (dropped, gap 3) or `account_gone` (purged). A clear refused for a reason
    other than the clock is retried daily and holds that programme's day changes meanwhile (owner awareness; ET-95 later added
    a give-up). New `days-done.json` fields (never backed up): per clear `restampedFor`, `refusals`, `notBeforeEpochMs`,
    `floorMs`; per record `sentMaxMs`; per phone `serverSeenMs` (a server clock reading only, kept over sign-out and
    Clear all, gone when the file is deleted). Per-account fields go at sign-out and `account_gone`. Delete all progress
    drops `sentMaxMs` from every record that gets no clear in that call (accepted: its later clear has no floor).
    Accepted gap: a re-stamped clear earlier than the real delete does not remove days ticked on another phone with
    times after S.
  - Giving up a refused clear (ET-95, 2027-01-01), owner decision. A 400 still re-stamps and retries once per run as
    above. Otherwise the clear is given up (dropped) only when all hold: its code is not `in_future`
    (`DaysDone.CLOCK_CODE`; the clear endpoint, not built yet, must answer the 24 h-ahead rule with 400
    `{"error":"in_future"}`, with a test; results use the same code as a per-item reason);
    at least 7 days (`GIVE_UP_AFTER_MS`) have passed since its first refusal; and it has been held at least 8 times
    counting this refusal (`GIVE_UP_MIN_REFUSALS`, so a clock jumped forward cannot give up after a few refusals; with
    normal backoff the 7 days bind). Else it is held as in ET-93. An `in_future` refusal still counts towards the
    refusals and the first-refusal time. A body with no readable code counts as `bad_request`, which can be given up.
    New per-clear field `firstRefusedMs` (phone time of the first 400; kept by re-stamps; reset to now if phone time is
    before it). A clear replaced by a new Delete all progress starts fresh; clears saved before ET-95 start their 7
    days at their first refusal after the update. On give-up only that clear goes (and only if it is still the clear
    judged; a replacement saved meanwhile is kept and nothing is logged), the changes held behind it are released and
    go in the same run, and only `upload: days_done_clear_given_up <code>` is logged. New `days-done.json` field
    `clearGivenUp` (never backed up): account -> server path ids given up. A path leaves only when a clear of that same
    path gets 2xx (an imported programme's new path after Delete all does not hide the old one); an account's entries
    go at sign-out, `account_gone` and account delete. Settings shows one line while the signed-in account has any
    entry and `SEND_DAYS_DONE` is on (with the flag off the file is deleted at start). Text
    `upload_days_done_clear_given_up`: "Delete all progress couldn't remove your days done from our server. To remove
    them, use Delete my online account below."
    Owner-approved 2027-01-01 (given directly in the Android session): the wording; the 8-hold minimum; sign-out removes the only notice while the
    given-up days stay on the server; the account-delete dialog (`account_delete_body`) does not mention days done;
    after a give-up the phone's last-sent record assumes the server was cleared, so old server days are never sent
    as not done.
  - Clear stamp floor (ET-96, 2027-01-01). A Delete all clear is stamped max(phone now, floor) on the first try (before,
    the floor applied only to re-stamps after a 400). Why: a phone clock that ran fast and was then corrected would
    stamp the clear below changes already stored, and the server (newest time wins) keeps them. Floor = newest change
    or clear stamp this phone has sent for that programme, including sent with no answer (a lost reply may hide a
    stored change). The in-flight batch's newest stamp (`sendingMs`) is saved before the request goes out; when a
    different batch goes out the previous one moves to `unansweredMs` (a resend of the same batch does not); a 2xx
    counts it, a 400 or 403 `too_many_programmes` takes it back.
  - Two floors. Answered (`floorMs`, `sentMaxMs`, `clearedMs`): stamps answered 2xx, never capped, as the server
    stored them within its allowance. Unanswered (`PendingClear.unansweredFloorMs`/`sentMs`,
    `DaysDoneRecord.sendingMs`/`unansweredMs`): capped at best known server time + 24 h (`SERVER_AHEAD_MS`, matching
    the server's future allowance); at Delete all the base is max(saved server time, phone now), at a re-stamp the
    run's server time. Deliberate limit: an unanswered stamp from a clock over 24 h fast that the server did store is
    capped, so a clear may go below it; accepted against a clear refused `in_future` and held forever.
  - An accepted clear's stamp (`clearedMs`, and into `sentMaxMs`) floors the next clear; a given-up clear hands its
    floors back (`sentMaxMs`, capped `unansweredMs`) so the next Delete all is still floored. Pending changes at or
    before a waiting clear's floor, or after an accepted clear's stamp, are moved to that value + 1 (`Long.MAX`
    guarded). When a re-stamp lowers a clear to S, pending changes the old floor had lifted (stamped in
    (S, old floor + 1]) come down to S + 1; later ones keep their stamps.
  - Retention: after an accepted Delete all the phone keeps a small per-account, per-programme record holding only
    the newest accepted stamp(s) (no days) in the no-backup days-done file, until the next Delete all, sign-out or
    account removal. A later Delete all therefore also sends a clear for each programme cleared before (harmless;
    it carries the floor). Request bodies are unchanged; new fields are local only; old files still load (fields
    default null).
  - Floor hardening (ET-97, 2027-01-01). Phone side only; request bodies and the server are unchanged.
    - In-flight stamp kept apart: a clear queued while a changes batch is in flight keeps that batch's stamp in
      `PendingClear.sendingFloorMs`, apart from `unansweredFloorMs`. Only that batch's answer or refusal removes it;
      older unanswered stamps stay. Clears saved by an ET-96 build keep the merged stamp in `unansweredFloorMs` after
      upgrade: it errs high, is still capped and cannot wedge a clear.
    - Cap: unanswered floors are capped at server time + 24 h - 1 s (`CAP_ROOM_MS`), not + 24 h. The 1 s leaves room
      for changes moved to S + 1 and stepped after it to stay within "more than 24 h ahead", the only stamps the
      server refuses. An accepted clear caps the earlier unanswered stamps it settles the same way; its own accepted
      stamp is never capped.
    - Pending changes at or before an accepted clear are stamped strictly after max(the clear, the newest answered
      stamp, the in-flight and unanswered stamps capped as above), 1 ms apart in queue order, so a day changed again
      never reuses a stamp it was sent with (server ties go to not done). While a clear still waits they stay at
      floor + 1, so a re-stamp can lower them.
    - Server time: the app keeps a reference, a server `Date` plus the phone time it was read (`serverSeenMs`,
      `serverSeenAtMs`; phone-level, no account link). A plausible Date is used for the run, clamped to at most
      reference + phone time since + 5 min (`boundedServerMs`). A Date more than 5 min below the expected time is used as is for the run, so an
      `in_future` refusal always resolves, but it is not saved. The reference is replaced (`newServerReference`) only
      by a Date within 5 min of the expected one, or when there is none, it is over 24 h of phone time old, or the
      phone clock moved back. Why: one stale or bogus Date could otherwise loosen (high) or shrink (low) the caps for
      a day. Trade-off (review N1): a wrong reference taken with no bound (none saved, over 24 h of phone time old,
      or the phone clock moved back; e.g. a Date far ahead but plausible) can hold for up to 24 h. Runs still use correct lower Dates, but saved-state caps can be too loose or too tight until it ages out. A high one fails
      toward `in_future` refusals and re-stamps, not lost data. A low one (e.g. a stale but plausible Date with none
      saved) clamps correct higher Dates down and tightens the caps for up to 24 h, so a Delete all may stay below a
      change the server already holds (a gap the kept floors of ET-98 narrow, below).
    - Delete all re-sends clears: see the ET-96 retention bullet above.
    - Floors are dropped at sign-out in ET-97 builds (`dropAccount`). Kept across sign-out from ET-98: see the next bullet.
  - Kept floors (ET-98, 2027-01-01). Owner decision: keep the floors through sign-out. Owner confirmed 2027-01-01 (given directly in the Android session) the three kept times per account and plan, the 30 days counted from the latest sign-out, and the README line for what the phone keeps after sign-out (added with ET-80). Without them, after sign-out
    and back in, a Delete all or backfill could be stamped below a change the server holds, and days stayed on the
    server and website.
    - Supersedes the sign-out parts of the ET-93 "Per-account fields go at sign-out" and ET-96 "Retention" bullets
      above: floors now survive sign-out as kept floors; a pending clear itself is still dropped at sign-out.
    - Stored per account and server programme (path) id in `DaysDoneState.keptFloors`: `KeptFloor(userId, pathId,
      sentMaxMs, clearedMs, unansweredMs)`, plus `keptSignedOutAtMs` (first sign-out time per account), in
      `days-done.json` in `noBackupFilesDir/upload`, never backed up. Only ids and times; nothing new is uploaded or
      logged. Three timestamps, not one, because they are trusted differently: answered (`sentMaxMs`, uncapped), cleared
      (a clear sent with no answer, capped at max(saved plausible server time, now) + 24 h - 1 s as `giveUpClear`
      does; it lifts backfill days at or below it) and unanswered (capped again when used). Backfill stamps are not
      lifted wholesale.
    - Used again only when the same account signs back in (`DaysDone.signIn`, from `restoreDays` in `signedIn`,
      retried at `start()`), and merged before a signed-in Delete all, so a later Delete all or backfill behaves as if
      the floors had never been dropped. A failed read at sign-in (partial restore) keeps unmatched floors while signed
      in; a complete read drops floors of programmes absent then. A path read error at sign-out keeps that record
      floor-only (timestamps and local programme id) with the mark.
    - Removed: at once on account delete and `account_gone` (`dropAccount`); at most 30 days after sign-out by
      `purgeKept` (at app start and every upload run, and at a signed-in Delete all and at sign-in when that account
      has kept floors or a mark; same clock-moved-back rule as the outbox purge;
      floor-only records of an expired account go even if it is signed in; floors with no mark go unless they are the
      signed-in account's); the whole file when the flag or backend is off. Capped at `MAX_KEPT_FLOORS` = 100: the
      account signing out now is kept first, others by newest mark, no mark oldest.
    - Delete all (signed in or out) does not remove kept floors: the server still holds those stamps, so the next
      Delete all must stay above them.
    - Known limits: floors help only after the same account signs back in within 30 days. Another phone's fast clock, a
      given-up clear, a programme with no server path id at sign-out or sign-in, an account signed out over 30 days,
      changes this phone sent before its floors were kept (builds before ET-98), or floors dropped by the 100-entry
      cap can still leave days on the server after Delete all.
    - Notice `upload_days_done_body` now says: "They stay on our server until you delete your online account. Delete
      all progress, while signed in, normally removes them too; signing out or turning uploads off doesn't."
      Owner-approved 2027-01-01.
    - Server reference rule (security L2): a saved `serverSeenMs`/`serverSeenAtMs` that fails the plausibility bounds
      is ignored at every read site (`serverSeen`, `serverSeenAt`, `plausibleSeenAtMs`). Arithmetic saturates, so
      `newServerReference` and `plausibleServerMs` cannot wrap.

- **D47 (2026-12-28) The website scaffold (`web/`).**
  - Carries out D45's website: the scaffold only. The site is built to static files; hosting is owned by the backend session (D45).
  - Stack: Vite + TypeScript + Preact, with no router, chart, CSS or state library. Why: a small bundle, familiar JSX,
    and nothing else to keep patched. Dev tools are vite, typescript, @preact/preset-vite and vitest only.
  - Hash routing (`#/progress`, `#/history`, `#/stats`): the site is static hosting, so there are no server rewrites.
  - System fonts only (a condensed stack, tabular figures for numbers): no font download, for privacy and speed.
  - Colours and the type scale are copied from the app theme (`TrainerColors`, `WeekStyle`) into `tokens.css`. A
    contrast test ports `Contrast.kt` and checks each pair the site uses (4.5:1 text, 3:1 large text and graphics, as
    the app's own test) against the values parsed from `tokens.css`.
  - CSP intent: no inline scripts, handlers or styles (no module-preload polyfill), so a strict
    Content-Security-Policy can be served. A test builds the site and checks `index.html`.
  - The Google client id lives in `web/config.local.json` (gitignored); any build fails while it is empty.
  - Toolchain is held at the last Node-18-compatible versions (vite 5.4.21, @preact/preset-vite 2.9.4, vitest 2.1.9,
    typescript 5.6.3, preact 10.25.4). Remaining `npm audit` advisories are in dev/build tools only; `npm audit --omit=dev`
    is clean and none are in the shipped bundle. Re-check when Node is raised.

- **D48 (2026-12-28) Website stats rules (ET-85).** Weeks are ISO-8601 weeks starting Monday, worked out in the
  browser's own time zone, which is passed in and never sent. The current streak stays alive while the current week is
  still empty and counts back from last week; weeks after now count only towards the longest streak. Any training
  session counts towards the streak, completed or ended early. Results are counted per resultId, never merged by
  sessionId. Every function is told which activity to use (training or after-run; a missing activity means training),
  so the two never mix. Per-exercise series leave out skipped entries; skips are counted separately. The API client
  (ET-83) must validate results against contract section 4 before they reach these functions.

- **D49 (2026-12-28) Website trail map wording and panel (ET-86).** The web map is a read-only port of the app's trail
  map (`TrailLayout.kt` to `trailLayout.ts`). Its screen-reader day list calls the first open day "Next up", not the
  app's "Today", because the site shows uploaded days, not a calendar day. The map sits on its own background panel,
  because the snow colour equals the card surface; map colours are graphics pairs checked at 3:1 by the contrast test.
  Two Kotlin layout tests were not ported (a source grep, and one needing the local handover); hand-worked golden
  coordinates are tested instead.

- **D50 (2026-12-28) The website's end-to-end harness (ET-82).** Playwright 1.61.1 and @axe-core/playwright 4.13.0
  are pinned exactly (4.13.0 is the newest axe on the held Node 18 toolchain, D47; re-check both when Node is raised).
  The Content-Security-Policy lives once, in `web/e2e/csp.ts`, checked against `docs/backend-api.md` 5b, and the test
  server sends exactly that policy. Google sign-in is faked only when the Vite mode is exactly `e2e`, which builds to
  `dist-e2e/` with a dummy client id and ignores local config, so it can never become a deployable `dist/`; the fake
  script is served same-origin by the test server only. A guard fixture fails any test on a CSP violation, a page or
  console error, or a request leaving localhost. The mock API fixes codes the contract leaves open (403 `bad_origin`,
  401 `invalid_token`, 400 `invalid_cursor`); if the backend picks others, change the mock and the contract together.

- **D51 (2026-12-28) Website names come from the local handover, with a keep-list and a dist check (ET-84).** Carries
  out D45's "names come from the local handover at build time" and refines its wording.
  - `web/generated/names.json` (gitignored) is a keep-list for the built site: `schema`, `source` (`handover` or
    `fallback`), programme `programmeId`, days (`index`, `week`, `title`, `rest`, `exerciseIds`), items (`exerciseId`,
    `name`), and after-run `programmeId`, sessions (`sessionId`, `title`) and items. It is built field by field; how-to,
    cues, tests and copy are never read. Every text is 1-40 characters with no control characters; every week must
    have exactly 7 days, so `index = week * 7 + day`. The app's item group ids are `day{index}.item{position}` and
    `postrun.item{position}`; there is no day-level group id.
  - Without the page (or a page off its pin) the build uses "Day n" / "Exercise n" with a warning, fine for dev and CI.
    Deploy builds set `NAMES_STRICT=1`, which fails instead, so any machine can build a generic-label site but only a
    machine with the handover can build the deployed one.
  - After `vite build`, `postbuild` scans `dist/` with the handover denylist and prints counts only; a hit deletes
    `dist/` and fails the build. With no denylist, a build carrying handover names, or a strict build, fails.
    `npm run build` is the only supported build. `NAMES_GENERATOR` (a fake for tests) is honoured only under vitest.
  - Why: the site's code is readable by anyone who loads it (D45), so a build must not carry more than the short
    names, and a leak must stop the deploy.

- **D52 (2026-12-28) Requests may pass through Amazon's network outside Ireland (owner's decision, given directly in
  the Android session).** With CloudFront in front of the API and the website (BE-14), requests reach an Amazon edge
  site near the person first and are readable there briefly; storage stays in Ireland, and the edge uses the internet
  address only for the per-address sign-in limit, without storing it. The owner accepts this and approved the wording
  that replaces "Servers are in Ireland." in the app (`account_help_server`), the README and the website's sign-in page:
  "Your data is stored in Ireland. Amazon's network passes your requests on and may handle them briefly in other
  countries. It also uses your internet address briefly to limit repeated sign-in attempts. We don't store it."
  The app wording ships before the dev API moves behind CloudFront (agreed with the backend session, bus 4447).
  (Amended 2027-01-01, ET-99.) The per-address limit now counts every request, not only sign-ins (backend bus 4905),
  so the owner approved on 2027-01-01 replacing "to limit repeated sign-in attempts" with "to limit how many
  requests one address can make" in the same three places; the rest of the wording is unchanged.
- **D53 (2026-12-28) A sign-in 403 without the contract's `error` code is the CDN sign-in limit (ET-92).** On
  `POST /v1/auth/nonce` and `POST /v1/auth/google`, a 403 whose body has no JSON `error` code (empty, `{}`,
  `{"message":..}`, `{"error":null}`, HTML) maps to `AccountOutcome.SignInLimited`, shown with the owner-approved text
  "Too many sign-in tries from this network. Wait a few minutes, then try again." (the limit is per internet address,
  so shared Wi-Fi can trip it on a first try). Nothing is saved and no logout is sent. JSON 403s with a code, all other
  statuses, and refresh, logout, delete and upload keep their meaning. Cost: any other CDN rule returning a non-JSON
  403 on these two routes shows the same message. The website shows the same text (ET-83's `too_many_attempts`).
  (Amended 2027-01-01, ET-99.) The backend's CloudFront limit is now 600 requests per network address per 5 minutes,
  counting every request (bus 4905). A 403 with no JSON `error` code on any call is treated as a 429 without
  `Retry-After`: `AuthApi` returns `ApiResult.RateLimited(null, network = true)` (`SignInLimited` is folded into
  `AccountOutcome.RateLimited(network = true)`); refresh stays signed in, logout stays queued, uploads and days done
  back off and retry. The website treats it as unavailable, never signed out. The owner approved the new text on
  2027-01-01 for every such case: "Too many requests from this network. Wait a few minutes, then try again."
  A 403 with a code keeps its meaning everywhere; a 429 still shows "Too many tries...". "No code" is one rule in
  the app and the site: the body is not a JSON object, or its `error` is missing, null, not a string or blank; so
  `{"error":""}` is the limit and `{"error":"Forbidden"}` is a code (docs/backend-api.md section 6).

- **D54 (2026-12-28) The website's API client: bounds and failure rules (ET-83).** Code in `web/src/api/`.
  - A result's or progress's timestamp is accepted only from 2000-01-01 to 2100-01-01 UTC (the contract leaves the
    bound to the server); this also keeps the stats' week filling bounded.
  - Retry-After on a 503 is read as whole seconds and clamped to 1-120 s; absent, a date or garbage gives 5 s.
  - A malformed page envelope fails the whole read as `bad_response`; the client never returns partial data from a
    broken page. A single invalid result in a good page is dropped and counted.
  - Caps: 500 results per page (more is an error), 5,000 results in total (reading stops, `truncated` set),
    `ceil(5000/size)+1` pages, and 8 MiB per body.
  - A 403 with no JSON `error` code reads as `too_many_attempts` (D53's per-address limit, on any call since ET-99);
    another 403 code is `generic`.
  - Nothing is kept in browser storage; a test checks the source and a fresh build.
  - Why: the site must stay responsive and honest against a wrong or hostile reply, and never show partly trusted
    data as complete.

- **D55 (2026-12-28) Website Progress view rules (ET-88).** Builds on D48 (streak) and D51 (names).
  - Tiles count training only; after-run sessions show as one line, "Also N after-run sessions this week", hidden at 0.
  - The last session is named from its day (per-item group id `day{index}.item{n}`); its duration is wall time
    (finished minus started), while the tiles use active seconds.
  - With no names (a generic-label build) the view shows "N days done" and no map, from the most recently updated
    progress entry; with names, only the matching programme's days count.
  - Dates use the browser's locale, with the year only when it is not this year.
  - The e2e preview page with invented fixtures is built only in the e2e mode; a build test checks it is absent from
    `dist/`. The site must not be deployed until the view is wired to real data (ET-88 part 2; wired in D59, but still not deployable until the backend endpoints exist).

- **D56 (2026-12-28) Website sign-in (ET-87).** The site signs in through `web/src/auth/session.ts`, not ET-83's
  `ApiClient`, which lacks the nonce `expiresIn`, 429 Retry-After, a separate offline outcome and DELETE-401-as-signed-out
  handling. A fresh nonce for each attempt, renewed 60 s before expiry (capped at 600 s); Retry-After honoured (default
  5 s, at most 30 s, one automatic retry); a 403 with no error code shows the network-limit text (D53). The Google ID
  token goes from the callback to one POST and is never stored. Owner decisions 2026-12-28: the sign-in page wording
  is approved as written, and Google's script loads when the sign-in page opens (Google's normal button), accepting
  that Google learns the page was opened. Merging the two clients is a follow-up.

- **D57 (2026-12-28) Website History view rules (ET-89).** Builds on D54 (caps) and D55 (names, preview page).
  - The view is pure; data and Load more come from the wiring task, which must load with no activity filter (the cap
    note says "training and after-run together").
  - Sessions are grouped by local date in the given time zone, newest first; Training and After-run have separate tabs.
  - The cap note "Showing your latest 5,000 sessions…" shows only at the cap; a read that stopped early says "Some older
    sessions couldn't be loaded." Load more is hidden when reading stopped.
  - Row buttons carry an accessible name equal to their visible text, so screen readers don't read stray separators.

- **D58 (2027-01-01) Website Stats view rules (ET-90).** Builds on D48 (streak) and D55 (training vs after-run).
  - The weekly charts show the last 12 ISO weeks (Monday start) in the viewer's time zone; an empty week shows as zero.
  - The streak is weeks in a row trained (the tile reads "Weeks in a row", D59) and counts training only; after-run sessions never count towards training.
  - An exercise's trend uses reps if any of its sessions has reps, otherwise work time.
  - Unnamed exercises are numbered "Exercise N" among the unnamed ones, in id order, the same in Stats and the detail view.
  - The detail chart spaces points evenly by order, not by time, and says so on the page.
  - Chart text is HTML in rem around hand-written SVG (no SVG text), so it follows text zoom under the strict CSP.
  - Every chart has a data table: visually hidden for the bar charts, visible in the detail view.
  - `#/exercise/<id>` is wired into `App.tsx` under the Stats tab (D59).

- **D59 (2027-01-01) Website reads wiring (ET-88/89/90 part 2).** Builds on D54 (client bounds), D55, D57 and D58.
  - `readResults` is a bounded exception to D54's all-or-nothing rule: if a page after the first fails or is malformed,
    it returns the whole pages already read, an error and a resume point; the bad page's data is never used. A failed
    first page is still an error. `listResults` keeps the all-or-nothing rule.
  - Resuming keeps the activity filter and page size; the 5,000-result cap, the page cap, and the seen result ids and
    cursors count across resumed calls.
  - The UI never shows partial data as complete: Progress, Stats and the exercise page say under their heading that
    totals may be too low, and link to History when a later page failed. Precedence: failed later page, cap, stopped
    early, dropped rows. Load more shows only after a failed later page and resumes from it (amends D57).
  - A 401 on any read returns to sign-in ("You've been signed out. Sign in again to see your results.") and turns off
    Google auto-select. Sign out drops all in-memory data before the server replies; a generation counter ignores late
    reads; a failed sign-out keeps the data hidden and asks the user to press Sign out again.
  - Results and days done live in the open page's memory only; nothing goes to browser storage.
  - The tab title on `#/exercise/<id>` is "<exercise> · Elastic Trainer", with the Stats tab current. Owner decision
    2027-01-01 (given directly in the Android session): keep the exercise name, accepting that the browser may keep it in
    history and synced tabs. Focus moves to the view's h2 on hash navigation unless the user has moved it.
  - The tile "Weeks in a row trained" is now "Weeks in a row".
  - Still not deployable: the backend's 5a/5b endpoints are not live; only the e2e mock serves them.

  - Days done turned on (ET-80, 2027-01-01): `UploadFeatures.SEND_DAYS_DONE` is true, with backend contract 5a live.
    Agreeing to the one-time notice now triggers the backfill in `UploadCoordinator.answerDaysDone` (the old
    `AppContainer.daysDoneAgreed` had no callers and is removed). This supersedes D46's "until then SEND_DAYS_DONE is
    false" and "help text still needs approval" lines.
  - Owner-approved 2027-01-01 (given directly in the Android session): the new `account_help_server`,
    `account_delete_body` (now names days done, superseding the ET-95 note that it does not) and `settings_clear_body`
    texts, and the README Privacy updates. ET-78 answer (5) is carried by the README; the approved in-app help text
    `upload_help_days_done` stays as it is (owner's choice). The notice dialogs and the Delete all progress dialog show
    a scroll cue (a divider while there is more text).

- **D60 (2027-01-02) Owner-approved website wording for ET-100.** Given directly in the Android session.
  - A plain 429 on loading results shows "Too many requests from this network. Wait a few minutes, then try again."
    instead of "Couldn't load your results."
  - The blocked Load more message ends "...then try again. Then press Load more."
