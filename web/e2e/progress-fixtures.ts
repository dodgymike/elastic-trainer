// Invented Progress-view data for the e2e preview page (e2e/preview.html). Generic names only, never the programme's.
import type { ProgrammeProgress, UploadedResult } from "../src/api/types";
import type { Names } from "../src/names";
import type { ProgressProps } from "../src/views/Progress";

export const FIXTURE_TIME_ZONE = "Europe/London";
/** Wednesday 23 December 2026, 12:00 in London (ISO week 2026-W52 starts Monday 21 December). */
export const FIXTURE_NOW = Date.UTC(2026, 11, 23, 12, 0);
const DAY = 86_400_000;
const PROGRAMME = "p-demo";

function demoNames(weeks: number): Names {
  const days = Array.from({ length: weeks * 7 }, (_, index) => ({
    index, week: Math.floor(index / 7), title: `Day ${index + 1}`, rest: index % 7 === 6, exerciseIds: [`ex-${index}`],
  }));
  return {
    schema: 1,
    source: "fallback",
    programme: { programmeId: PROGRAMME, days, items: [] },
    afterRun: { programmeId: "post-run-v1", sessions: [{ sessionId: "full", title: "After-run" }], items: [] },
  };
}

let seq = 0;
/** A session `daysAgo` days before FIXTURE_NOW at 07:30 UTC, lasting `minutes`. */
function session(daysAgo: number, day: number, minutes: number, extra: Partial<UploadedResult> = {}): UploadedResult {
  const start = FIXTURE_NOW - daysAgo * DAY - 4.5 * 3_600_000;
  return {
    resultId: `e2e-fixture-${++seq}`,
    sessionId: `day${day}.item0`,
    programmeId: PROGRAMME,
    startedAtEpochMs: start,
    finishedAtEpochMs: start + minutes * 60_000,
    activeSeconds: minutes * 50,
    completed: true,
    activity: "training",
    exercises: [{ exerciseId: `ex-${day}`, setsCompleted: 3, repsCompleted: 30, workSeconds: minutes * 40, skipped: false }],
    ...extra,
  };
}
const afterRun = (daysAgo: number): UploadedResult =>
  session(daysAgo, 0, 12, { sessionId: "full", programmeId: "post-run-v1", activity: "post_run" });
const progressOf = (daysDone: number[]): ProgrammeProgress[] => [{ programmeId: PROGRAMME, daysDone, updatedAtEpochMs: FIXTURE_NOW - DAY }];

// About two weeks in: five sessions over last week and this one (the latest ended early), plus one after-run.
const twoWeeks = [session(9, 0, 22), session(7, 1, 25), session(5, 2, 24), session(2, 3, 30), afterRun(1), session(1, 4, 18, { completed: false })];

// Six weeks of a longer (8-week) programme: Monday to Wednesday sessions each week, so the map shows weeks 5 and 6.
const sixWeeks = Array.from({ length: 6 * 3 }, (_, i) => {
  const week = Math.floor(i / 3);
  const day = week * 7 + (i % 3) * 2;
  return session(2 + (5 - week) * 7 - (i % 3), day, 20 + (i % 4) * 5);
});
const sixWeeksDone = sixWeeks.map((r) => Number(/^day(\d+)/.exec(r.sessionId)![1])).concat([6, 13, 20, 27, 34]);

type Fixture = Omit<ProgressProps, "now" | "timeZone">;
export const FIXTURES: Record<string, Fixture> = {
  empty: { results: [], progress: [], names: demoNames(4) },
  "two-weeks": { results: twoWeeks, progress: progressOf([0, 1, 2, 3, 4, 6]), names: demoNames(4) },
  "six-weeks": { results: [...sixWeeks, afterRun(3), afterRun(10)], progress: progressOf(sixWeeksDone), names: demoNames(8) },
  "no-names": { results: twoWeeks, progress: progressOf([0, 1, 2, 3, 4, 6]), names: null },
};
