# Elastic Trainer

An Android app for getting an ordinary person ready for one sport or event in a set number of
weeks. It ships with a **5-week snowboard-trip programme**, and you can import your own.

| Progress | Reps, counted out loud | Rest |
|---|---|---|
| ![progress](docs/screenshots/01-progress-top.png) | ![reps](docs/screenshots/05-session-reps-counting.png) | ![rest](docs/screenshots/07-session-rest.png) |

## What it does

**Progress view** (one screen): a countdown to your event (you can change the date), % complete,
sessions done, active minutes and reps, a big "Start next session" button, and your plan week by
week. Each session shows its estimated length and a done or next marker.

**Session view** runs one session exercise by exercise:
- **(a) What to do:** the exercise name, set *x* of *y*, how-to text and form cues. During rest
  it shows what's up next, including "Switch sides" for one-side exercises.
- **(b) Timing:** a big countdown for holds and rests, and a rep counter with a per-rep bar.
- **(c) Reps counted out loud** with Android Text-to-Speech, plus 3-2-1 countdowns and
  announcements ("Squats. Set 1 of 3. 12 reps."). It can be muted.
- **(d) Rep pace** stepper (seconds per rep) and **(e) rest** stepper. Both work live and are
  remembered per exercise. Your choice beats the programme's (D7).
- **Overall session time:** elapsed time and estimated time left, always on screen.
- Pause/resume, skip, back. It auto-pauses if you leave the app, and keeps the screen on.
  The result is saved when the session finishes.

## Programmes

The default programme is a 28-day plan generated at build time from a local design handover that is
not in git. A build without it falls back to the bundled 5-week programme, which can also be chosen
in the app (it includes jumping and hopping, so it shows a caution).

## Your own programme

Use ⋮ → **Import programme…** and pick a JSON file. See [docs/IMPORT_FORMAT.md](docs/IMPORT_FORMAT.md)
and the tiny example [docs/examples/quick-test.json](docs/examples/quick-test.json).

## Privacy and the future backend

Everything stays on the device. App data is excluded from cloud backup and device transfer.
When the results backend arrives (ET-20), only the fields in `ResultExport.UPLOAD_FIELDS` may
leave the device, and a test enforces that.

## Development

Build, test and emulator commands, architecture and the agent protocol are in [CLAUDE.md](CLAUDE.md).
Tasks live on the Spec Server; [SPEC.md](SPEC.md) is the mirror. Decisions are in [DECISIONS.md](DECISIONS.md).
