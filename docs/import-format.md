# Programme import format

Settings → **Load a plan from a file** accepts one JSON file. Import a programme as one JSON file (`ProgrammeBundle`, `schemaVersion` 1): an exercise list plus a
programme whose sessions reference those exercises by id. Importing replaces the current programme,
resets the start date to today and the event date to today + weeks × 7, and keeps your results and
the timing overrides of exercises that still exist. An invalid file changes nothing.

## Minimal example

```json
{
  "schemaVersion": 1,
  "exercises": [
    { "id": "squat", "name": "Bodyweight squat",
      "howTo": "Sit your hips back and down, then stand up tall.",
      "cues": ["Chest up", "Knees over toes"] },
    { "id": "plank", "name": "Plank", "howTo": "Hold a straight line on forearms and toes.",
      "kind": "HOLD", "defaultHoldSeconds": 30 }
  ],
  "programme": {
    "id": "my-plan", "name": "My plan", "event": "Ski trip", "weeks": 2,
    "sessions": [
      { "id": "w1d1", "week": 1, "day": 1, "title": "Legs",
        "items": [ { "exerciseId": "squat", "sets": 3, "reps": 12 },
                   { "exerciseId": "plank", "holdSeconds": 40 } ] }
    ]
  }
}
```

## Fields

Exercise: `id`, `name`, `howTo` (required); `cues` (list), `kind` (`REPS` default or `HOLD`),
`muscleGroup`, `perSide` (false), `defaultSets` (3), `defaultReps` (10), `defaultHoldSeconds` (30),
`defaultRepSeconds` (3.0), `defaultRestSeconds` (45).

Programme: `id`, `name`, `event`, `weeks`, `sessions` (required); `description`.
Session: `id`, `week`, `day`, `title`, `items` (required); `focus`.
Item: `exerciseId` (required); optional `sets`, `reps`, `holdSeconds`, `restSeconds`, which override the
exercise defaults. Unknown fields are ignored (JSON nested deeper than 32 levels is rejected as invalid).
Numbers that overflow (`1e400`, an Int above 2^31-1) are rejected.

## Limits

| Rule | Limit |
|---|---|
| File size | 1,000,000 characters |
| `schemaVersion` | must be 1 |
| Exercises / sessions | ≤ 500 / ≤ 1000 |
| Items per session | ≤ 50 |
| Exercise, session and programme ids | `^[A-Za-z0-9_-]{1,64}$` (ids are uploaded, so no free text); exercise and session ids unique; every item must reference an exercise |
| Items per session | at least 1 (empty sessions are rejected) |
| Any string | ≤ 2000 characters |
| `weeks` | 1–52; each session's `week` within 1..weeks; `day` 1–7; session ids unique |
| sets / reps / hold seconds | 1–20 / 1–200 / 1–600 |
| rep seconds / rest seconds | 0.5–30 / 0–600 |

The ranges apply to both exercise defaults and item overrides. At most 20 errors are reported, e.g.
`Session w2d1 uses unknown exercise 'burpee'`.

## Checked examples

[examples/small-plan.json](examples/small-plan.json) is the minimal example above, and
[examples/quick-test.json](examples/quick-test.json) is a two-minute plan for trying the app. Both were
run through `BundleValidator.validate` by a throwaway JVM test (not committed) and returned no errors.
To check your own file the same way, call `BundleValidator.validate(file.readText())` in a unit test: it
returns the bundle, or the list of errors the app would show.
