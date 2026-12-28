import { describe, expect, it } from "vitest";
import type { Activity, ExerciseResult, UploadedResult } from "../src/api/types";
import {
  activityOf,
  completionCounts,
  daysDoneOf,
  exerciseSeries,
  isoWeekOf,
  localDateOf,
  skipCounts,
  splitByActivity,
  streaks,
  weeklyTotals,
} from "../src/stats";

const UTC = "UTC";
const utc = (y: number, m: number, d: number, h = 12, mi = 0) => Date.UTC(y, m - 1, d, h, mi);

function ex(id: string, o: Partial<ExerciseResult> = {}): ExerciseResult {
  return { exerciseId: id, setsCompleted: 3, repsCompleted: 30, workSeconds: 60, skipped: false, ...o };
}

function res(id: string, start: number, o: Partial<UploadedResult> = {}): UploadedResult {
  return {
    resultId: id,
    sessionId: `s-${id}`,
    programmeId: "p-demo",
    startedAtEpochMs: start,
    finishedAtEpochMs: start + 600_000,
    activeSeconds: 600,
    completed: true,
    exercises: [ex("e1")],
    ...o,
  };
}

const weekKey = (ms: number, tz: string) => isoWeekOf(ms, tz).key;

describe("DST and zone boundaries", () => {
  it("America/New_York spring forward 2026-03-08: Sunday 23:30 is W10, Monday 00:30 is W11", () => {
    const tz = "America/New_York";
    const sat = utc(2026, 3, 8, 4, 30); // Sat 23:30 EST
    const sun = utc(2026, 3, 9, 3, 30); // Sun 23:30 EDT (UTC already Monday)
    const mon = utc(2026, 3, 9, 4, 30); // Mon 00:30 EDT
    expect(weekKey(sat, tz)).toBe("2026-W10");
    expect(weekKey(sun, tz)).toBe("2026-W10");
    expect(weekKey(mon, tz)).toBe("2026-W11");
    expect(weekKey(sun, UTC)).toBe("2026-W11");
    const t = weeklyTotals([res("r1", sun), res("r2", mon)], { timeZone: tz, activity: "training" });
    expect(t.map((w) => [w.weekKey, w.sessions])).toEqual([["2026-W10", 1], ["2026-W11", 1]]);
    expect(t[0].monday).toBe("2026-03-02");
  });

  it("Europe/London March 2026: Sunday 23:30 BST is W13, Monday 00:30 BST is W14 (UTC date still Sunday)", () => {
    const tz = "Europe/London";
    const sun = utc(2026, 3, 29, 22, 30);
    const mon = utc(2026, 3, 29, 23, 30);
    expect(weekKey(sun, tz)).toBe("2026-W13");
    expect(weekKey(mon, tz)).toBe("2026-W14");
    expect(weekKey(mon, UTC)).toBe("2026-W13");
    expect(localDateOf(mon, tz)).toEqual({ year: 2026, month: 3, day: 30 });
  });

  it("Europe/London October 2026: Sunday 23:30 GMT is W43, Monday 00:30 GMT is W44", () => {
    const tz = "Europe/London";
    expect(weekKey(utc(2026, 10, 25, 23, 30), tz)).toBe("2026-W43");
    expect(weekKey(utc(2026, 10, 26, 0, 30), tz)).toBe("2026-W44");
    // Last BST Saturday evening: 23:30 BST on Oct 24 is still W43.
    expect(weekKey(utc(2026, 10, 24, 22, 30), tz)).toBe("2026-W43");
  });

  it("Europe/London BST: Mon 2026-10-19 00:30 BST (Sun 23:30 UTC) is W43 locally, W42 in UTC", () => {
    const t = utc(2026, 10, 18, 23, 30);
    expect(weekKey(t, "Europe/London")).toBe("2026-W43");
    expect(weekKey(t, UTC)).toBe("2026-W42");
  });

  it("America/New_York fall back 2026-11-01: Sun 23:30 EST (Mon 04:30 UTC) is W44 locally, W45 in UTC", () => {
    const t = utc(2026, 11, 2, 4, 30);
    expect(weekKey(t, "America/New_York")).toBe("2026-W44");
    expect(weekKey(t, UTC)).toBe("2026-W45");
  });

  it("Pacific/Auckland: UTC Sunday 11:30 is local Monday and a new ISO year", () => {
    const tz = "Pacific/Auckland";
    const t = utc(2027, 1, 3, 11, 30); // Mon 2027-01-04 00:30 NZDT
    expect(localDateOf(t, tz)).toEqual({ year: 2027, month: 1, day: 4 });
    expect(weekKey(t, tz)).toBe("2027-W01");
    expect(weekKey(t, UTC)).toBe("2026-W53");
  });

  it("America/Los_Angeles: UTC Monday 04:00 is local Sunday of the previous week", () => {
    const tz = "America/Los_Angeles";
    const t = utc(2026, 12, 28, 4, 0); // Sun 2026-12-27 20:00 PST
    expect(localDateOf(t, tz)).toEqual({ year: 2026, month: 12, day: 27 });
    expect(weekKey(t, tz)).toBe("2026-W52");
    expect(weekKey(t, UTC)).toBe("2026-W53");
  });

  it("an unknown zone throws RangeError", () => {
    expect(() => localDateOf(0, "Not/AZone")).toThrow(RangeError);
  });
});

