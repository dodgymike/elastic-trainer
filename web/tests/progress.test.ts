import { describe, expect, it } from "vitest";
import { h } from "preact";
import { Progress, formatDuration, sessionTitle, type ProgressProps } from "../src/views/Progress";
import { Tabs } from "../src/components/Tabs";
import { FIXTURES, FIXTURE_NOW, FIXTURE_TIME_ZONE } from "../e2e/progress-fixtures";
import type { UploadedResult } from "../src/api/types";
import { expand, textOf, walk, type Node } from "./vnode";

type Props = Omit<ProgressProps, "now" | "timeZone">;
const renderProps = (p: Props, now = FIXTURE_NOW, timeZone = FIXTURE_TIME_ZONE) =>
  walk({ type: "#root", props: {}, kids: expand(h(Progress, { ...p, now, timeZone })), text: "" });
const render = (name: string) => renderProps(FIXTURES[name]);
const pTexts = (nodes: Node[]) => nodes.filter((n) => n.type === "p" || n.type === "div").map(textOf);
const texts = (name: string) => pTexts(render(name));
const tilesOf = (nodes: Node[]) =>
  Object.fromEntries(nodes.filter((n) => n.props.class === "tile").map((t) => [textOf(t.kids[0]), textOf(t.kids[1])]));
const tiles = (name: string) => tilesOf(render(name));
const ZERO = { "Sessions this week": "0", "Active minutes this week": "0", "Weeks in a row trained": "0" };
const names4 = FIXTURES.empty.names!;
const HOUR = 3_600_000;
const result = (startedAtEpochMs: number, extra: Partial<UploadedResult> = {}): UploadedResult => ({
  resultId: `t-${startedAtEpochMs}`, sessionId: "day0.item0", programmeId: "p-demo", startedAtEpochMs,
  finishedAtEpochMs: startedAtEpochMs + 20 * 60_000, activeSeconds: 1000, completed: true, activity: "training", exercises: [], ...extra,
});
const afterRunAt = (ms: number) => result(ms, { sessionId: "full", programmeId: "post-run-v1", activity: "post_run" });

