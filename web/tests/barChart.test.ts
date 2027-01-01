import { describe, expect, it } from "vitest";
import { h } from "preact";
import { BAR_BOX, BarChart, barRects, clean, labelShown, maxClean, niceScale, ticksClass, valueY, xLabelClass } from "../src/components/BarChart";
import type { Bar } from "../src/components/BarChart";
import { expand, textOf, walk } from "./vnode";

const box = BAR_BOX;
const nums = (o: unknown): number[] => (typeof o === "number" ? [o] : o && typeof o === "object" ? Object.values(o).flatMap(nums) : []);
const allFinite = (o: unknown) => nums(o).every(Number.isFinite);

describe("clean", () => {
  it("keeps finite positives, zeroes the rest", () => {
    expect([clean(3), clean(0), clean(-2), clean(NaN), clean(Infinity), clean(-Infinity)]).toEqual([3, 0, 0, 0, 0, 0]);
  });
});

describe("maxClean", () => {
  it("is the largest clean value, 0 for none, and copes with very long series", () => {
    expect(maxClean([])).toBe(0);
    expect(maxClean([3, NaN, Infinity, -4, 7])).toBe(7);
    expect(maxClean(Array.from({ length: 300_000 }, (_, i) => i))).toBe(299_999);
  });
});

describe("niceScale", () => {
  it("empty and all-zero data give 0..1", () => {
    expect(niceScale(0)).toEqual({ max: 1, step: 1, ticks: [0, 1] });
    expect(niceScale(Math.max(0, ...[]))).toEqual({ max: 1, step: 1, ticks: [0, 1] });
  });
  it("picks round steps that cover the data", () => {
    expect(niceScale(3)).toMatchObject({ max: 3, step: 1 });
    expect(niceScale(7)).toMatchObject({ max: 8, step: 2 });
    expect(niceScale(100)).toMatchObject({ max: 100, step: 25 });
    expect(niceScale(1).ticks).toEqual([0, 1]);
  });
  it("max covers the value and ticks start at 0", () => {
    for (const v of [0.5, 1, 2, 9, 13, 99, 101, 1234, 1e6, 1e9]) {
      const s = niceScale(v);
      expect(s.max).toBeGreaterThanOrEqual(v);
      expect(s.ticks[0]).toBe(0);
      expect(s.ticks.length).toBeGreaterThanOrEqual(2);
      expect(allFinite(s)).toBe(true);
    }
  });
  it("integer scales never use fractional steps", () => {
    for (const v of [1, 2, 3, 5, 0.3]) expect(Number.isInteger(niceScale(v).step)).toBe(true);
  });
  it("NaN, Infinity and negatives act as zero", () => {
    for (const v of [NaN, Infinity, -Infinity, -5]) expect(niceScale(v)).toEqual({ max: 1, step: 1, ticks: [0, 1] });
  });
  it("very large values stay finite and bounded", () => {
    for (const v of [1e9, 1e300, Number.MAX_VALUE]) {
      const s = niceScale(v);
      expect(allFinite(s)).toBe(true);
      expect(s.max).toBeGreaterThanOrEqual(v);
      expect(s.ticks.length).toBeLessThanOrEqual(41);
    }
  });
  it("tolerates odd tick targets", () => {
    for (const t of [0, -3, 2.7]) expect(allFinite(niceScale(10, t))).toBe(true);
  });
});

describe("valueY and barRects", () => {
  it("maps 0 to the baseline and max to the top, clamping beyond", () => {
    const base = box.height - box.bottom;
    expect(valueY(0, 10, box)).toBe(base);
    expect(valueY(10, 10, box)).toBe(box.top);
    expect(valueY(50, 10, box)).toBe(box.top);
    expect(valueY(-5, 10, box)).toBe(base);
    expect(valueY(NaN, 10, box)).toBe(base);
    expect(valueY(5, 0, box)).toBe(base);
  });
  it("no values, no rects", () => expect(barRects([], 1, box)).toEqual([]));
  it("one week gives one centred bar inside the plot", () => {
    const [r] = barRects([5], 5, box);
    const mid = box.left + (box.width - box.left - box.right) / 2;
    expect(r.x + r.width / 2).toBeCloseTo(mid);
    expect(r.y).toBe(box.top);
  });
  it("all zeros give zero-height bars at the baseline", () => {
    for (const r of barRects([0, 0, 0], 1, box)) expect(r.height).toBe(0);
  });
  it("12 bars stay inside the plot, in order, never overlapping", () => {
    const rects = barRects(Array.from({ length: 12 }, (_, i) => i), 11, box);
    expect(rects).toHaveLength(12);
    for (let i = 0; i < 12; i++) {
      expect(rects[i].x).toBeGreaterThanOrEqual(box.left);
      expect(rects[i].x + rects[i].width).toBeLessThanOrEqual(box.width - box.right + 1e-9);
      expect(rects[i].height).toBeGreaterThanOrEqual(0);
      if (i > 0) expect(rects[i].x).toBeGreaterThanOrEqual(rects[i - 1].x + rects[i - 1].width);
    }
  });
  it("hostile values produce no NaN or Infinity geometry", () => {
    const vals = [NaN, Infinity, -Infinity, 1e9, Number.MAX_VALUE, -1, 0];
    for (const max of [1, niceScale(Number.MAX_VALUE).max, 1e9, 0]) expect(allFinite(barRects(vals, max, box))).toBe(true);
  });
});

