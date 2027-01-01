import { describe, expect, it } from "vitest";
import { h } from "preact";
import { Sparkline, TREND_BOX, TrendChart, axisIndexes, pointsAttr, sparkPoints, trendPoints } from "../src/components/Sparkline";
import { niceScale } from "../src/components/BarChart";
import { expand, textOf, walk } from "./vnode";

const nums = (o: unknown): number[] => (typeof o === "number" ? [o] : o && typeof o === "object" ? Object.values(o).flatMap(nums) : []);
const allFinite = (o: unknown) => nums(o).every(Number.isFinite);
const root = (v: unknown) => walk({ type: "#r", props: {}, kids: expand(v), text: "" });

describe("sparkPoints", () => {
  it("empty gives nothing; one value sits centred", () => {
    expect(sparkPoints([], 96, 28)).toEqual([]);
    expect(sparkPoints([5], 96, 28)).toEqual([{ x: 48, y: 14 }]);
  });
  it("a flat series sits mid-height; all zeros too", () => {
    for (const p of sparkPoints([4, 4, 4], 96, 28)) expect(p.y).toBe(14);
    for (const p of sparkPoints([0, 0], 96, 28)) expect(p.y).toBe(14);
  });
  it("rises as higher points (smaller y), inside the padding", () => {
    const [a, b, c] = sparkPoints([1, 5, 9], 96, 28, 3);
    expect(a).toEqual({ x: 3, y: 25 });
    expect(c).toEqual({ x: 93, y: 3 });
    expect(b.y).toBeLessThan(a.y);
    expect(b.y).toBeGreaterThan(c.y);
  });
  it("hostile values never give NaN or Infinity", () => {
    for (const v of [[NaN, 1, 2], [Infinity, 1], [1e9, 0], [Number.MAX_VALUE, 0, Number.MAX_VALUE], [-1, -2], [Number.MAX_VALUE, -Number.MAX_VALUE]]) {
      expect(allFinite(sparkPoints(v, 96, 28))).toBe(true);
    }
  });
});

describe("trendPoints", () => {
  it("no values, no points; one value is mid-plot", () => {
    expect(trendPoints([], 1, TREND_BOX)).toEqual([]);
    const [p] = trendPoints([3], 4, TREND_BOX);
    expect(p.x).toBe(TREND_BOX.left + (TREND_BOX.width - TREND_BOX.left - TREND_BOX.right) / 2);
  });
  it("spans the plot width, first at left and last at right", () => {
    const pts = trendPoints([1, 2, 3], 4, TREND_BOX);
    expect(pts[0].x).toBe(TREND_BOX.left);
    expect(pts[2].x).toBe(TREND_BOX.width - TREND_BOX.right);
  });
  it("hostile values give finite points", () => {
    const max = niceScale(Number.MAX_VALUE).max;
    expect(allFinite(trendPoints([NaN, Infinity, -1, 1e9, Number.MAX_VALUE], max, TREND_BOX))).toBe(true);
  });
});

describe("axisIndexes and pointsAttr", () => {
  it("first and last, plus the exact middle for odd lengths", () => {
    expect(axisIndexes(0)).toEqual([]);
    expect(axisIndexes(1)).toEqual([0]);
    expect(axisIndexes(2)).toEqual([0, 1]);
    expect(axisIndexes(3)).toEqual([0, 1, 2]);
    expect(axisIndexes(8)).toEqual([0, 7]);
    expect(axisIndexes(9)).toEqual([0, 4, 8]);
    expect(axisIndexes(1000)).toEqual([0, 999]);
  });
  it("formats points with two decimals", () => {
    expect(pointsAttr([{ x: 1.2345, y: 2 }, { x: 3, y: 4.5 }])).toBe("1.23,2 3,4.5");
    expect(pointsAttr([])).toBe("");
  });
});

describe("Sparkline and TrendChart render", () => {
  it("a sparkline is an image with the given label; one value has a dot and no line", () => {
    const n = root(h(Sparkline, { values: [7], label: "7 reps, done once" }));
    const svg = n.find((x) => x.type === "svg")!;
    expect(svg.props.role).toBe("img");
    expect(svg.props["aria-label"]).toBe("7 reps, done once");
    expect(n.some((x) => x.type === "polyline")).toBe(false);
    expect(n.filter((x) => x.type === "circle")).toHaveLength(1);
  });
  it("without a label a sparkline is decoration, hidden from screen readers", () => {
    const svg = root(h(Sparkline, { values: [1, 2] })).find((x) => x.type === "svg")!;
    expect(svg.props["aria-hidden"]).toBe("true");
    expect(svg.props.role).toBeUndefined();
    expect(svg.props["aria-label"]).toBeUndefined();
  });
  it("a very long series does not overflow the call stack", () => {
    expect(sparkPoints(Array.from({ length: 300_000 }, (_, i) => i), 96, 28)).toHaveLength(300_000);
  });
  it("an empty sparkline draws nothing and has no NaN", () => {
    const n = root(h(Sparkline, { values: [], label: "none" }));
    expect(n.filter((x) => x.type === "circle" || x.type === "polyline")).toHaveLength(0);
  });
  it("a trend chart is hidden from screen readers, has axis labels and the first and last dates", () => {
    const data = Array.from({ length: 6 }, (_, i) => ({ key: `k${i}`, label: `${i + 1} Feb`, value: i * 10 }));
    const n = root(h(TrendChart, { caption: "Reps each session", unit: "Reps", data }));
    expect(n.find((x) => x.type === "svg")!.props["aria-hidden"]).toBe("true");
    const cls = (c: string) => n.find((x) => String(x.props.class ?? "").split(" ").includes(c))!;
    expect(textOf(cls("chart-unit"))).toBe("Reps");
    expect(cls("chart-x").kids.map(textOf)).toEqual(["1 Feb", "6 Feb"]);
    expect(n.some((x) => x.type === "text")).toBe(false);
    expect(textOf(cls("chart-note"))).toBe("One dot per session, oldest on the left. Dots are evenly spaced, not by date.");
    expect(n.filter((x) => x.props.class === "chart-point")).toHaveLength(6);
    expect(n.filter((x) => x.type === "circle")).toHaveLength(0); // round-capped lines, so dots stay round when the plot stretches
    expect(n.some((x) => "style" in x.props)).toBe(false);
  });
  it("drops the per-point dots beyond 40 points; one point has no line", () => {
    const many = Array.from({ length: 41 }, (_, i) => ({ key: `k${i}`, label: `${i}`, value: i }));
    expect(root(h(TrendChart, { caption: "c", unit: "u", data: many })).filter((x) => x.props.class === "chart-point")).toHaveLength(0);
    expect(root(h(TrendChart, { caption: "c", unit: "u", data: [many[0]] })).some((x) => x.type === "polyline")).toBe(false);
  });
  it("hostile values render finite geometry", () => {
    const data = [NaN, Infinity, 1e9, Number.MAX_VALUE].map((value, i) => ({ key: `k${i}`, label: `${i}`, value }));
    const n = root(h(TrendChart, { caption: "c", unit: "u", data }));
    expect(allFinite(n.filter((x) => x.type !== "#text").map((x) => x.props))).toBe(true);
    expect(n.find((x) => x.type === "polyline")!.props.points).not.toMatch(/NaN|Infinity/);
  });
});
