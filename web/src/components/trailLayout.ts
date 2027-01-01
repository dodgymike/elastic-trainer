/**
 * Pure port of the app's TrailLayout.kt: the trail map's layout, one traverse per week zig-zagging down the mountain.
 * Keep in step with the Kotlin source. No DOM here.
 */

/** The minimum a layout needs from a programme: weeks of days, each day with its programme-wide index. */
export interface TrailDay {
  index: number;
  restDay?: boolean;
}
export interface TrailProgramme {
  weeks: { days: TrailDay[] }[];
}

/** One day's marker position in the unit box (0..1 both ways, y down). */
export interface DayPos {
  index: number;
  week: number;
  dayInWeek: number;
  x: number;
  y: number;
}

/** What a day's marker says: done wins, then rest day, else not done yet. */
export type DayState = "Done" | "Rest" | "NotDone";

/** The page's drawing space; positions are divided by it to land in the unit box. */
export const PAGE_W = 620;
export const PAGE_H = 430;
export const MAX_MARKER_RADIUS = 14;

/** Tree bases in page units, kept clear of the week rows. */
export const TREES: [number, number][] = [[14, 430], [34, 430], [580, 430], [600, 430]];

const TOP_Y = 112;
const BOTTOM_Y = 372;

const gap = (weeks: number) => (weeks <= 1 ? BOTTOM_Y - TOP_Y : (BOTTOM_Y - TOP_Y) / (weeks - 1));
const slope = (weeks: number, days: number) => (days <= 1 ? 0 : Math.min(4, (0.3 * gap(weeks)) / (days - 1)));
const left = (week: number, weeks: number) => 110 - 75 * (weeks <= 1 ? 0 : week / (weeks - 1));
const right = (week: number, weeks: number) => 510 + 75 * (weeks <= 1 ? 0 : week / (weeks - 1));

/** All days in week order, as Programme.days. */
export function allDays(programme: TrailProgramme): TrailDay[] {
  return programme.weeks.flatMap((w) => w.days);
}

export function positions(programme: TrailProgramme): DayPos[] {
  const n = programme.weeks.length;
  return programme.weeks.flatMap((week, w) => {
    const a = left(w, n);
    const b = right(w, n);
    const y = n <= 1 ? 112 : TOP_Y + ((BOTTOM_Y - TOP_Y) * w) / (n - 1);
    const m = week.days.length;
    const sl = slope(n, m);
    return week.days.map((day, d) => {
      const t0 = m <= 1 ? 0 : d / (m - 1);
      const t = w % 2 === 1 ? 1 - t0 : t0;
      return { index: day.index, week: w, dayInWeek: d, x: (a + (b - a) * t) / PAGE_W, y: (y + (d - (m - 1) / 2) * sl) / PAGE_H };
    });
  });
}

/** Marker radius in page units: 14, shrunk so neighbours along a row and rows below never touch. */
export function markerRadius(programme: TrailProgramme): number {
  const n = programme.weeks.length;
  if (n === 0) return MAX_MARKER_RADIUS;
  const m = Math.max(...programme.weeks.map((w) => w.days.length));
  const step = m <= 1 ? Number.MAX_VALUE : (right(0, n) - left(0, n)) / (m - 1);
  const rows = n <= 1 ? Number.MAX_VALUE : (gap(n) - slope(n, m) * (m - 1)) / 2.4;
  return Math.min(MAX_MARKER_RADIUS, step * 0.42, rows);
}

/** The first day not in [done]; the last day when all are done; null for no days. Where the rider stands. */
export function firstOpen(programme: TrailProgramme, done: ReadonlySet<number>): number | null {
  const days = allDays(programme);
  const open = days.find((d) => !done.has(d.index));
  if (open) return open.index;
  return days.length > 0 ? days[days.length - 1].index : null;
}

export function dayState(done: boolean, rest: boolean): DayState {
  return done ? "Done" : rest ? "Rest" : "NotDone";
}

/** The day whose centre is nearest a point, within [maxPx], measured in pixels on a widthPx x heightPx map. */
export function nearest(pos: DayPos[], xPx: number, yPx: number, widthPx: number, heightPx: number, maxPx: number): DayPos | null {
  const d = (p: DayPos) => Math.hypot(p.x * widthPx - xPx, p.y * heightPx - yPx);
  let best: DayPos | null = null;
  for (const p of pos) if (best === null || d(p) < d(best)) best = p;
  return best !== null && d(best) <= maxPx ? best : null;
}

/** Distance from each day to its nearest neighbour in px. */
export function neighbourPx(pos: DayPos[], widthPx: number, heightPx: number): number[] {
  return pos.map((p) => {
    let min = Number.MAX_VALUE;
    for (const o of pos) if (o !== p) min = Math.min(min, Math.hypot((o.x - p.x) * widthPx, (o.y - p.y) * heightPx));
    return min;
  });
}

/** Spoken state of a day, with "Today, " on the rider's day and "Selected, " in front when selected. Formats use %1$s. */
export function stateText(base: string, today: boolean, selected: boolean, todayFormat: string, selectedFormat: string): string {
  const t = today ? todayFormat.replace("%1$s", () => base) : base;
  return selected ? selectedFormat.replace("%1$s", () => t) : t;
}
