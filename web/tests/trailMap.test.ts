import { describe, expect, it } from "vitest";
import { h } from "preact";
import type { VNode } from "preact";
import { TrailMap } from "../src/components/TrailMap";
import type { TrailProgramme } from "../src/components/trailLayout";

// No DOM library is installed, so expand the vnode tree (function components included) and inspect it.
type Node = { type: string; props: Record<string, unknown>; kids: Node[]; text: string };

function expand(v: unknown): Node[] {
  if (v === null || v === undefined || typeof v === "boolean") return [];
  if (typeof v === "string" || typeof v === "number") return [{ type: "#text", props: {}, kids: [], text: String(v) }];
  if (Array.isArray(v)) return v.flatMap(expand);
  const n = v as VNode<Record<string, unknown>>;
  if (typeof n.type === "function") return expand((n.type as (p: unknown) => unknown)(n.props));
  const { children, ...rest } = n.props as Record<string, unknown>;
  return [{ type: n.type as string, props: rest, kids: expand(children), text: "" }];
}
const walk = (n: Node, out: Node[] = []): Node[] => (out.push(n), n.kids.forEach((k) => walk(k, out)), out);
const textOf = (n: Node): string => (n.type === "#text" ? n.text : n.kids.map(textOf).join(""));

const programme: TrailProgramme = {
  weeks: Array.from({ length: 4 }, (_, w) => ({
    days: Array.from({ length: 7 }, (_, d) => ({ index: w * 7 + d, restDay: d === 6 })),
  })),
};
const done = new Set(Array.from({ length: 12 }, (_, i) => i));
const all = () => walk(expand(h(TrailMap, { programme, done }))[0]);

describe("TrailMap", () => {
  it("names the map with the done count", () => {
    const svg = all().find((n) => n.type === "svg")!;
    expect(svg.props.role).toBe("img");
    expect(String(svg.props["aria-label"])).toContain("12 of 28 days done");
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
    expect(textOf(dayItems[0])).toBe("Week 1, day 1: Done");
  });

  it("the rider's day reads Next up, never Today", () => {
    const items = all().filter((n) => n.type === "li").map(textOf).filter((t) => /^Week \d+, day/.test(t));
    // Days 0-11 are done, so index 12 (week 2, day 6) is the rider's day.
    expect(items).toContain("Week 2, day 6: Next up");
    expect(items.filter((t) => t.includes("Next up")).length).toBe(1);
    expect(items.some((t) => t.includes("Today"))).toBe(false);
    expect(items).toContain("Week 2, day 7: Rest day");
  });

  it("with every day done there is no Next up", () => {
    const every = new Set(Array.from({ length: 28 }, (_, i) => i));
    const items = walk(expand(h(TrailMap, { programme, done: every }))[0]).filter((n) => n.type === "li").map(textOf).filter((t) => /^Week \d+, day/.test(t));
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