describe("year boundary", () => {
  it.each([
    [utc(2026, 12, 28), "2026-W53"],
    [utc(2027, 1, 3), "2026-W53"],
    [utc(2027, 1, 4), "2027-W01"],
    [utc(2021, 1, 1), "2020-W53"],
    [utc(2024, 12, 30), "2025-W01"],
  ])("ISO week of %s", (ms, key) => {
    expect(weekKey(ms, UTC)).toBe(key);
  });

  it("streak across W52 -> W53 -> W01 is 3", () => {
    const rs = [res("r1", utc(2026, 12, 23)), res("r2", utc(2026, 12, 30)), res("r3", utc(2027, 1, 5))];
    expect(rs.map((r) => weekKey(r.startedAtEpochMs, UTC))).toEqual(["2026-W52", "2026-W53", "2027-W01"]);
    expect(streaks(rs, { timeZone: UTC, now: utc(2027, 1, 6) })).toEqual({ current: 3, longest: 3 });
  });

  it("weeklyTotals fillGaps across the year end", () => {
    const rs = [res("r1", utc(2026, 12, 23)), res("r2", utc(2027, 1, 12))];
    const t = weeklyTotals(rs, { timeZone: UTC, activity: "training", fillGaps: true });
    expect(t.map((w) => w.weekKey)).toEqual(["2026-W52", "2026-W53", "2027-W01", "2027-W02"]);
    expect(t.map((w) => w.sessions)).toEqual([1, 0, 0, 1]);
    expect(t[1].monday).toBe("2026-12-28");
    expect(t[2].monday).toBe("2027-01-04");
  });

  it("fillGaps extends to the week of now when it is later", () => {
    const t = weeklyTotals([res("r1", utc(2026, 12, 23))], {
      timeZone: UTC,
      activity: "training",
      fillGaps: true,
      now: utc(2027, 1, 5),
    });
    expect(t.map((w) => w.weekKey)).toEqual(["2026-W52", "2026-W53", "2027-W01"]);
  });

  it("without fillGaps, empty weeks are omitted", () => {
    const rs = [res("r1", utc(2026, 12, 23)), res("r2", utc(2027, 1, 12))];
    expect(weeklyTotals(rs, { timeZone: UTC, activity: "training" })).toHaveLength(2);
  });
});

