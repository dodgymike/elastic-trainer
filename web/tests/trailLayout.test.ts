import { describe, expect, it } from "vitest";
import {
  PAGE_H, PAGE_W, TREES, dayState, firstOpen, markerRadius, nearest, neighbourPx, positions, stateText,
} from "../src/components/trailLayout";
import type { TrailProgramme } from "../src/components/trailLayout";

// Ported from TrailLayoutTest.kt with the same invented fixtures and expected values.
// Not ported: mapNeverUsesSelectedOrToggleSemantics (greps Kotlin; the web map has no selection) and generatedProgrammeLaysOutEveryDay (needs the local handover programme).
const fixture = (weeks: number, days = 7): TrailProgramme => ({
  weeks: Array.from({ length: weeks }, (_, w) => ({
    days: Array.from({ length: days }, (_, d) => ({ index: w * days + d, restDay: d === days - 1 })),
  })),
});
const allIdx = (p: TrailProgramme) => p.weeks.flatMap((w) => w.days.map((d) => d.index));
const hyp = Math.hypot;

function check(p: TrailProgramme) {
  const pos = positions(p);
  expect(pos.length).toBe(allIdx(p).length);
  expect(pos.map((x) => x.index)).toEqual(allIdx(p));
  for (const q of pos) {
    expect(q.x).toBeGreaterThanOrEqual(0);
    expect(q.x).toBeLessThanOrEqual(1);
    expect(q.y).toBeGreaterThanOrEqual(0);
    expect(q.y).toBeLessThanOrEqual(1);
  }
  for (let a = 0; a + 1 < p.weeks.length; a++) {
    const ya = pos.filter((q) => q.week === a).map((q) => q.y);
    const yb = pos.filter((q) => q.week === a + 1).map((q) => q.y);
    expect(Math.max(...ya)).toBeLessThan(Math.min(...yb));
  }
  p.weeks.forEach((_, w) => {
    const xs = pos.filter((q) => q.week === w).map((q) => q.x);
    const sorted = [...xs].sort((a, b) => a - b);
    expect(xs).toEqual(w % 2 === 0 ? sorted : sorted.reverse());
  });
  const r = markerRadius(p);
  expect(r).toBeGreaterThan(0);
  for (let i = 0; i < pos.length; i++)
    for (let j = i + 1; j < pos.length; j++) {
      const d = hyp((pos[i].x - pos[j].x) * PAGE_W, (pos[i].y - pos[j].y) * PAGE_H);
      expect(d, `markers ${i} and ${j} overlap`).toBeGreaterThanOrEqual(2 * r - 1e-9);
    }
}

