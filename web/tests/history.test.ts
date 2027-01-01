import { describe, expect, it, vi } from "vitest";
import { h } from "preact";
import { HistoryView, afterRunTitle, dateHeading, exerciseFigures, exerciseLabel, formatWork, groupByDate, idToken, type HistoryViewProps } from "../src/views/History";
import { HISTORY_FIXTURES, HISTORY_NAMES, FIXTURE_NOW, FIXTURE_TIME_ZONE } from "../e2e/history-fixtures";
import type { UploadedResult } from "../src/api/types";
import { MAX_RESULTS } from "../src/api/client";
import { expand, textOf, walk, type Node } from "./vnode";

const MIN = 60_000;
const res = (id: string, start: number, extra: Partial<UploadedResult> = {}): UploadedResult => ({
  resultId: id, sessionId: "day0.item0", programmeId: "p-demo", startedAtEpochMs: start, finishedAtEpochMs: start + 20 * MIN,
  activeSeconds: 900, completed: true, activity: "training", exercises: [], ...extra,
});
const after = (id: string, start: number, extra: Partial<UploadedResult> = {}) =>
  res(id, start, { sessionId: "full", programmeId: "post-run-v1", activity: "post_run", ...extra });

type Over = Partial<HistoryViewProps>;
const view = (results: UploadedResult[], over: Over = {}) => {
  const props: HistoryViewProps = {
    results, names: HISTORY_NAMES, now: FIXTURE_NOW, timeZone: FIXTURE_TIME_ZONE, tab: "training",
    onTab: () => undefined, expanded: new Set(), onToggle: () => undefined, ...over,
  };
  return walk({ type: "#root", props: {}, kids: expand(h(HistoryView, props)), text: "" });
};
const byClass = (nodes: Node[], c: string) => nodes.filter((n) => String(n.props.class ?? "").split(" ").includes(c));
const clock = (ms: number, tz = FIXTURE_TIME_ZONE) => new Intl.DateTimeFormat(undefined, { timeZone: tz, hour: "numeric", minute: "2-digit" }).format(ms);

describe("groupByDate", () => {
  it("groups by local date across a time-zone midnight, newest first", () => {
    // Auckland is UTC+13 in December: 10:00Z on the 22nd is 23:00 local on the 22nd; 11:30Z is 00:30 on the 23rd.
    const a = res("a", Date.UTC(2026, 11, 22, 10, 0));
    const b = res("b", Date.UTC(2026, 11, 22, 11, 30));
    const c = res("c", Date.UTC(2026, 11, 22, 23, 0));
    const auckland = groupByDate([a, b, c], "Pacific/Auckland");
    expect(auckland.map((g) => g.results.map((r) => r.resultId))).toEqual([["c", "b"], ["a"]]);
    const utc = groupByDate([a, b, c], "UTC");
    expect(utc.map((g) => g.results.map((r) => r.resultId))).toEqual([["c", "b", "a"]]);
    expect(auckland[0].day).toBeGreaterThan(auckland[1].day);
  });
  it("breaks equal start times by resultId, descending, whatever the input order", () => {
    const t = Date.UTC(2026, 11, 20, 9, 0);
    const rs = [res("r-1", t), res("r-3", t), res("r-2", t)];
    expect(groupByDate(rs, "UTC")[0].results.map((r) => r.resultId)).toEqual(["r-3", "r-2", "r-1"]);
    expect(groupByDate([...rs].reverse(), "UTC")[0].results.map((r) => r.resultId)).toEqual(["r-3", "r-2", "r-1"]);
  });
  it("does not mutate its input and gives no groups for none", () => {
    const rs = [res("a", 1000), res("b", 2000)];
    groupByDate(rs, "UTC");
    expect(rs.map((r) => r.resultId)).toEqual(["a", "b"]);
    expect(groupByDate([], "UTC")).toEqual([]);
  });
});

