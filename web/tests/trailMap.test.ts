import { describe, expect, it } from "vitest";
import { h } from "preact";
import { TrailMap } from "../src/components/TrailMap";
import type { TrailProgramme } from "../src/components/trailLayout";
import { expand, textOf, walk } from "./vnode";
import type { Node } from "./vnode";

const programme: TrailProgramme = {
  weeks: Array.from({ length: 4 }, (_, w) => ({
    days: Array.from({ length: 7 }, (_, d) => ({ index: w * 7 + d, restDay: d === 6 })),
  })),
};
const done = new Set(Array.from({ length: 12 }, (_, i) => i));
const all = () => walk(expand(h(TrailMap, { programme, done }))[0]);

/** Each day item's text, prefixed with its week ("Week 2, day 6: Next up") so days in different weeks differ. */
const dayTexts = (nodes: Node[]) => {
  const outer = nodes.find((n) => n.type === "ul")!;
  return outer.kids.filter((k) => k.type === "li").flatMap((w, i) =>
    w.kids.filter((k) => k.type === "ul").flatMap((u) => u.kids.filter((k) => k.type === "li"))
      .map((d) => `Week ${i + 1}, ${textOf(d).replace(/^Day/, "day")}`));
};

describe("TrailMap", () => {
  it("names the map without the count (the visible text carries it)", () => {
    const svg = all().find((n) => n.type === "svg")!;
    expect(svg.props.role).toBe("img");
    expect(svg.props["aria-label"]).toBe("Trail map");
  });

  it("lists the days week by week", () => {
    const nodes = all();
    const outer = nodes.find((n) => n.type === "ul")!;
    expect(outer.props.class).toBe("visually-hidden");
    expect(outer.props["aria-label"]).toBe("Days, week by week");
    const weeks = outer.kids.filter((k) => k.type === "li");
    expect(weeks.length).toBe(4);
    const dayItems = weeks.flatMap((w) => w.kids.filter((k) => k.type === "ul").flatMap((u) => u.kids.filter((k) => k.type === "li")));
    expect(dayItems.length).toBe(28);
    const own = (w: Node) => w.kids.filter((k) => k.type === "#text").map(textOf).join("");
    expect(weeks.map(own)).toEqual([
      "Week 1: 7 of 7 days done", "Week 2: 5 of 7 days done", "Week 3: 0 of 7 days done", "Week 4: 0 of 7 days done",
    ]);
    expect(textOf(dayItems[0])).toBe("Day 1: Done");
    expect(textOf(dayItems[7])).toBe("Day 1: Done");
  });

  it("the rider's day reads Next up, never Today", () => {
    const items = dayTexts(all());
    // Days 0-11 are done, so index 12 (week 2, day 6) is the rider's day.
    expect(items).toContain("Week 2, day 6: Next up");
    expect(items.filter((t) => t.includes("Next up")).length).toBe(1);
    expect(items.some((t) => t.includes("Today"))).toBe(false);
    expect(items).toContain("Week 2, day 7: Rest day");
  });

  it("with every day done there is no Next up", () => {
    const every = new Set(Array.from({ length: 28 }, (_, i) => i));
    const items = dayTexts(walk(expand(h(TrailMap, { programme, done: every }))[0]));
    expect(items.some((t) => t.includes("Next up") || t.includes("Today"))).toBe(false);
    expect(items).toContain("Week 4, day 7: Done");
  });

  it("emits no style attribute anywhere", () => {
    expect(all().filter((n) => "style" in n.props).length).toBe(0);
  });

  it("draws one tick per done day, and one rider", () => {
    const nodes = all();
    expect(nodes.filter((n) => n.props.class === "trail-tick").length).toBe(done.size);
    expect(nodes.filter((n) => n.props.class === "trail-rider").length).toBe(1);
  });
});