describe("empty account", () => {
  it("every function returns empty or zero", () => {
    expect(weeklyTotals([], { timeZone: UTC, activity: "training", fillGaps: true, now: utc(2026, 5, 1) })).toEqual([]);
    expect(streaks([], { timeZone: UTC, now: utc(2026, 5, 1) })).toEqual({ current: 0, longest: 0 });
    expect(exerciseSeries([], "training")).toEqual([]);
    expect(skipCounts([], "post_run")).toEqual([]);
    expect(completionCounts([], "training")).toEqual({ completed: 0, endedEarly: 0, total: 0 });
    expect(splitByActivity([])).toEqual({ training: [], postRun: [] });
    expect(daysDoneOf([], 0)).toEqual({ done: 0, total: 0 });
    expect(daysDoneOf([], 28)).toEqual({ done: 0, total: 28 });
  });
});

describe("5,000 results", () => {
  it("all functions finish quickly with correct totals", () => {
    const N = 5000;
    const start = utc(2025, 1, 6, 8, 0); // a Monday
    const rs: UploadedResult[] = [];
    for (let i = 0; i < N; i++) {
      // 25 results per week for 200 consecutive weeks; every 5th is after-run, every 7th ended early.
      const week = Math.floor(i / 25);
      const t = start + week * 7 * 86_400_000 + (i % 25) * 3_600_000;
      rs.push(
        res(`r${i}`, t, {
          activity: i % 5 === 0 ? "post_run" : undefined,
          completed: i % 7 !== 0,
          activeSeconds: 60,
          exercises: [ex("e1"), ex("e2", { skipped: i % 2 === 0 })],
        }),
      );
    }
    const now = start + 199 * 7 * 86_400_000 + 3_600_000;
    const t0 = performance.now();
    const totals = weeklyTotals(rs, { timeZone: "America/New_York", activity: "training", fillGaps: true, now });
    const st = streaks(rs, { timeZone: "America/New_York", now });
    const series = exerciseSeries(rs, "training");
    const skips = skipCounts(rs, "training");
    const cc = completionCounts(rs, "training");
    const split = splitByActivity(rs);
    const ms = performance.now() - t0;

    expect(ms).toBeLessThan(2000);
    expect(split.postRun).toHaveLength(1000);
    expect(split.training).toHaveLength(4000);
    expect(totals.reduce((a, w) => a + w.sessions, 0)).toBe(4000);
    expect(totals.reduce((a, w) => a + w.activeSeconds, 0)).toBe(4000 * 60);
    // Every one of the 200 weeks has 20 training results, and now is in the last week.
    expect(st).toEqual({ current: 200, longest: 200 });
    expect(totals).toHaveLength(200);
    expect(series.map((s) => s.exerciseId)).toEqual(["e1", "e2"]);
    expect(series[0].points).toHaveLength(4000);
    const e2 = skips.find((s) => s.exerciseId === "e2")!;
    expect(e2.total).toBe(4000);
    expect(cc.total).toBe(4000);
    // Multiples of 7 below 5000: 715; of those, multiples of 35 (post_run): 143.
    expect(cc.endedEarly).toBe(572);
    expect(cc.completed).toBe(4000 - 572);
    // e2 skipped when i is even and training: 2500 evens minus 500 multiples of 10.
    expect(e2.skipped).toBe(2000);
    const post = completionCounts(rs, "post_run");
    expect(post.total).toBe(1000);
  });
});

describe("duplicate sessionId with distinct resultId", () => {
  const t = utc(2026, 5, 4);
  const a = res("r1", t, { sessionId: "s-dup", exercises: [ex("e1", { skipped: true })] });
  const b = res("r2", t + 1000, { sessionId: "s-dup", completed: false, exercises: [ex("e1")] });
  it("weeklyTotals counts both", () => {
    const w = weeklyTotals([a, b], { timeZone: UTC, activity: "training" });
    expect(w).toHaveLength(1);
    expect(w[0].sessions).toBe(2);
    expect(w[0].activeSeconds).toBe(1200);
    expect(w[0].activeMinutes).toBe(20);
  });
  it("exerciseSeries drops the skipped entry; skipCounts and completionCounts count both", () => {
    expect(exerciseSeries([a, b], "training")[0].points.map((p) => p.resultId)).toEqual(["r2"]);
    expect(skipCounts([a, b], "training")).toEqual([{ exerciseId: "e1", skipped: 1, total: 2 }]);
    expect(completionCounts([a, b], "training")).toEqual({ completed: 1, endedEarly: 1, total: 2 });
  });
  it("exerciseSeries keeps two non-skipped entries with the same sessionId", () => {
    const c = res("r3", t + 2000, { sessionId: "s-dup" });
    expect(exerciseSeries([b, c], "training")[0].points).toHaveLength(2);
  });
});