describe("dateHeading", () => {
  const fmt = (ms: number, withYear: boolean) => {
    const part = (o: Intl.DateTimeFormatOptions) => new Intl.DateTimeFormat(undefined, { timeZone: FIXTURE_TIME_ZONE, ...o }).format(ms);
    return `${part({ weekday: "long" })} ${part({ day: "numeric", month: "long", ...(withYear ? { year: "numeric" } : {}) })}`;
  };
  it("says Today and Yesterday by local date", () => {
    expect(dateHeading(FIXTURE_NOW - 3_600_000, FIXTURE_NOW, FIXTURE_TIME_ZONE)).toBe("Today");
    expect(dateHeading(Date.UTC(2026, 11, 22, 23, 59), FIXTURE_NOW, FIXTURE_TIME_ZONE)).toBe("Yesterday");
  });
  it("uses the local date, not UTC", () => {
    // 10:00Z and 12:00Z on the 22nd: the same UTC day, but 23:00 on the 22nd and 01:00 on the 23rd in Auckland.
    const event = Date.UTC(2026, 11, 22, 10, 0);
    const now = Date.UTC(2026, 11, 22, 12, 0);
    expect(dateHeading(event, now, "UTC")).toBe("Today");
    expect(dateHeading(event, now, "Pacific/Auckland")).toBe("Yesterday");
  });
  it("shows the year only when it is not now's year", () => {
    const older = Date.UTC(2026, 11, 14, 9, 0);
    const prev = Date.UTC(2025, 11, 30, 9, 0);
    expect(dateHeading(older, FIXTURE_NOW, FIXTURE_TIME_ZONE)).toBe(fmt(older, false));
    expect(dateHeading(older, FIXTURE_NOW, FIXTURE_TIME_ZONE)).not.toContain("2026");
    expect(dateHeading(prev, FIXTURE_NOW, FIXTURE_TIME_ZONE)).toBe(fmt(prev, true));
    expect(dateHeading(prev, FIXTURE_NOW, FIXTURE_TIME_ZONE)).toContain("2025");
  });
  it("joins weekday and date with one space and no comma", () => {
    const prev = Date.UTC(2025, 11, 30, 9, 0);
    const part = (o: Intl.DateTimeFormatOptions) => new Intl.DateTimeFormat(undefined, { timeZone: FIXTURE_TIME_ZONE, ...o }).format(prev);
    const expected = `${part({ weekday: "long" })} ${part({ day: "numeric", month: "long", year: "numeric" })}`;
    const heading = dateHeading(prev, FIXTURE_NOW, FIXTURE_TIME_ZONE);
    expect(heading).toBe(expected);
    expect(heading).not.toContain(",");
    expect(heading.startsWith("Tuesday ")).toBe(true); // 30 Dec 2025 was a Tuesday
  });
});

describe("helpers", () => {
  it("idToken keeps ids distinct and id-safe", () => {
    expect(idToken("abc-1")).toBe("abc-1");
    expect(idToken("a b")).not.toBe(idToken("a_b"));
    expect(idToken("a.b")).not.toBe(idToken("a_2eb"));
    expect(idToken("x y/z")).toMatch(/^[A-Za-z0-9_-]+$/);
    expect(new Set(["a b", "a_b", "a.b", "a:b", "a-b"].map(idToken)).size).toBe(5);
  });
  it("formatWork", () => {
    expect([0, 45, 59.6, 60, 120, 125, -5].map(formatWork)).toEqual(["0 s", "45 s", "1 min", "1 min", "2 min", "2 min 5 s", "0 s"]);
  });
  it("exerciseFigures leaves out zero parts and says of work", () => {
    const e = (setsCompleted: number, repsCompleted: number, workSeconds: number) => ({ exerciseId: "x", setsCompleted, repsCompleted, workSeconds, skipped: false });
    expect(exerciseFigures(e(3, 30, 125))).toBe("3 sets, 30 reps, 2 min 5 s of work");
    expect(exerciseFigures(e(3, 0, 90))).toBe("3 sets, 1 min 30 s of work");
    expect(exerciseFigures(e(1, 1, 0))).toBe("1 set, 1 rep");
    expect(exerciseFigures(e(0, 0, 60))).toBe("1 min of work");
    expect(exerciseFigures(e(0, 5, 0.4))).toBe("5 reps");
    expect(exerciseFigures(e(0, 0, 0))).toBe("");
  });
  it("afterRunTitle: session title, else exercise name, else generic", () => {
    const base = { programmeId: "post-run-v1" } as UploadedResult;
    expect(afterRunTitle({ ...base, sessionId: "full" }, HISTORY_NAMES)).toBe("Sample cool-down");
    expect(afterRunTitle({ ...base, sessionId: "ar-1" }, HISTORY_NAMES)).toBe("Sample stretch");
    expect(afterRunTitle({ ...base, sessionId: "zzz" }, HISTORY_NAMES)).toBe("After-run routine");
    expect(afterRunTitle({ ...base, sessionId: "full", programmeId: "other" }, HISTORY_NAMES)).toBe("After-run routine");
    expect(afterRunTitle({ ...base, sessionId: "full" }, null)).toBe("After-run routine");
  });
  it("exerciseLabel looks in the result's own programme, else Exercise N", () => {
    const tr = res("t", 0);
    const ar = after("a", 0);
    const e = (exerciseId: string) => ({ exerciseId, setsCompleted: 1, repsCompleted: 1, workSeconds: 1, skipped: false });
    expect(exerciseLabel(tr, e("ex-a"), 0, HISTORY_NAMES)).toBe("Sample squat");
    expect(exerciseLabel(tr, e("ar-1"), 2, HISTORY_NAMES)).toBe("Exercise 3"); // after-run item, training result
    expect(exerciseLabel(ar, e("ar-1"), 0, HISTORY_NAMES)).toBe("Sample stretch");
    expect(exerciseLabel(ar, e("ex-a"), 1, HISTORY_NAMES)).toBe("Exercise 2");
    expect(exerciseLabel(tr, e("ex-a"), 0, null)).toBe("Exercise 1");
    expect(exerciseLabel({ ...tr, programmeId: "other" }, e("ex-a"), 4, HISTORY_NAMES)).toBe("Exercise 5");
  });
});

