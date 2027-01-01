import { describe, expect, it } from "vitest";
import { h } from "preact";
import { Stats, WEEKS_SHOWN, recentWeeks } from "../src/views/Stats";
import { exerciseNamer, formatWork, metricOf } from "../src/views/exerciseFormat";
import { ExerciseDetail, doneSummary } from "../src/views/ExerciseDetail";
import { FIXTURE_NOW, FIXTURE_TIME_ZONE, STATS_FIXTURES, statsNames } from "../e2e/stats-fixtures";
import { expand, textOf, walk } from "./vnode";
import type { Node } from "./vnode";
import type { UploadedResult } from "../src/api/types";

const root = (v: unknown) => walk({ type: "#r", props: {}, kids: expand(v), text: "" });
const stats = (name: string, tz = FIXTURE_TIME_ZONE) => root(h(Stats, { ...STATS_FIXTURES[name], now: FIXTURE_NOW, timeZone: tz }));
const detail = (name: string, id: string) => root(h(ExerciseDetail, { ...STATS_FIXTURES[name], exerciseId: id, now: FIXTURE_NOW, timeZone: FIXTURE_TIME_ZONE }));
const all = (n: Node[]) => n.map(textOf).join("|");
const tilesOf = (n: Node[]) => Object.fromEntries(n.filter((x) => x.props.class === "tile").map((t) => [textOf(t.kids[0]), textOf(t.kids[1])]));
const section = (n: Node[], cls: string) => walk(n.find((x) => String(x.props.class ?? "").split(" ").includes(cls))!);
const tbodyRows = (n: Node[]) => n.filter((x) => x.type === "tr" && x.kids[0]?.type === "th" && x.kids[0].props.scope === "row");
const FORBIDDEN = /pain|note|weight|test score|score/i;