describe("labelShown", () => {
  it("shows at most `most` labels and always the newest", () => {
    for (const n of [1, 2, 4, 5, 12, 40]) {
      const shown = Array.from({ length: n }, (_, i) => labelShown(i, n, 4)).filter(Boolean).length;
      expect(shown).toBeGreaterThanOrEqual(1);
      expect(shown).toBeLessThanOrEqual(Math.min(n, 4));
      expect(labelShown(n - 1, n, 4)).toBe(true);
    }
  });
});

describe("ticksClass and xLabelClass", () => {
  it("names a tick-count class from 2 to 6 for every scale niceScale makes", () => {
    for (const v of [0, 1, 2, 3, 7, 9, 48, 1e9, Number.MAX_VALUE]) expect(ticksClass(niceScale(v).ticks.length)).toMatch(/^chart-ticks-[2-6]$/);
    expect([0, 2, 5, 9].map(ticksClass)).toEqual(["chart-ticks-2", "chart-ticks-2", "chart-ticks-5", "chart-ticks-6"]);
  });
  it("marks the first, middle and last shown labels; a single label is the last", () => {
    expect([0, 1, 2, 3].map((r) => xLabelClass(r, 4))).toEqual(["chart-x-first", "chart-x-mid", "chart-x-mid", "chart-x-last"]);
    expect(xLabelClass(0, 1)).toBe("chart-x-last");
  });
});

describe("BarChart render", () => {
  const bars: Bar[] = Array.from({ length: 12 }, (_, i) => ({ key: `w${i}`, label: `${i + 1} Jan`, fullLabel: `${i + 1} Jan 2026`, value: i % 3 }));
  const nodes = (b: Bar[]) => walk({ type: "#r", props: {}, kids: expand(h(BarChart, { id: "t", caption: "Sessions per week", unit: "Sessions", rowHeading: "Week starting", xTitle: "Week starting Monday", bars: b })), text: "" });
  it("is a figure with a caption, a hidden SVG and a table row per bar", () => {
    const n = nodes(bars);
    expect(n.some((x) => x.type === "figcaption" && textOf(x) === "Sessions per week")).toBe(true);
    expect(n.find((x) => x.type === "svg")!.props["aria-hidden"]).toBe("true");
    expect(n.filter((x) => x.type === "tbody")[0].kids).toHaveLength(12);
    expect(n.filter((x) => x.type === "rect")).toHaveLength(8); // value 0 bars are not drawn
    expect(n.filter((x) => x.type === "th" && x.props.scope === "col").map(textOf)).toEqual(["Week starting", "Sessions"]);
    expect(n.find((x) => x.type === "table")!.props["aria-labelledby"]).toBe("t-caption");
    expect(n.find((x) => x.type === "figcaption")!.props.id).toBe("t-caption");
    expect(n.some((x) => x.type === "caption")).toBe(false);
  });
  it("labels the value axis, at most 4 weeks including the newest, and the x axis, all in HTML", () => {
    const n = nodes(bars);
    const cls = (c: string) => n.find((x) => String(x.props.class ?? "").split(" ").includes(c))!;
    expect(textOf(cls("chart-unit"))).toBe("Sessions");
    expect(cls("chart-y").kids.map(textOf)).toEqual(["0", "1", "2"]);
    const x = cls("chart-x").kids.map(textOf);
    expect(x).toHaveLength(12); // one cell per bar, so labels sit under their bars
    expect(x.filter(Boolean)).toEqual(["3 Jan", "6 Jan", "9 Jan", "12 Jan"]);
    expect(cls("chart-x").kids.filter((k) => textOf(k)).map((k) => k.props.class)).toEqual(["chart-x-first", "chart-x-mid", "chart-x-mid", "chart-x-last"]);
    expect(cls("chart-plot").props.class).toBe("chart-plot chart-ticks-3");
    expect(n.find((x) => x.type === "svg")!.props.preserveAspectRatio).toBe("none");
    expect(textOf(cls("chart-x-title"))).toBe("Week starting Monday");
    expect(cls("chart-plot").props["aria-hidden"]).toBe("true");
    expect(n.some((x) => x.type === "text")).toBe(false);
  });
  it("empty bars render without NaN and without style attributes", () => {
    const n = nodes([]);
    expect(allFinite(n.map((x) => x.props))).toBe(true);
    expect(n.some((x) => "style" in x.props)).toBe(false);
  });
  it("huge values render finite geometry", () => {
    const n = nodes(bars.map((b) => ({ ...b, value: Number.MAX_VALUE })));
    expect(allFinite(n.filter((x) => x.type === "rect").map((x) => x.props))).toBe(true);
    expect(allFinite(n.filter((x) => x.type === "line").map((x) => x.props))).toBe(true);
  });
});