describe("activity separation", () => {
  const t = utc(2026, 5, 4);
  const train = res("r1", t, { activity: "training", exercises: [ex("e1")] });
  const missing = res("r2", t + 1000, { exercises: [ex("e1", { skipped: true })] });
  const post = res("r3", t + 2000, { activity: "post_run", completed: false, exercises: [ex("e9")] });
  const all = [train, missing, post];

  it("activityOf: missing is training", () => {
    expect(activityOf(missing)).toBe("training");
    expect(activityOf(post)).toBe("post_run");
  });
  it("splitByActivity", () => {
    const s = splitByActivity(all);
    expect(s.training.map((r) => r.resultId)).toEqual(["r1", "r2"]);
    expect(s.postRun.map((r) => r.resultId)).toEqual(["r3"]);
  });
  it.each<[Activity, number]>([["training", 2], ["post_run", 1]])("weeklyTotals %s", (a, n) => {
    expect(weeklyTotals(all, { timeZone: UTC, activity: a })[0].sessions).toBe(n);
  });
  it("exerciseSeries", () => {
    expect(exerciseSeries(all, "training").map((s) => s.exerciseId)).toEqual(["e1"]);
    expect(exerciseSeries(all, "post_run").map((s) => s.exerciseId)).toEqual(["e9"]);
  });
  it("skipCounts", () => {
    expect(skipCounts(all, "training")).toEqual([{ exerciseId: "e1", skipped: 1, total: 2 }]);
    expect(skipCounts(all, "post_run")).toEqual([{ exerciseId: "e9", skipped: 0, total: 1 }]);
  });
  it("completionCounts", () => {
    expect(completionCounts(all, "training")).toEqual({ completed: 2, endedEarly: 0, total: 2 });
    expect(completionCounts(all, "post_run")).toEqual({ completed: 0, endedEarly: 1, total: 1 });
  });
  it("post_run does not affect the default (training) streak", () => {
    const only = [res("r1", utc(2026, 5, 4), { activity: "post_run" }), res("r2", utc(2026, 5, 11), { activity: "post_run" })];
    const now = utc(2026, 5, 12);
    expect(streaks(only, { timeZone: UTC, now })).toEqual({ current: 0, longest: 0 });
    expect(streaks(only, { timeZone: UTC, now, activity: "post_run" })).toEqual({ current: 2, longest: 2 });
    const mixed = [res("r1", utc(2026, 5, 4)), ...only];
    expect(streaks(mixed, { timeZone: UTC, now })).toEqual({ current: 1, longest: 1 });
  });
});