describe("Stats", () => {
  it("empty account: only the friendly message", () => {
    const n = stats("empty");
    expect(all(n)).toContain("Nothing here yet. Turn on Upload my results in the app's Settings, and your stats will show here.");
    expect(n.some((x) => x.type === "svg" || x.type === "table")).toBe(false);
  });

  it("training: 12 week bars in each of two charts, with matching data tables", () => {
    const n = section(stats("full"), "stats");
    const figs = n.filter((x) => x.type === "figure");
    expect(figs).toHaveLength(4); // 2 training + 2 after-run
    for (const f of figs) {
      const rows = walk(f).filter((x) => x.type === "tr" && x.kids[0].props.scope === "row");
      expect(rows).toHaveLength(WEEKS_SHOWN);
    }
    expect(figs.map((f) => textOf(f.kids[0]))).toEqual([
      "Sessions per week, last 12 weeks", "Active minutes per week, last 12 weeks",
      "Sessions per week, last 12 weeks", "Active minutes per week, last 12 weeks",
    ]);
  });

  it("streak tiles: weeks in a row, best run of weeks, sessions so far (training only)", () => {
    // Training weeks (Monday-based, now = Wed 23 Dec): 21 Dec, 14 Dec, 7 Dec and 30 Nov, then two empty weeks,
    // then 9 Nov, 2 Nov, 26 Oct and 19 Oct: the current run and the best run are both 4 weeks.
    const t = tilesOf(stats("full"));
    expect(t).toEqual({ "Weeks in a row": "4", "Most weeks in a row": "4", "Sessions so far": "9" });
    // after-run sessions do not change the training tiles
    expect(tilesOf(stats("training-only"))).toEqual(t);
  });

  it("keeps after-run in its own section, with its own charts, never in training tiles", () => {
    const n = stats("full");
    expect(n.filter((x) => x.type === "h2").map(textOf)).toEqual(["Stats"]);
    expect(n.filter((x) => x.type === "h2")[0].props.class).toBe("visually-hidden");
    expect(n.filter((x) => x.type === "h3").map(textOf)).toEqual(["Training", "After-run"]);
    expect(n.filter((x) => x.type === "h4").map(textOf)).toEqual(["Each exercise", "Skipped exercises", "Each exercise", "Skipped exercises"]);
    const ar = section(n, "after-run-section");
    const t = all(ar);
    expect(t).toContain("4 after-run sessions so far. They're kept separate and don't count towards your training.");
    expect(t).toContain("Calf stretch");
    expect(t).not.toContain("Squat");
    expect(ar.filter((x) => x.type === "svg" && String(x.props.class).includes("chart-after-run")).length).toBeGreaterThan(0);
    expect(ar.filter((x) => x.props.class === "tile")).toHaveLength(0);
    const tr = stats("training-only");
    expect(all(tr)).toContain("No after-run sessions yet.");
  });

  it("after-run only: training says none, tiles are absent", () => {
    const n = stats("after-run-only");
    expect(all(n)).toContain("No training sessions yet.");
    expect(tilesOf(n)).toEqual({});
  });

  it("charts carry HTML axis labels: the unit, the newest week and the x-axis title; no SVG text", () => {
    const n = stats("full");
    const byClass = (c: string) => n.filter((x) => String(x.props.class ?? "").split(" ").includes(c));
    expect(byClass("chart-unit").map(textOf)).toContain("Sessions");
    expect(byClass("chart-unit").map(textOf)).toContain("Minutes");
    expect(byClass("chart-x").flatMap((x) => x.kids.map(textOf))).toContain("21 Dec"); // Monday of the current ISO week
    expect(byClass("chart-x-title").map(textOf)).toEqual(Array(4).fill("Week starting Monday"));
    expect(n.filter((x) => x.type === "text")).toHaveLength(0);
    expect(byClass("chart-plot").every((x) => x.props["aria-hidden"] === "true")).toBe(true);
  });

  it("each exercise and skipped tables are labelled by their headings, without duplicate captions", () => {
    const n = stats("full");
    const ids = new Set(n.filter((x) => x.type === "h4" || x.type === "figcaption").map((x) => x.props.id));
    const tables = n.filter((x) => x.type === "table");
    expect(tables.length).toBeGreaterThan(0);
    for (const t of tables) {
      expect(ids.has(t.props["aria-labelledby"])).toBe(true);
      expect(walk(t).some((x) => x.type === "caption")).toBe(false);
    }
    expect(new Set(tables.map((t) => t.props["aria-labelledby"])).size).toBe(tables.length);
    expect(all(n)).toContain("The line shows your reps (or time, for holds) each session. Choose an exercise to see every session.");
    expect(all(section(n, "after-run-section"))).toContain("The line shows your reps");
  });

  it("each exercise: name and sparkline are one link; the trend is in words in its own hidden cell", () => {
    const n = stats("full");
    const links = n.filter((x) => x.type === "a" && String(x.props.href).startsWith("#/exercise/"));
    expect(links.map(textOf)).toContain("Squat");
    expect(links.map(textOf)).toContain("Calf stretch");
    const squat = links.find((l) => textOf(l) === "Squat")!;
    expect(squat.props.href).toBe("#/exercise/ex-squat");
    const spark = walk(squat).find((x) => x.type === "svg")!;
    expect(spark.props["aria-hidden"]).toBe("true");
    expect(spark.props.role).toBeUndefined();
    const table = walk(n.find((x) => x.type === "table" && x.props["aria-labelledby"] === "training-exercises")!);
    expect(table.filter((x) => x.type === "th" && x.props.scope === "col").map(textOf)).toEqual(["Exercise", "Times done", "Latest and best", "Trend"]);
    const rows = tbodyRows(n).filter((r) => r.kids.length === 4).map((r) => r.kids.map(textOf));
    expect(rows).toContainEqual(["Squat", "8", "48\u00a0repsBest 48\u00a0reps", "From 24\u00a0reps to 48\u00a0reps"]);
    expect(rows.some((r) => /^From .*\ss to |min/.test(r[3]))).toBe(true); // hold exercises show work time
  });

  it("the skip table lists skipped exercises as 'N of M times'", () => {
    const rows = tbodyRows(section(stats("full"), "stats")).filter((r) => / of /.test(textOf(r.kids[1] ?? r))).map((r) => r.kids.map(textOf));
    expect(rows).toEqual([["Squat", "1 of 9 times"], ["Calf stretch", "1 of 4 times"]]);
    const one = STATS_FIXTURES.full.results.filter((x) => x.activity === "post_run").slice(2, 3); // the skipped calf stretch
    const r = tbodyRows(root(h(Stats, { results: one, names: statsNames, now: FIXTURE_NOW, timeZone: FIXTURE_TIME_ZONE }))).filter((x) => / of /.test(textOf(x.kids[1] ?? x)));
    expect(r.map((x) => x.kids.map(textOf))).toEqual([["Calf stretch", "1 of 1 time"]]);
  });

  it("an unnamed exercise is Exercise N, numbered among the unnamed only; without names all are", () => {
    const links = (f: string) => stats(f).filter((x) => x.type === "a" && String(x.props.href).startsWith("#/exercise/")).map((x) => [x.props.href, textOf(x)]);
    expect(links("full")).toContainEqual(["#/exercise/ex-0", "Exercise 1"]);
    expect(links("no-names").slice(0, 4)).toEqual([
      ["#/exercise/ex-0", "Exercise 1"], ["#/exercise/ex-bridge", "Exercise 2"], ["#/exercise/ex-plank", "Exercise 3"], ["#/exercise/ex-squat", "Exercise 4"],
    ]);
    const t = all(stats("no-names"));
    expect(t).not.toContain("Squat");
    expect(t).not.toContain("Calf stretch");
    expect(t).toMatch(/Exercise \d/);
  });

  it("no inline styles anywhere, and no pain, notes, weights or scores", () => {
    for (const f of Object.keys(STATS_FIXTURES)) {
      const n = stats(f);
      expect(n.filter((x) => "style" in x.props), f).toHaveLength(0);
      expect(all(n), f).not.toMatch(FORBIDDEN);
    }
  });
});

