import type { Activity, UploadedResult } from "../api/types";
import { activityOf } from "./activity";
import { isoWeekOf, isoWeekOfIndex } from "./calendar";

export interface WeekOptions {
  /** IANA zone; the caller passes Intl.DateTimeFormat().resolvedOptions().timeZone. */
  timeZone: string;
  activity: Activity;
}

export interface WeekTotal {
  weekKey: string; // "2026-W53"
  monday: string; // local Monday, "YYYY-MM-DD"
  weekIndex: number;
  sessions: number;
  activeSeconds: number;
  activeMinutes: number; // rounded to the nearest whole minute
}

export interface WeeklyTotalsOptions extends WeekOptions {
  /** Fill weeks with no sessions between the first week and the last (or `now`'s week if later). */
  fillGaps?: boolean;
  now?: number;
}

/** Sessions (one per resultId) and active time per ISO week of startedAtEpochMs, oldest week first. */
export function weeklyTotals(results: readonly UploadedResult[], opts: WeeklyTotalsOptions): WeekTotal[] {
  const byIndex = new Map<number, WeekTotal>();
  for (const r of results) {
    if (activityOf(r) !== opts.activity) continue;
    const w = isoWeekOf(r.startedAtEpochMs, opts.timeZone);
    let t = byIndex.get(w.index);
    if (!t) {
      t = { weekKey: w.key, monday: w.monday, weekIndex: w.index, sessions: 0, activeSeconds: 0, activeMinutes: 0 };
      byIndex.set(w.index, t);
    }
    t.sessions += 1;
    t.activeSeconds += r.activeSeconds;
  }
  if (opts.fillGaps && byIndex.size > 0) {
    const keys = [...byIndex.keys()];
    let last = Math.max(...keys);
    if (opts.now !== undefined) last = Math.max(last, isoWeekOf(opts.now, opts.timeZone).index);
    for (let i = Math.min(...keys); i <= last; i++) {
      if (byIndex.has(i)) continue;
      const w = isoWeekOfIndex(i);
      byIndex.set(i, { weekKey: w.key, monday: w.monday, weekIndex: i, sessions: 0, activeSeconds: 0, activeMinutes: 0 });
    }
  }
  const out = [...byIndex.values()].sort((a, b) => a.weekIndex - b.weekIndex);
  for (const t of out) t.activeMinutes = Math.round(t.activeSeconds / 60);
  return out;
}

export interface StreakOptions {
  timeZone: string;
  now: number;
  /** Defaults to training: D45's streak is weeks in a row with at least one training session. */
  activity?: Activity;
}

export interface Streaks {
  current: number;
  longest: number;
}

/**
 * Weeks in a row with at least one session, completed or not (D45).
 * The week containing `now` does not break the streak while it is still empty: the current streak then
 * counts back from last week. Weeks after `now`'s week (clock skew) count only towards `longest`.
 */
export function streaks(results: readonly UploadedResult[], opts: StreakOptions): Streaks {
  const activity = opts.activity ?? "training";
  const weeks = new Set<number>();
  for (const r of results) {
    if (activityOf(r) === activity) weeks.add(isoWeekOf(r.startedAtEpochMs, opts.timeZone).index);
  }
  if (weeks.size === 0) return { current: 0, longest: 0 };

  const sorted = [...weeks].sort((a, b) => a - b);
  let longest = 1;
  let run = 1;
  for (let i = 1; i < sorted.length; i++) {
    run = sorted[i] === sorted[i - 1] + 1 ? run + 1 : 1;
    if (run > longest) longest = run;
  }

  const nowWeek = isoWeekOf(opts.now, opts.timeZone).index;
  let current = 0;
  for (let w = weeks.has(nowWeek) ? nowWeek : nowWeek - 1; weeks.has(w); w--) current++;
  return { current, longest };
}