describe("HistoryView rows", () => {
  const start = Date.UTC(2026, 11, 22, 7, 30); // Yesterday 07:30 London
  it("shows the date heading, name, start time, duration and Completed", () => {
    const nodes = view([res("r1", start)]);
    expect(nodes.filter((n) => n.type === "h3").map(textOf)).toEqual(["Yesterday"]);
    expect(textOf(byClass(nodes, "session-name")[0])).toBe("Day 1");
    const meta = textOf(byClass(nodes, "history-meta")[0]);
    expect(meta).toBe(`${clock(start)}, 20 min, Completed`);
    expect(byClass(nodes, "status-done")).toHaveLength(1);
  });
  it("gives the row button an aria-label built from the visible values, starting with the visible name", () => {
    const nodes = view([res("r1", start)]);
    const row = byClass(nodes, "history-row")[0];
    const label = `Day 1, ${clock(start)}, 20 min, Completed`;
    expect(row.props["aria-label"]).toBe(label);
    const visibleName = textOf(byClass(nodes, "session-name")[0]);
    expect(label.startsWith(visibleName)).toBe(true);
    expect(byClass(nodes, "visually-hidden")).toHaveLength(0);
  });
  it("shows Ended early without the done style", () => {
    const nodes = view([res("r1", start, { completed: false })]);
    expect(textOf(byClass(nodes, "history-meta")[0])).toBe(`${clock(start)}, 20 min, Ended early`);
    expect(byClass(nodes, "status-done")).toHaveLength(0);
    expect(byClass(nodes, "status-early").map(textOf)).toEqual(["Ended early"]);
  });
  it("marks Completed with status-done and not status-early", () => {
    expect(byClass(view([res("r1", start)]), "status-early")).toHaveLength(0);
  });
  it("uses generic names without a names file", () => {
    const nodes = view([res("r1", start, { sessionId: "x-abc" })], { names: null });
    expect(textOf(byClass(nodes, "session-name")[0])).toBe("Training session");
    const ar = view([after("r2", start)], { names: null, tab: "post_run" });
    expect(textOf(byClass(ar, "session-name")[0])).toBe("After-run routine");
  });
  it("names an after-run row from its session", () => {
    const ar = view([after("r2", start)], { tab: "post_run" });
    expect(textOf(byClass(ar, "session-name")[0])).toBe("Sample cool-down");
  });
  it("orders newest first within a day", () => {
    const nodes = view([res("early", start), res("late", start + 3 * 3_600_000)]);
    const ids = nodes.filter((n) => n.props["aria-controls"]).map((n) => n.props["aria-controls"]);
    expect(ids).toEqual(["history-late", "history-early"]);
  });
});