describe("recentWeeks, formatWork, metricOf, exerciseNamer", () => {
  const r = STATS_FIXTURES.full.results.filter((x) => x.activity === "training");
  it("returns 12 weeks oldest first ending in the current week, zero-filled", () => {
    const w = recentWeeks(r, "training", FIXTURE_NOW, FIXTURE_TIME_ZONE);
    expect(w).toHaveLength(12);
    expect(w[11].monday).toBe("2026-12-21");
    expect(w.map((x) => x.weekIndex)).toEqual([...w.map((x) => x.weekIndex)].sort((a, b) => a - b));
    expect(w.some((x) => x.sessions === 0)).toBe(true);
    expect(w.reduce((a, x) => a + x.sessions, 0)).toBeLessThanOrEqual(r.length);
    expect(recentWeeks([], "training", FIXTURE_NOW, FIXTURE_TIME_ZONE).every((x) => x.sessions === 0)).toBe(true);
  });
  it("formats work time", () => {
    expect([0, 59, 60, 61, 3600, -5, NaN, Infinity].map(formatWork)).toEqual(["0\u00a0s", "59\u00a0s", "1\u00a0min", "1\u00a0min 1\u00a0s", "60\u00a0min", "0\u00a0s", "0\u00a0s", "0\u00a0s"]);
  });
  it("metric is reps when any reps, else work", () => {
    expect(metricOf([{ repsCompleted: 0 }, { repsCompleted: 2 }] as never)).toBe("reps");
    expect(metricOf([{ repsCompleted: 0 }] as never)).toBe("work");
  });
  it("names by programme, falls back to position among sorted ids", () => {
    const nameOf = exerciseNamer(r, statsNames, "training");
    expect(nameOf("ex-squat")).toBe("Squat");
    expect(nameOf("ex-0")).toBe("Exercise 1"); // the only unnamed training exercise
    expect(nameOf("nope")).toBe("Exercise");
    const other = r.map((x): UploadedResult => ({ ...x, programmeId: "p-other" }));
    expect(exerciseNamer(other, statsNames, "training")("ex-squat")).toBe("Exercise 4"); // ex-0, ex-bridge, ex-plank, ex-squat
  });
});

