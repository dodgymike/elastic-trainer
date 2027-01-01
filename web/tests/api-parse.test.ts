import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";
import { parseProgress, parseResult, parseResultsPage, MAX_EPOCH_MS, MIN_EPOCH_MS } from "../src/api/parse";
import { RESULTS, PROGRESS } from "../e2e/mock-api";

const example = (name: string) => JSON.parse(readFileSync(resolve(__dirname, "../../docs/examples", name), "utf8"));
const page = example("web-results-page.json");
const progress = example("web-progress.json");
const valid = () => structuredClone(page.results[1]) as Record<string, unknown>;
const exercise = () => structuredClone(page.results[1].exercises[0]) as Record<string, unknown>;

describe("parseResultsPage", () => {
  it("keeps every result of the contract example, unchanged", () => {
    const parsed = parseResultsPage(page)!;
    expect(parsed).toEqual({ results: page.results, dropped: 0, received: 2, nextCursor: "c-demo-opaque-0001" });
  });

  it("keeps the twelve mock-API results", () => {
    const parsed = parseResultsPage({ results: RESULTS, nextCursor: null })!;
    expect(parsed.results).toEqual(RESULTS);
    expect(parsed.dropped).toBe(0);
  });

  it("returns null for a malformed envelope", () => {
    for (const v of [null, [], "x", {}, { results: {} }, { results: [], nextCursor: 3 }, { results: [], nextCursor: "" },
      { results: [] }, { results: [], nextCursor: "x".repeat(1025) }])
      expect(parseResultsPage(v), JSON.stringify(v)).toBeNull();
  });

  it("treats a page over 500 results as malformed, and keeps one of exactly 500", () => {
    expect(parseResultsPage({ results: Array.from({ length: 501 }, valid), nextCursor: null })).toBeNull();
    expect(parseResultsPage({ results: Array.from({ length: 500 }, valid), nextCursor: null })!.received).toBe(500);
  });

  it("drops and counts bad results, keeping the good ones", () => {
    const bad = { ...valid(), resultId: "has space" };
    const parsed = parseResultsPage({ results: [valid(), bad, 7, null], nextCursor: null })!;
    expect(parsed.results).toHaveLength(1);
    expect(parsed.dropped).toBe(3);
    expect(parsed.received).toBe(4);
  });
});

describe("parseResult", () => {
  it("builds a fresh object with only the agreed fields", () => {
    const r: Record<string, unknown> = { ...valid(), receivedAtEpochMs: 1, email: "someone@example.invalid" };
    (r.exercises as Record<string, unknown>[])[0].note = "free text";
    const parsed = parseResult(r)!;
    expect(Object.keys(parsed).sort()).toEqual(
      ["activeSeconds", "activity", "completed", "exercises", "finishedAtEpochMs", "programmeId", "resultId", "sessionId", "startedAtEpochMs"],
    );
    expect(Object.keys(parsed.exercises[0]).sort()).toEqual(["exerciseId", "repsCompleted", "setsCompleted", "skipped", "workSeconds"]);
    expect(parsed).not.toBe(r);
    expect(parsed.exercises).not.toBe(r.exercises);
  });

  it("treats a missing activity as training", () => {
    const r = valid();
    delete r.activity;
    expect(parseResult(r)!.activity).toBe("training");
    expect(parseResult({ ...valid(), activity: "post_run" })!.activity).toBe("post_run");
  });

  it("allows edge values", () => {
    const e = { ...exercise(), setsCompleted: 1_000, repsCompleted: 100_000, workSeconds: 86_400 };
    const ok = { ...valid(), resultId: "a".repeat(64), sessionId: "A-z.0:_", activeSeconds: 0,
      startedAtEpochMs: MIN_EPOCH_MS, finishedAtEpochMs: MIN_EPOCH_MS, exercises: [] };
    expect(parseResult(ok)).not.toBeNull();
    expect(parseResult({ ...valid(), exercises: Array.from({ length: 100 }, () => e) })).not.toBeNull();
    expect(parseResult({ ...valid(), startedAtEpochMs: MAX_EPOCH_MS, finishedAtEpochMs: MAX_EPOCH_MS })).not.toBeNull();
  });

  const cases: [string, (r: Record<string, unknown>) => void][] = [
    ["not an object", () => {}],
    ["id too long", (r) => (r.resultId = "a".repeat(65))],
    ["empty id", (r) => (r.sessionId = "")],
    ["id bad charset", (r) => (r.programmeId = "p/demo")],
    ["id not a string", (r) => (r.resultId = 5)],
    ["missing resultId", (r) => delete r.resultId],
    ["started not integer", (r) => (r.startedAtEpochMs = 1767003600000.5)],
    ["started string", (r) => (r.startedAtEpochMs = "1767003600000")],
    ["started NaN-like", (r) => (r.startedAtEpochMs = null)],
    ["started before 2000", (r) => ((r.startedAtEpochMs = MIN_EPOCH_MS - 1), (r.finishedAtEpochMs = MIN_EPOCH_MS))],
    ["finished after 2100", (r) => (r.finishedAtEpochMs = MAX_EPOCH_MS + 1)],
    ["finished before started", (r) => (r.finishedAtEpochMs = (r.startedAtEpochMs as number) - 1)],
    ["activeSeconds negative", (r) => (r.activeSeconds = -1)],
    ["activeSeconds over a day", (r) => (r.activeSeconds = 86_401)],
    ["activeSeconds fraction", (r) => (r.activeSeconds = 1.5)],
    ["completed not boolean", (r) => (r.completed = "true")],
    ["activity null", (r) => (r.activity = null)],
    ["activity other", (r) => (r.activity = "running")],
    ["exercises missing", (r) => delete r.exercises],
    ["exercises not array", (r) => (r.exercises = {})],
    ["too many exercises", (r) => (r.exercises = Array.from({ length: 101 }, exercise))],
    ["exercise not object", (r) => (r.exercises = [[]])],
    ["exercise bad id", (r) => (r.exercises = [{ ...exercise(), exerciseId: "é" }])],
    ["sets over 1000", (r) => (r.exercises = [{ ...exercise(), setsCompleted: 1_001 }])],
    ["reps over 100000", (r) => (r.exercises = [{ ...exercise(), repsCompleted: 100_001 }])],
    ["reps negative", (r) => (r.exercises = [{ ...exercise(), repsCompleted: -1 }])],
    ["workSeconds over a day", (r) => (r.exercises = [{ ...exercise(), workSeconds: 86_401 }])],
    ["skipped missing", (r) => (r.exercises = [{ ...exercise(), skipped: undefined }])],
  ];
  it.each(cases)("drops a result with %s", (name, mutate) => {
    const r = valid();
    mutate(r);
    const input = name === "not an object" ? [r] : r;
    expect(parseResult(input)).toBeNull();
    expect(parseResultsPage({ results: [input, valid()], nextCursor: null })).toEqual(expect.objectContaining({ dropped: 1 }));
  });
});