describe("tabs", () => {
  const t = Date.UTC(2026, 11, 22, 7, 30);
  const mixed = [res("tr", t), after("ar", t + MIN), res("legacy", t + 2 * MIN, { activity: undefined })];
  const rowIds = (nodes: Node[]) => nodes.filter((n) => n.props["aria-controls"]).map((n) => String(n.props["aria-controls"]));
  it("splits training from after-run, a missing activity being training", () => {
    expect(rowIds(view(mixed, { tab: "training" }))).toEqual(["history-legacy", "history-tr"]);
    expect(rowIds(view(mixed, { tab: "post_run" }))).toEqual(["history-ar"]);
  });
  it("marks the chosen tab with aria-pressed and reports a click", () => {
    const onTab = vi.fn();
    const nodes = view(mixed, { tab: "post_run", onTab });
    const btns = byClass(nodes, "seg-btn");
    expect(btns.map(textOf)).toEqual(["Training", "After-run"]);
    expect(btns.map((b) => b.props["aria-pressed"])).toEqual([false, true]);
    (btns[0].props.onClick as () => void)();
    expect(onTab).toHaveBeenCalledWith("training");
  });
  const HINT = 'In the app, go to Settings and turn on "Upload my results". Your sessions will then show here.';
  const empties = (nodes: Node[]) => textOf(byClass(nodes, "history-empty")[0]);
  const paras = (nodes: Node[]) => byClass(nodes, "history-empty")[0] && nodes.filter((n) => n.type === "p").map(textOf);
  it("no sessions at all and nothing more: tab line plus the hint, on both tabs", () => {
    expect(paras(view([], { tab: "training" }))).toEqual(["No training sessions yet.", HINT]);
    expect(paras(view([], { tab: "post_run" }))).toEqual(["No after-run sessions yet.", HINT]);
    expect(paras(view([], { hasMore: false }))).toEqual(["No training sessions yet.", HINT]);
  });
  it("the other tab has sessions: the tab line alone, no hint", () => {
    expect(paras(view([res("tr", t)], { tab: "post_run" }))).toEqual(["No after-run sessions yet."]);
    expect(paras(view([after("ar", t)], { tab: "training" }))).toEqual(["No training sessions yet."]);
  });
  it("empty tab with more to load: the load-more line only, and the Load more button", () => {
    const line = "None in your latest sessions. Load more to see older ones.";
    const a = view([after("ar", t)], { tab: "training", hasMore: true });
    expect(paras(a)).toEqual([line]);
    expect(byClass(a, "load-more")).toHaveLength(1);
    const b = view([], { tab: "post_run", hasMore: true });
    expect(paras(b)).toEqual([line]);
    expect(empties(b)).not.toContain("Upload my results");
  });
  it("empty tab with hasMore and truncated: the tab line, not the load-more line, and no button", () => {
    const a = view([after("ar", t)], { tab: "training", hasMore: true, truncated: true });
    expect(empties(a)).toContain("No training sessions yet.");
    expect(empties(a)).not.toContain("Load more");
    expect(byClass(a, "load-more")).toHaveLength(0);
    const b = view([res("tr", t)], { tab: "post_run", hasMore: true, truncated: true });
    expect(empties(b)).toBe("No after-run sessions yet.");
    expect(byClass(b, "load-more")).toHaveLength(0);
  });
  it("has no empty block when the tab has sessions", () => {
    expect(byClass(view([res("tr", t)]), "history-empty")).toHaveLength(0);
  });
});

