// Invented History-view data for the e2e preview page and unit tests. Generic names only, never the programme's.
import type { UploadedResult } from "../src/api/types";
import type { Names } from "../src/names";
import type { HistoryProps } from "../src/views/History";
import { FIXTURE_NOW, FIXTURE_TIME_ZONE } from "./progress-fixtures";

export { FIXTURE_NOW, FIXTURE_TIME_ZONE };
const MIN = 60_000;
const TRAINING = "p-demo";
const AFTER_RUN = "post-run-v1";

export const HISTORY_NAMES: Names = {
  schema: 1,
  source: "fallback",
  programme: {
    programmeId: TRAINING,
    days: Array.from({ length: 28 }, (_, index) => ({ index, week: Math.floor(index / 7), title: `Day ${index + 1}`, rest: false, exerciseIds: [`ex-a`, `ex-b`] })),
    items: [{ exerciseId: "ex-a", name: "Sample squat" }, { exerciseId: "ex-b", name: "Sample bridge" }],
  },
  afterRun: {
    programmeId: AFTER_RUN,
    sessions: [{ sessionId: "full", title: "Sample cool-down" }],
    items: [{ exerciseId: "ar-1", name: "Sample stretch" }],
  },
};

/** Wed 23 Dec 2026 12:00 London is FIXTURE_NOW; `daysAgo` at `hourUtc`:`min` UTC (London is UTC+0 in winter). */
const at = (daysAgo: number, hourUtc: number, min = 0) => {
  const d = new Date(FIXTURE_NOW);
  return Date.UTC(d.getUTCFullYear(), d.getUTCMonth(), d.getUTCDate() - daysAgo, hourUtc, min);
};

let seq = 0;
function training(start: number, minutes: number, day: number, extra: Partial<UploadedResult> = {}): UploadedResult {
  return {
    resultId: `h-fixture-${++seq}`, sessionId: `day${day}.item0`, programmeId: TRAINING, startedAtEpochMs: start,
    finishedAtEpochMs: start + minutes * MIN, activeSeconds: minutes * 50, completed: true, activity: "training",
    exercises: [
      { exerciseId: "ex-a", setsCompleted: 3, repsCompleted: 30, workSeconds: 125, skipped: false },
      { exerciseId: "ex-b", setsCompleted: 0, repsCompleted: 0, workSeconds: 0, skipped: true },
      { exerciseId: "ex-unknown", setsCompleted: 1, repsCompleted: 1, workSeconds: 45, skipped: false },
    ],
    ...extra,
  };
}
const afterRun = (start: number, minutes: number, extra: Partial<UploadedResult> = {}): UploadedResult =>
  training(start, minutes, 0, {
    sessionId: "full", programmeId: AFTER_RUN, activity: "post_run",
    exercises: [{ exerciseId: "ar-1", setsCompleted: 2, repsCompleted: 10, workSeconds: 60, skipped: false }], ...extra,
  });

const mixed: UploadedResult[] = [
  training(at(0, 8, 10), 24, 3),
  training(at(1, 17, 45), 18, 2, { completed: false }),
  training(at(1, 7, 30), 30, 1),
  afterRun(at(1, 18, 30), 12),
  training(at(9, 7, 30), 22, 0),
  training(Date.UTC(2025, 11, 30, 9, 0), 20, 0),
  afterRun(at(5, 6, 15), 15),
];

type Fixture = Omit<HistoryProps, "now" | "timeZone">;
export const HISTORY_FIXTURES: Record<string, Fixture> = {
  empty: { results: [], names: HISTORY_NAMES },
  mixed: { results: mixed, names: HISTORY_NAMES },
  "no-names": { results: mixed, names: null },
  more: { results: mixed, names: HISTORY_NAMES, hasMore: true },
  truncated: { results: mixed, names: HISTORY_NAMES, hasMore: true, truncated: true },
  "no-training": { results: mixed.filter((r) => r.activity === "post_run"), names: HISTORY_NAMES },
  "more-empty": { results: mixed.filter((r) => r.activity === "post_run"), names: HISTORY_NAMES, hasMore: true },
};
