import type { Activity, UploadedResult } from "../api/types";
import { activityOf } from "./activity";

export interface CompletionCounts {
  completed: number;
  endedEarly: number;
  total: number;
}

/** Completed vs ended-early sessions, one per resultId (sessionId is not unique). */
export function completionCounts(results: readonly UploadedResult[], activity: Activity): CompletionCounts {
  let completed = 0;
  let total = 0;
  for (const r of results) {
    if (activityOf(r) !== activity) continue;
    total += 1;
    if (r.completed) completed += 1;
  }
  return { completed, endedEarly: total - completed, total };
}

export interface DaysDone {
  done: number;
  total: number;
}

/** Distinct 0-based days in [0, total); duplicates, non-integers and out-of-range days are ignored. */
export function daysDoneOf(daysDone: readonly number[], total: number): DaysDone {
  const n = Number.isInteger(total) && total > 0 ? total : 0;
  const seen = new Set<number>();
  for (const d of daysDone) if (Number.isInteger(d) && d >= 0 && d < n) seen.add(d);
  return { done: seen.size, total: n };
}