describe("ExerciseDetail", () => {
  it("an unknown exercise says so and links back", () => {
    const n = detail("full", "nope");
    expect(all(n)).toContain("Nothing uploaded for this exercise yet.");
    expect(n.some((x) => x.type === "a" && x.props.href === "#/stats")).toBe(true);
    expect(n.some((x) => x.type === "svg")).toBe(false);
  });
  it("an empty account is the same unknown state, not a crash", () => {
    expect(all(detail("empty", "ex-squat"))).toContain("Nothing uploaded for this exercise yet.");
  });
  it("a training exercise: named title, summary line, trend chart, table newest first", () => {
    const n = detail("full", "ex-squat");
    expect(n.find((x) => x.type === "h2")!.kids.map(textOf).join("")).toBe("Squat");
    expect(all(n)).toContain("Done 8 times, skipped once.");
    expect(n.find((x) => x.type === "caption")!.kids.map(textOf).join("")).toBe("Every session, newest first");
    expect(all(n)).toContain("Reps each session");
    expect(n.filter((x) => x.type === "svg" && x.props["aria-hidden"] === "true")).toHaveLength(1);
    const rows = tbodyRows(n).map((r) => r.kids.map(textOf));
    expect(rows).toHaveLength(8); // 9 sessions, one skipped
    expect(rows[0].slice(1)).toEqual(["4", "48", "8\u00a0min 20\u00a0s"]); // newest first
    expect(rows[7].slice(1)).toEqual(["3", "24", "5\u00a0min"]);
    expect(n.filter((x) => x.type === "th" && x.props.scope === "col").map(textOf)).toEqual(["When", "Sets", "Reps", "Work time"]);
  });
  it("a hold exercise (no reps) charts work time and has no Reps column", () => {
    const n = detail("full", "ex-plank");
    expect(all(n)).toContain("Time each session");
    expect(n.filter((x) => x.type === "th" && x.props.scope === "col").map(textOf)).toEqual(["When", "Sets", "Work time"]);
    expect(tbodyRows(n).every((r) => r.kids.length === 3)).toBe(true);
  });
  it("the summary line handles one and none", () => {
    expect(doneSummary(8, 1)).toBe("Done 8 times, skipped once.");
    expect(doneSummary(8, 0)).toBe("Done 8 times.");
    expect(doneSummary(1, 3)).toBe("Done once, skipped 3 times.");
    expect(doneSummary(0, 2)).toBe("Skipped every time so far.");
  });
  it("names an unnamed exercise as Stats does", () => {
    expect(detail("full", "ex-0").find((x) => x.type === "h2")!.kids.map(textOf).join("")).toBe("Exercise 1");
    expect(detail("no-names", "ex-squat").find((x) => x.type === "h2")!.kids.map(textOf).join("")).toBe("Exercise 4");
  });
  it("the back link has a decorative chevron", () => {
    const a = detail("full", "ex-squat").find((x) => x.type === "a" && x.props.href === "#/stats")!;
    expect(a.kids[0].props["aria-hidden"]).toBe("true");
    expect(textOf(a)).toBe("‹Back to stats");
  });
  it("an after-run exercise is labelled and uses the after-run colour", () => {
    const n = detail("full", "ex-calf");
    expect(all(n)).toContain("After-run exercise");
    expect(n.find((x) => x.type === "svg")!.props.class).toContain("chart-after-run");
  });
  it("an id used in both activities gets Training and After-run sections", () => {
    const base = STATS_FIXTURES.full.results;
    const both = base.map((x): UploadedResult => (x.activity === "post_run" ? { ...x, exercises: x.exercises.map((e) => ({ ...e, exerciseId: "ex-squat" })) } : x));
    const n = root(h(ExerciseDetail, { results: both, names: statsNames, exerciseId: "ex-squat", now: FIXTURE_NOW, timeZone: FIXTURE_TIME_ZONE }));
    expect(n.filter((x) => x.type === "h3").map(textOf)).toEqual(["Training", "After-run"]);
  });
  it("only skipped so far: says so, no chart", () => {
    const only = [STATS_FIXTURES.full.results.find((x) => x.exercises.some((e) => e.skipped && e.exerciseId === "ex-squat"))!];
    const n = root(h(ExerciseDetail, { results: only, names: statsNames, exerciseId: "ex-squat", now: FIXTURE_NOW, timeZone: FIXTURE_TIME_ZONE }));
    expect(all(n)).toContain("Skipped every time so far.");
    expect(n.some((x) => x.type === "svg")).toBe(false);
  });
  it("no inline styles and no pain, notes, weights or scores", () => {
    for (const id of ["ex-squat", "ex-plank", "ex-calf", "ex-0", "nope"]) {
      const n = detail("full", id);
      expect(n.filter((x) => "style" in x.props), id).toHaveLength(0);
      expect(all(n), id).not.toMatch(FORBIDDEN);
    }
  });
});