describe("expanding", () => {
  const t = Date.UTC(2026, 11, 22, 7, 30);
  const full = res("id with space/1", t, {
    exercises: [
      { exerciseId: "ex-a", setsCompleted: 3, repsCompleted: 30, workSeconds: 125, skipped: false },
      { exerciseId: "ex-b", setsCompleted: 1, repsCompleted: 1, workSeconds: 1, skipped: true },
      { exerciseId: "nope", setsCompleted: 0, repsCompleted: 0, workSeconds: 60, skipped: false },
    ],
  });
  it("links aria-expanded, aria-controls and hidden", () => {
    for (const open of [false, true]) {
      const nodes = view([full], { expanded: new Set(open ? [full.resultId] : []) });
      const row = byClass(nodes, "history-row")[0];
      const panel = byClass(nodes, "history-panel")[0];
      expect(row.props["aria-expanded"]).toBe(open);
      expect(row.props["aria-controls"]).toBe(panel.props.id);
      expect(panel.props.hidden).toBe(!open);
    }
  });
  it("gives each row's panel a unique id, even for ids that differ only in odd characters", () => {
    const rs = ["a b", "a_b", "a.b"].map((id, i) => res(id, t + i * MIN));
    const ids = byClass(view(rs), "history-panel").map((p) => String(p.props.id));
    expect(new Set(ids).size).toBe(3);
    for (const id of ids) expect(id).toMatch(/^[A-Za-z0-9_-]+$/);
  });
  it("calls onToggle with the result id", () => {
    const onToggle = vi.fn();
    const row = byClass(view([full], { onToggle }), "history-row")[0];
    (row.props.onClick as () => void)();
    expect(onToggle).toHaveBeenCalledWith(full.resultId);
  });
  it("lists each exercise with sets, reps, work time and Skipped", () => {
    const nodes = view([full], { expanded: new Set([full.resultId]) });
    const lis = byClass(nodes, "history-exercise");
    expect(lis.map(textOf)).toEqual([
      "Sample squat3 sets, 30 reps, 2 min 5 s of work",
      "Sample bridge Skipped1 set, 1 rep, 1 s of work",
      "Exercise 31 min of work",
    ]);
  });
  it("shows no figures line when every figure is zero", () => {
    const zero = res("z", t, { exercises: [{ exerciseId: "ex-b", setsCompleted: 0, repsCompleted: 0, workSeconds: 0, skipped: true }] });
    const nodes = view([zero], { expanded: new Set(["z"]) });
    expect(byClass(nodes, "history-exercise").map(textOf)).toEqual(["Sample bridge Skipped"]);
    expect(byClass(nodes, "history-ex-figures")).toHaveLength(0);
    expect(byClass(nodes, "history-skipped").map(textOf)).toEqual(["Skipped"]);
  });
  it("says so when a result has no exercises", () => {
    const nodes = view([res("e", t)], { expanded: new Set(["e"]) });
    expect(textOf(byClass(nodes, "history-panel")[0])).toBe("No exercises recorded.");
  });
});

describe("Load more and truncation", () => {
  const t = Date.UTC(2026, 11, 22, 7, 30);
  it("shows Load more only when hasMore, and calls onLoadMore", () => {
    const onLoadMore = vi.fn();
    expect(byClass(view([res("a", t)], { onLoadMore }), "load-more")).toHaveLength(0);
    expect(byClass(view([res("a", t)], { onLoadMore, hasMore: false }), "load-more")).toHaveLength(0);
    const btn = byClass(view([res("a", t)], { onLoadMore, hasMore: true }), "load-more")[0];
    expect(textOf(btn)).toBe("Load more");
    expect(btn.props.type).toBe("button");
    (btn.props.onClick as () => void)();
    expect(onLoadMore).toHaveBeenCalledTimes(1);
  });
  it("does not throw without onLoadMore", () => {
    const btn = byClass(view([res("a", t)], { hasMore: true }), "load-more")[0];
    expect(() => (btn.props.onClick as () => void)()).not.toThrow();
  });
  const capped = "Showing your latest 5,000 sessions, training and after-run together. Older ones aren't shown.";
  const partial = "Some older sessions couldn't be loaded.";
  const notes = (nodes: Node[]) => byClass(nodes, "history-note").map(textOf);
  it("shows no note unless truncated", () => {
    expect(notes(view([res("a", t)]))).toEqual([]);
    expect(notes(view([res("a", t)], { hasMore: true }))).toEqual([]);
  });
  it("capped note when truncated with MAX_RESULTS results", () => {
    expect(MAX_RESULTS).toBe(5000);
    const many = Array.from({ length: MAX_RESULTS }, (_, i) => after(`a${i}`, t + i * 1000)); // after-run only, so the Training tab renders no rows
    expect(notes(view(many, { truncated: true }))).toEqual([capped]);
    expect(notes(view(many, { truncated: true, hasMore: true }))).toEqual([capped]);
  });
  it("the partial note when truncated with fewer than MAX_RESULTS results", () => {
    expect(notes(view([res("a", t)], { truncated: true }))).toEqual([partial]);
    const almost = Array.from({ length: MAX_RESULTS - 1 }, (_, i) => after(`a${i}`, t + i * 1000));
    expect(notes(view(almost, { truncated: true }))).toEqual([partial]);
  });
  it("the note sits above the switch", () => {
    const nodes = view([res("a", t)], { truncated: true });
    expect(nodes.findIndex((n) => String(n.props.class ?? "").includes("history-note"))).toBeLessThan(
      nodes.findIndex((n) => String(n.props.class ?? "").includes("segmented")),
    );
  });
  it("hides Load more when truncated, even with hasMore", () => {
    expect(byClass(view([res("a", t)], { hasMore: true, truncated: true }), "load-more")).toHaveLength(0);
    expect(byClass(view([res("a", t)], { hasMore: true, truncated: false }), "load-more")).toHaveLength(1);
  });
});