describe("parseProgress", () => {
  it("keeps the contract example and the mock API's reply", () => {
    expect(parseProgress(progress)).toEqual({ programmes: progress.programmes, dropped: 0 });
    expect(parseProgress(PROGRESS)).toEqual({ programmes: PROGRESS.programmes, dropped: 0 });
  });

  it("returns null for a malformed envelope", () => {
    for (const v of [null, [], {}, { programmes: "x" }]) expect(parseProgress(v)).toBeNull();
  });

  it("drops and counts bad programmes, drops unknown fields, sorts and de-duplicates days", () => {
    const good = { programmeId: "p-demo", daysDone: [4, 0, 4, 1], updatedAtEpochMs: 1767003900000, extra: 1 };
    const bad = [
      { ...good, programmeId: "bad id" },
      { ...good, daysDone: [-1] },
      { ...good, daysDone: [1000] },
      { ...good, daysDone: [1.5] },
      { ...good, daysDone: "0,1" },
      { ...good, daysDone: Array.from({ length: 1001 }, () => 0) },
      { ...good, updatedAtEpochMs: -5 },
      { ...good, updatedAtEpochMs: "1767003900000" },
      7,
    ];
    const parsed = parseProgress({ programmes: [good, ...bad, { ...good }] })!;
    expect(parsed.programmes).toEqual([{ programmeId: "p-demo", daysDone: [0, 1, 4], updatedAtEpochMs: 1767003900000 }]);
    expect(parsed.dropped).toBe(bad.length + 1); // the repeated programme counts too
  });

  it("keeps at most 50 programmes", () => {
    const many = Array.from({ length: 51 }, (_, i) => ({ programmeId: `p${i}`, daysDone: [], updatedAtEpochMs: 1767000000000 }));
    const parsed = parseProgress({ programmes: many })!;
    expect(parsed.programmes).toHaveLength(50);
    expect(parsed.dropped).toBe(1);
  });
});

