// Invented Stats-view data for the e2e preview page (?view=stats|exercise). Generic names only, never the programme's.
import type { ExerciseResult, UploadedResult } from "../src/api/types";
import type { Names } from "../src/names";
import { FIXTURE_NOW, FIXTURE_TIME_ZONE } from "./progress-fixtures";

export { FIXTURE_NOW, FIXTURE_TIME_ZONE };
const DAY = 86_400_000;
const PROGRAMME = "p-demo";
const AFTER = "post-run-v1";

export const statsNames: Names = {
  schema: 1,
  source: "fallback",
  programme: {
    programmeId: PROGRAMME,
    days: [],
    items: [
      { exerciseId: "ex-squat", name: "Squat" },
      { exerciseId: "ex-plank", name: "Plank hold" },
      { exerciseId: "ex-bridge", name: "Bridge" },
    ],
  },
  afterRun: { programmeId: AFTER, sessions: [{ sessionId: "full", title: "After-run" }], items: [{ exerciseId: "ex-calf", name: "Calf stretch" }] },
};

let seq = 0;
function result(daysAgo: number, minutes: number, exercises: ExerciseResult[], extra: Partial<UploadedResult> = {}): UploadedResult {
  const start = FIXTURE_NOW - daysAgo * DAY - 4.5 * 3_600_000;
  return {
    resultId: `stats-fixture-${++seq}`, sessionId: "day0.item0", programmeId: PROGRAMME,
    startedAtEpochMs: start, finishedAtEpochMs: start + minutes * 60_000, activeSeconds: minutes * 50,
    completed: true, activity: "training", exercises, ...extra,
  };
}
const ex = (exerciseId: string, sets: number, reps: number, work: number, skipped = false): ExerciseResult =>
  ({ exerciseId, setsCompleted: sets, repsCompleted: reps, workSeconds: work, skipped });
const after = (daysAgo: number, calfSeconds: number, skipped = false) =>
  result(daysAgo, 10, [ex("ex-calf", skipped ? 0 : 2, 0, calfSeconds, skipped)], { sessionId: "postrun.item0", programmeId: AFTER, activity: "post_run" });

// Training over about 9 weeks with a gap (nothing 3 to 4 weeks ago); a skipped squat; one exercise with no name; after-runs.
const training: UploadedResult[] = [
  result(60, 20, [ex("ex-squat", 3, 24, 300), ex("ex-plank", 3, 0, 90), ex("ex-0", 2, 20, 200)]),
  result(53, 22, [ex("ex-squat", 3, 27, 330), ex("ex-plank", 3, 0, 105), ex("ex-0", 2, 20, 220)]),
  result(46, 25, [ex("ex-squat", 3, 30, 360), ex("ex-plank", 3, 0, 120), ex("ex-bridge", 2, 16, 160)]),
  result(39, 25, [ex("ex-squat", 0, 0, 0, true), ex("ex-plank", 3, 0, 120), ex("ex-0", 2, 22, 230)]),
  result(18, 30, [ex("ex-squat", 3, 33, 390), ex("ex-plank", 3, 0, 135), ex("ex-bridge", 2, 18, 170)]),
  result(15, 28, [ex("ex-squat", 3, 36, 400), ex("ex-plank", 3, 0, 150), ex("ex-0", 2, 24, 250)]),
  result(8, 32, [ex("ex-squat", 4, 40, 450), ex("ex-plank", 3, 0, 150), ex("ex-bridge", 2, 20, 180)]),
  result(6, 30, [ex("ex-squat", 4, 44, 470), ex("ex-0", 2, 26, 260)]),
  result(1, 35, [ex("ex-squat", 4, 48, 500), ex("ex-plank", 3, 0, 165), ex("ex-bridge", 2, 22, 190), ex("ex-0", 2, 28, 270)], { completed: false }),
];
const afterRuns = [after(40, 40), after(20, 45), after(9, 50, true), after(3, 60)];

export interface StatsFixture { results: UploadedResult[]; names: Names | null }
export const STATS_FIXTURES: Record<string, StatsFixture> = {
  empty: { results: [], names: statsNames },
  full: { results: [...training, ...afterRuns], names: statsNames },
  "no-names": { results: [...training, ...afterRuns], names: null },
  "training-only": { results: training, names: statsNames },
  "after-run-only": { results: afterRuns, names: statsNames },
};