describe("streaks", () => {
  const now = utc(2026, 5, 13); // Wednesday, 2026-W20
  it("an empty current week keeps the streak alive from last week", () => {
    const rs = [res("r1", utc(2026, 4, 28)), res("r2", utc(2026, 5, 5))]; // W18, W19
    expect(streaks(rs, { timeZone: UTC, now })).toEqual({ current: 2, longest: 2 });
  });
  it("a trained current week extends it", () => {
    const rs = [res("r1", utc(2026, 5, 5)), res("r2", utc(2026, 5, 12))];
    expect(streaks(rs, { timeZone: UTC, now })).toEqual({ current: 2, longest: 2 });
  });
  it("a gap of one full week breaks the current streak", () => {
    const rs = [res("r1", utc(2026, 4, 28)), res("r2", utc(2026, 5, 1))]; // W18 only; W19 empty; now W20
    expect(streaks(rs, { timeZone: UTC, now })).toEqual({ current: 0, longest: 1 });
  });
  it("longest vs current", () => {
    const rs = [
      res("a", utc(2026, 3, 2)), res("b", utc(2026, 3, 9)), res("c", utc(2026, 3, 16)), res("d", utc(2026, 3, 23)), // 4 in a row
      res("e", utc(2026, 5, 5)), // W19
    ];
    expect(streaks(rs, { timeZone: UTC, now })).toEqual({ current: 1, longest: 4 });
  });
  it("several sessions in one week count as one week", () => {
    const rs = [res("a", utc(2026, 5, 11)), res("b", utc(2026, 5, 12)), res("c", utc(2026, 5, 13))];
    expect(streaks(rs, { timeZone: UTC, now })).toEqual({ current: 1, longest: 1 });
  });
  it("an ended-early session still counts (D45)", () => {
    expect(streaks([res("a", utc(2026, 5, 12), { completed: false })], { timeZone: UTC, now })).toEqual({ current: 1, longest: 1 });
  });
  it("a future week counts only towards longest", () => {
    const rs = [res("a", utc(2026, 6, 2)), res("b", utc(2026, 6, 9)), res("c", utc(2026, 6, 16))]; // W23..W25, now W20
    expect(streaks(rs, { timeZone: UTC, now })).toEqual({ current: 0, longest: 3 });
  });
  it("a future week does not extend a run that reaches the current week", () => {
    const rs = [res("a", utc(2026, 5, 12)), res("b", utc(2026, 5, 19))]; // W20 and W21 (future)
    expect(streaks(rs, { timeZone: UTC, now })).toEqual({ current: 1, longest: 2 });
  });
  it("the week is local to the zone", () => {
    // Sun 23:30 New York is W10 but UTC Monday W11; now is Mon 12:00 New York (W11).
    const sun = utc(2026, 3, 9, 3, 30);
    const nowNy = utc(2026, 3, 9, 16, 0);
    expect(streaks([res("a", sun)], { timeZone: "America/New_York", now: nowNy })).toEqual({ current: 1, longest: 1 });
    expect(streaks([res("a", sun)], { timeZone: UTC, now: nowNy })).toEqual({ current: 1, longest: 1 });
    expect(streaks([res("a", sun), res("b", utc(2026, 3, 9, 14, 0))], { timeZone: "America/New_York", now: nowNy })).toEqual({ current: 2, longest: 2 });
    expect(streaks([res("a", sun), res("b", utc(2026, 3, 9, 14, 0))], { timeZone: UTC, now: nowNy })).toEqual({ current: 1, longest: 1 });
  });
});

describe("daysDoneOf", () => {
  it("counts distinct in-range integer days", () => {
    expect(daysDoneOf([0, 1, 2], 28)).toEqual({ done: 3, total: 28 });
    expect(daysDoneOf([27, 0], 28)).toEqual({ done: 2, total: 28 });
  });
  it("ignores duplicates", () => {
    expect(daysDoneOf([1, 1, 1, 2, 2], 28)).toEqual({ done: 2, total: 28 });
  });
  it("ignores out-of-range days (>= total)", () => {
    expect(daysDoneOf([28, 29, 100, 27], 28)).toEqual({ done: 1, total: 28 });
  });
  it("ignores negative days", () => {
    expect(daysDoneOf([-1, -100, 0], 28)).toEqual({ done: 1, total: 28 });
  });
  it("ignores non-integers, NaN and Infinity", () => {
    expect(daysDoneOf([1.5, NaN, Infinity, -Infinity, 2], 28)).toEqual({ done: 1, total: 28 });
  });
  it("total 0 gives 0 of 0, and bad totals are treated as 0", () => {
    expect(daysDoneOf([0, 1, 2], 0)).toEqual({ done: 0, total: 0 });
    expect(daysDoneOf([0], -5)).toEqual({ done: 0, total: 0 });
    expect(daysDoneOf([0], 2.5)).toEqual({ done: 0, total: 0 });
    expect(daysDoneOf([0], NaN)).toEqual({ done: 0, total: 0 });
  });
});