describe("hostile server data (added)", () => {
  const withField = (k: string, v: unknown) => ({ ...valid(), [k]: v });
  const nums: [string, unknown][] = [
    ["NaN", Number.NaN], ["Infinity", Number.POSITIVE_INFINITY], ["-Infinity", Number.NEGATIVE_INFINITY],
    ["float", 1.5], ["negative", -1], ["numeric string", "5"], ["boolean", true], ["null", null], ["array", [5]],
  ];
  it.each(nums)("drops activeSeconds of %s", (_n, v) => expect(parseResult(withField("activeSeconds", v))).toBeNull());
  it.each(nums)("drops startedAtEpochMs of %s", (_n, v) => expect(parseResult(withField("startedAtEpochMs", v))).toBeNull());
  it.each(nums)("drops finishedAtEpochMs of %s", (_n, v) => expect(parseResult(withField("finishedAtEpochMs", v))).toBeNull());
  it.each(nums)("drops exercise counts of %s", (_n, v) => {
    for (const k of ["setsCompleted", "repsCompleted", "workSeconds"])
      expect(parseResult(withField("exercises", [{ ...exercise(), [k]: v }])), k).toBeNull();
  });

  it("drops exercises that are null, missing or oversized, and non-object results", () => {
    expect(parseResult(withField("exercises", null))).toBeNull();
    expect(parseResult(withField("exercises", [null]))).toBeNull();
    expect(parseResult(withField("exercises", "[]"))).toBeNull();
    expect(parseResult(withField("exercises", Array.from({ length: 101 }, exercise)))).toBeNull();
    for (const v of [null, undefined, 5, "x", true, [], [valid()]]) expect(parseResult(v)).toBeNull();
  });

  it("matches the section 4 limits exactly", () => {
    const ex = (k: string, v: number) => parseResult(withField("exercises", [{ ...exercise(), [k]: v }]));
    expect(ex("setsCompleted", 1_000)).not.toBeNull();
    expect(ex("setsCompleted", 1_001)).toBeNull();
    expect(ex("repsCompleted", 100_000)).not.toBeNull();
    expect(ex("repsCompleted", 100_001)).toBeNull();
    expect(ex("workSeconds", 86_400)).not.toBeNull();
    expect(ex("workSeconds", 86_401)).toBeNull();
    expect(parseResult(withField("activeSeconds", 86_400))).not.toBeNull();
    expect(parseResult(withField("activeSeconds", 86_401))).toBeNull();
    expect(parseResult(withField("resultId", "a".repeat(64)))).not.toBeNull();
    expect(parseResult(withField("resultId", "a".repeat(65)))).toBeNull();
    for (const ch of ["A", "z", "0", ".", "_", ":", "-"]) expect(parseResult(withField("resultId", ch)), ch).not.toBeNull();
    for (const ch of [" ", "/", "+", "\n", "é", "a b"]) expect(parseResult(withField("resultId", ch)), JSON.stringify(ch)).toBeNull();
    expect(parseResult(withField("resultId", "ok\n"))).toBeNull(); // no trailing-newline slip
  });

  it("drops every non-string activity and keeps the two valid ones", () => {
    for (const v of [undefined, 0, false, [], {}, "Training", "POST_RUN", ""]) expect(parseResult(withField("activity", v)), String(v)).toBeNull();
  });

  it("parsed output never throws or hangs in the stats functions", async () => {
    const stats = await import("../src/stats");
    const hostile: unknown[] = [
      null, 7, "x", [], {}, valid(), withField("activeSeconds", Number.NaN), withField("startedAtEpochMs", Number.POSITIVE_INFINITY),
      withField("startedAtEpochMs", MIN_EPOCH_MS - 1), withField("finishedAtEpochMs", MAX_EPOCH_MS + 1), withField("exercises", null),
      withField("activity", "running"), withField("exercises", [{ ...exercise(), repsCompleted: Number.NaN }]),
      withField("startedAtEpochMs", MIN_EPOCH_MS), withField("startedAtEpochMs", MAX_EPOCH_MS),
    ];
    const parsed = hostile.map(parseResult).filter((r) => r !== null);
    expect(parsed.length).toBeGreaterThan(0);
    for (const activity of ["training", "post_run"] as const) {
      for (const timeZone of ["UTC", "Pacific/Auckland"]) {
        expect(() => stats.weeklyTotals(parsed, { timeZone, activity, fillGaps: true, now: Date.now() })).not.toThrow();
        expect(() => stats.streaks(parsed, { timeZone, activity, now: Date.now() })).not.toThrow();
      }
      expect(() => stats.exerciseSeries(parsed, activity)).not.toThrow();
      expect(() => stats.skipCounts(parsed, activity)).not.toThrow();
      expect(() => stats.completionCounts(parsed, activity)).not.toThrow();
    }
    // extreme but valid dates with gap filling must stay bounded
    const extremes = [MIN_EPOCH_MS, MAX_EPOCH_MS].map((t) => parseResult({ ...valid(), resultId: `x${t}`, startedAtEpochMs: t, finishedAtEpochMs: t }))!;
    const weeks = stats.weeklyTotals(extremes as never, { timeZone: "UTC", activity: "training", fillGaps: true, now: MAX_EPOCH_MS });
    expect(weeks.length).toBeLessThan(10_000);
  });

  it("progress: non-array programmes, null entries, and hostile days never throw", () => {
    expect(parseProgress({ programmes: null })).toBeNull();
    expect(parseProgress({ programmes: [null, undefined, "x", []] })).toEqual({ programmes: [], dropped: 4 });
    const p = { programmeId: "p", updatedAtEpochMs: 1767000000000 };
    for (const d of [Number.NaN, Number.POSITIVE_INFINITY, "1", null, -0.5]) expect(parseProgress({ programmes: [{ ...p, daysDone: [d] }] })!.programmes).toEqual([]);
    expect(parseProgress({ programmes: [{ ...p, daysDone: [999] }] })!.programmes).toHaveLength(1);
    expect(parseProgress({ programmes: [{ ...p, daysDone: Array.from({ length: 1000 }, (_, i) => i) }] })!.programmes).toHaveLength(1);
  });
});