describe("trail layout (port of TrailLayoutTest.kt)", () => {
  it("seven-day weeks are at least 40 units apart on a 380 wide map", () => {
    const pos = positions(fixture(4));
    const dp = 380;
    for (let i = 0; i + 1 < pos.length; i++) {
      const [a, b] = [pos[i], pos[i + 1]];
      if (a.week !== b.week) continue;
      expect(hyp((b.x - a.x) * dp, ((b.y - a.y) * dp * PAGE_H) / PAGE_W)).toBeGreaterThanOrEqual(40 - 1e-6);
    }
    expect(markerRadius(fixture(4))).toBeCloseTo(14, 5);
  });

  it("counts, bounds and order for other shapes", () => {
    check(fixture(4)); check(fixture(1)); check(fixture(2)); check(fixture(6, 5)); check(fixture(3, 1));
  });

  it("many weeks and long weeks never overlap", () => {
    check(fixture(12)); check(fixture(4, 10)); check(fixture(10, 10));
  });

  it("week boundaries are right", () => {
    const pos = positions(fixture(4));
    pos.forEach((p, i) => {
      expect(p.week).toBe(Math.floor(i / 7));
      expect(p.dayInWeek).toBe(i % 7);
    });
    expect(Math.abs(pos[6].x - pos[7].x)).toBeLessThanOrEqual(0.2);
    expect(pos[7].x).toBeGreaterThan(pos[13].x);
  });

  it("matches absolute values worked out by hand from TrailLayout.kt (4 weeks x 7 days)", () => {
    const pos = positions(fixture(4));
    // Week 0: left 110, y = 112 + (0-3)*slope 4 = 100. Week 1 runs right to left, so day 0 is at right(1) = 535.
    expect(pos[0].x).toBeCloseTo(110 / 620, 9);
    expect(pos[0].y).toBeCloseTo(100 / 430, 9);
    expect(pos[7].x).toBeCloseTo(535 / 620, 9);
    // Week 3 runs right to left, so its last day is at left(3) = 35; y = 372 + (6-3)*4 = 384.
    expect(pos[27].x).toBeCloseTo(35 / 620, 9);
    expect(pos[27].y).toBeCloseTo(384 / 430, 9);
  });

  it("marker radius for 12 weeks is the row limit from the formula", () => {
    const gap = 260 / 11, slope = (0.3 * gap) / 6; // slope 1.18 < 4
    expect(markerRadius(fixture(12))).toBeCloseTo((gap - slope * 6) / 2.4, 9); // about 6.894
    expect(markerRadius(fixture(12))).toBeCloseTo(6.894, 3);
  });

  it("empty programme has no positions", () => {
    expect(positions(fixture(0))).toEqual([]);
    expect(firstOpen(fixture(0), new Set())).toBeNull();
  });

  it("tap reach is measured in pixels", () => {
    const pos = positions(fixture(4));
    const w = 1140, h = (w * PAGE_H) / PAGE_W, dp = 3;
    const d = pos[10];
    const px = d.x * w, py = d.y * h;
    expect(nearest(pos, px, py - 20 * dp, w, h, 24 * dp)?.index).toBe(10);
    expect(nearest(pos, px + 20 * dp, py, w, h, 24 * dp)?.index).toBe(10);
    expect(nearest(pos, 0, 0, w, h, 24 * dp)).toBeNull();
  });

  it("touch nodes are clamped to neighbour spacing", () => {
    const pos = positions(fixture(4));
    const w = 1140, h = (w * PAGE_H) / PAGE_W;
    const near = neighbourPx(pos, w, h);
    expect(near.length).toBe(pos.length);
    expect(near.every((n) => n >= 40 * 3 - 1)).toBe(true);
  });

  it("first open is the rider's day", () => {
    const p = fixture(2);
    expect(firstOpen(p, new Set())).toBe(0);
    expect(firstOpen(p, new Set([0, 1, 2, 5]))).toBe(3);
    expect(firstOpen(p, new Set(allIdx(p)))).toBe(13);
  });

  it("selected day state text starts with Selected", () => {
    const t = "Today, %1$s", sel = "Selected, %1$s";
    expect(stateText("Done", false, true, t, sel)).toBe("Selected, Done");
    expect(stateText("Not done yet", true, true, t, sel)).toBe("Selected, Today, Not done yet");
    expect(stateText("Done", true, false, t, sel)).toBe("Today, Done");
    expect(stateText("Rest day", false, false, t, sel)).toBe("Rest day");
  });

  it("no tree sits on a day marker", () => {
    const p = fixture(4);
    const r = markerRadius(p);
    for (const d of positions(p)) {
      const dx = d.x * PAGE_W, dy = d.y * PAGE_H;
      for (const [tx, ty] of TREES)
        for (const y of [ty, ty - 13, ty - 26])
          expect(hyp(tx - dx, y - dy), `tree (${tx},${ty}) near day ${d.index}`).toBeGreaterThanOrEqual(r + 4);
    }
  });

  it("day state order", () => {
    expect(dayState(true, true)).toBe("Done");
    expect(dayState(false, true)).toBe("Rest");
    expect(dayState(false, false)).toBe("NotDone");
  });
});