describe("privacy of the words", () => {
  it("no rendered text mentions pain, notes, weights or test scores, in any fixture, tab or state", () => {
    const banned = /\b(pain|notes?|weights?|test scores?)\b/i;
    for (const [name, f] of Object.entries(HISTORY_FIXTURES)) {
      for (const tab of ["training", "post_run"] as const) {
        const expanded = new Set(f.results.map((r) => r.resultId));
        for (const nodes of [view([...f.results], { ...f, tab }), view([...f.results], { ...f, tab, expanded })]) {
          const text = nodes.filter((n) => n.type === "#text").map((n) => n.text).join("|");
          expect(text, `${name}/${tab}`).not.toMatch(banned);
        }
      }
    }
  });
  it("emits no style attribute", () => {
    const f = HISTORY_FIXTURES.mixed;
    expect(view([...f.results], { ...f, expanded: new Set(f.results.map((r) => r.resultId)) }).filter((n) => "style" in n.props)).toHaveLength(0);
  });
});

describe("Load more states", () => {
  const button = (nodes: Node[]) => byClass(nodes, "load-more")[0];
  const status = (nodes: Node[]) => textOf(byClass(nodes, "load-more-status")[0]);
  it("shows Loading… with aria-disabled while loading, and ignores presses", () => {
    const onLoadMore = vi.fn();
    const nodes = view([res("tr", FIXTURE_NOW)], { hasMore: true, loadingMore: true, onLoadMore, loadMoreError: "x" });
    expect(textOf(button(nodes))).toBe("Loading…");
    expect(button(nodes).props["aria-disabled"]).toBe("true");
    expect(status(nodes)).toBe("Loading older sessions…");
    (button(nodes).props.onClick as () => void)();
    expect(onLoadMore).not.toHaveBeenCalled();
  });
  it("shows the failure text in a status line and keeps Load more", () => {
    const onLoadMore = vi.fn();
    const nodes = view([res("tr", FIXTURE_NOW)], { hasMore: true, onLoadMore, loadMoreError: "Older sessions couldn't be loaded." });
    expect(status(nodes)).toBe("Older sessions couldn't be loaded.");
    expect(byClass(nodes, "load-more-status")[0].props.role).toBe("status");
    expect(textOf(button(nodes))).toBe("Load more");
    expect(button(nodes).props["aria-disabled"]).toBeUndefined();
    (button(nodes).props.onClick as () => void)();
    expect(onLoadMore).toHaveBeenCalledTimes(1);
  });
  it("shows what the last Load more added, above the button, in a focusable status line", () => {
    const nodes = view([res("tr", FIXTURE_NOW)], { hasMore: true, loadMoreStatus: "Loaded 12 older sessions." });
    expect(status(nodes)).toBe("Loaded 12 older sessions.");
    expect(byClass(nodes, "load-more-status")[0].props.tabIndex).toBe(-1);
    expect(textOf(button(nodes))).toBe("Load more");
  });
  it("keeps the status line where the button was once nothing is left", () => {
    const nodes = view([res("tr", FIXTURE_NOW)], { hasMore: false, loadMoreStatus: "That's all your sessions." });
    expect(status(nodes)).toBe("That's all your sessions.");
    expect(byClass(nodes, "load-more-status")[0].props.role).toBe("status");
    expect(byClass(nodes, "load-more")).toHaveLength(0);
  });
  it("the error wins over the last success, and loading replaces both", () => {
    expect(status(view([res("tr", FIXTURE_NOW)], { hasMore: true, loadMoreStatus: "ok", loadMoreError: "bad" }))).toBe("bad");
    expect(status(view([res("tr", FIXTURE_NOW)], { hasMore: true, loadingMore: true, loadMoreStatus: "ok" }))).toBe("Loading older sessions…");
  });
  it("has no status line or button once reading stopped", () => {
    const nodes = view([res("tr", FIXTURE_NOW)], { hasMore: true, truncated: true, loadMoreError: "x" });
    expect(byClass(nodes, "load-more-status")).toHaveLength(0);
    expect(byClass(nodes, "load-more")).toHaveLength(0);
  });
});