describe("Progress", () => {
  it("empty account: a friendly message, 0 days done and the map, no stats", () => {
    const nodes = render("empty");
    const t = nodes.map(textOf).join("|");
    expect(t).toContain("Nothing here yet. Turn on Upload my results in the app's Settings, and your training will show here.");
    expect(t).toContain("0 of 28 days done");
    // Days done and the map come first, then the message.
    const order = nodes.filter((n) => n.type === "svg" || n.type === "p").map((n) => (n.type === "svg" ? "map" : textOf(n).slice(0, 7)));
    expect(order).toEqual(["0 of 28", "map", "Nothing"]);
    expect(nodes.some((n) => n.type === "svg" && n.props["aria-label"] === "Trail map")).toBe(true);
    expect(nodes.some((n) => n.type === "h3")).toBe(false);
  });

  it("two weeks: days done, this week's training only, streak and last session", () => {
    const nodes = render("two-weeks");
    expect(nodes.find((n) => n.props.class === "stat big-stat days-done")!.kids.map(textOf).join("")).toBe("6 of 28 days done");
    // Mon and Tue this week (30 + 18 min at 50 active s per min = 40 min); the after-run session is not counted.
    expect(tiles("two-weeks")).toEqual({ "Sessions this week": "2", "Active minutes this week": "40", "Weeks in a row trained": "2" });
    expect(nodes.find((n) => n.type === "h3" && textOf(n) === "Your training")).toBeTruthy();
    expect(texts("two-weeks")).toContain("Also 1 after-run session this week");
    expect(nodes.find((n) => n.props.class === "session-name")!.kids.map(textOf).join("")).toBe("Day 5");
    expect(texts("two-weeks")).toContain("Ended early");
    const when = new Intl.DateTimeFormat(undefined, {
      timeZone: FIXTURE_TIME_ZONE, weekday: "short", day: "numeric", month: "short", hour: "numeric", minute: "2-digit",
    }).format(FIXTURE_NOW - 86_400_000 - 4.5 * 3_600_000);
    expect(texts("two-weeks")).toContain(`${when}, 18 min`);
  });

  it("six weeks of an eight-week programme: eight weeks on the map, a six-week streak", () => {
    const nodes = render("six-weeks");
    const weekItems = nodes.find((n) => n.type === "ul" && n.props["aria-label"] === "Days, week by week")!.kids;
    expect(weekItems.length).toBe(8);
    expect(tiles("six-weeks")).toMatchObject({ "Sessions this week": "3", "Weeks in a row trained": "6" });
    expect(textOf(nodes.find((n) => n.props.class === "stat big-stat days-done")!)).toBe("23 of 56 days done");
  });

  it("without names: a plain count of days done and no map", () => {
    const nodes = render("no-names");
    expect(textOf(nodes.find((n) => n.props.class === "stat big-stat days-done")!)).toBe("6 days done");
    expect(nodes.some((n) => n.type === "svg")).toBe(false);
    expect(textOf(nodes.find((n) => n.props.class === "session-name")!)).toBe("Day 5");
  });

  it("uses the viewer's time zone for weeks: a local Monday that is Sunday in UTC counts this week", () => {
    // Mon 21 Dec 2026 08:00 in Auckland (UTC+13) is Sun 20 Dec 19:00 UTC.
    const p: Props = { results: [result(Date.UTC(2026, 11, 20, 19, 0))], progress: [], names: names4 };
    expect(tilesOf(renderProps(p, FIXTURE_NOW, "Pacific/Auckland"))).toMatchObject({ "Sessions this week": "1", "Weeks in a row trained": "1" });
    expect(tilesOf(renderProps(p, FIXTURE_NOW, "UTC"))).toMatchObject({ "Sessions this week": "0", "Weeks in a row trained": "1" });
  });

  it("names present but progress only for another programme: 0 of N days done with the map", () => {
    const nodes = renderProps({ results: [], progress: [{ programmeId: "p-other", daysDone: [0, 1], updatedAtEpochMs: FIXTURE_NOW }], names: names4 });
    expect(textOf(nodes.find((n) => n.props.class === "stat big-stat days-done")!)).toBe("0 of 28 days done");
    expect(nodes.some((n) => n.type === "svg" && n.props["aria-label"] === "Trail map")).toBe(true);
    expect(tilesOf(nodes)).toEqual(ZERO);
    expect(pTexts(nodes)).toContain("No training sessions yet.");
  });

  it("only after-run results: zero tiles, no training session, the after-run line", () => {
    const nodes = renderProps({ results: [afterRunAt(FIXTURE_NOW - 2 * HOUR), afterRunAt(FIXTURE_NOW - 3 * HOUR)], progress: [], names: names4 });
    expect(tilesOf(nodes)).toEqual(ZERO);
    expect(pTexts(nodes)).toContain("No training sessions yet.");
    expect(pTexts(nodes)).toContain("Also 2 after-run sessions this week");
  });

  it("only days done, no results: days and map, zero tiles, no after-run line", () => {
    const nodes = renderProps({ results: [], progress: [{ programmeId: "p-demo", daysDone: [0, 1, 2], updatedAtEpochMs: FIXTURE_NOW }], names: names4 });
    expect(textOf(nodes.find((n) => n.props.class === "stat big-stat days-done")!)).toBe("3 of 28 days done");
    expect(nodes.some((n) => n.type === "svg")).toBe(true);
    expect(tilesOf(nodes)).toEqual(ZERO);
    expect(pTexts(nodes)).toContain("No training sessions yet.");
    expect(nodes.some((n) => n.props.class === "after-run")).toBe(false);
  });

  it("a result with no activity field counts as training", () => {
    const r = result(FIXTURE_NOW - 2 * HOUR);
    delete r.activity;
    const nodes = renderProps({ results: [r], progress: [], names: names4 });
    expect(tilesOf(nodes)).toMatchObject({ "Sessions this week": "1", "Weeks in a row trained": "1" });
    expect(textOf(nodes.find((n) => n.props.class === "session-name")!)).toBe("Day 1");
  });

  it("hides the after-run line when none were this week", () => {
    // six-weeks has after-run sessions only in earlier weeks.
    expect(render("six-weeks").some((n) => n.props.class === "after-run")).toBe(false);
  });

  it("adds the year to the last session's date only when it differs from this year", () => {
    const start = Date.UTC(2025, 11, 30, 7, 30);
    const nodes = renderProps({ results: [result(start)], progress: [], names: names4 });
    const withYear = new Intl.DateTimeFormat(undefined, {
      timeZone: FIXTURE_TIME_ZONE, weekday: "short", day: "numeric", month: "short", year: "numeric", hour: "numeric", minute: "2-digit",
    }).format(start);
    expect(pTexts(nodes)).toContain(`${withYear}, 20 min`);
    expect(withYear).toContain("2025");
    expect(texts("two-weeks").some((t) => t.includes("2026"))).toBe(false);
  });

  it("emits no style attribute anywhere", () => {
    for (const f of Object.keys(FIXTURES)) expect(render(f).filter((n) => "style" in n.props).length).toBe(0);
  });
});

describe("sessionTitle and formatDuration", () => {
  const names = FIXTURES["two-weeks"].names!;
  const r = (sessionId: string, programmeId = "p-demo") => ({ sessionId, programmeId }) as UploadedResult;
  it("names a day run by its day, an exercise by its name, else generically", () => {
    expect(sessionTitle(r("day9.item2"), names)).toBe("Day 10");
    expect(sessionTitle(r("day99.item0"), names)).toBe("Day 100");
    expect(sessionTitle(r("ex-1"), { ...names, programme: { ...names.programme, items: [{ exerciseId: "ex-1", name: "Exercise 1" }] } })).toBe("Exercise 1");
    expect(sessionTitle(r("x-abc", "x-other"), names)).toBe("Training session");
    expect(sessionTitle(r("ex-1"), null)).toBe("Training session");
  });
  it("formats durations", () => {
    expect(formatDuration(20_000)).toBe("under a minute");
    expect(formatDuration(25 * 60_000)).toBe("25 min");
    expect(formatDuration(60 * 60_000)).toBe("1 h");
    expect(formatDuration(65 * 60_000)).toBe("1 h 5 min");
  });
});

describe("Tabs", () => {
  it("marks the current section, as the shell did", () => {
    const nav = expand(h(Tabs, { current: "history" }))[0];
    expect(nav.props).toEqual({ class: "tabs", "aria-label": "Sections" });
    expect(nav.kids.map((a) => [a.props.href, a.props["aria-current"], textOf(a)])).toEqual([
      ["#/progress", undefined, "Progress"], ["#/history", "page", "History"], ["#/stats", undefined, "Stats"],
    ]);
  });
});
