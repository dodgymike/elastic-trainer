import type { Activity, UploadedResult } from "../api/types";
import { activityOf } from "./activity";

export interface ExercisePoint {
  startedAtEpochMs: number;
  resultId: string;
  setsCompleted: number;
  repsCompleted: number;
  workSeconds: number;
}

export interface ExerciseSeries {
  exerciseId: string;
  points: ExercisePoint[]; // oldest first; ties by resultId
}

/** Per-exercise history over time, leaving out skipped entries. Series are sorted by exerciseId. */
export function exerciseSeries(results: readonly UploadedResult[], activity: Activity): ExerciseSeries[] {
  const byId = new Map<string, ExercisePoint[]>();
  for (const r of results) {
    if (activityOf(r) !== activity) continue;
    for (const e of r.exercises) {
      if (e.skipped) continue;
      let pts = byId.get(e.exerciseId);
      if (!pts) byId.set(e.exerciseId, (pts = []));
      pts.push({
        startedAtEpochMs: r.startedAtEpochMs,
        resultId: r.resultId,
        setsCompleted: e.setsCompleted,
        repsCompleted: e.repsCompleted,
        workSeconds: e.workSeconds,
      });
    }
  }
  const out: ExerciseSeries[] = [];
  for (const [exerciseId, points] of byId) {
    points.sort((a, b) => a.startedAtEpochMs - b.startedAtEpochMs || compare(a.resultId, b.resultId));
    out.push({ exerciseId, points });
  }
  return out.sort((a, b) => compare(a.exerciseId, b.exerciseId));
}

export interface SkipCount {
  exerciseId: string;
  skipped: number;
  /** Entries for this exercise, skipped or not. */
  total: number;
}

/** How often each exercise was skipped, sorted by exerciseId. */
export function skipCounts(results: readonly UploadedResult[], activity: Activity): SkipCount[] {
  const byId = new Map<string, SkipCount>();
  for (const r of results) {
    if (activityOf(r) !== activity) continue;
    for (const e of r.exercises) {
      let c = byId.get(e.exerciseId);
      if (!c) byId.set(e.exerciseId, (c = { exerciseId: e.exerciseId, skipped: 0, total: 0 }));
      c.total += 1;
      if (e.skipped) c.skipped += 1;
    }
  }
  return [...byId.values()].sort((a, b) => compare(a.exerciseId, b.exerciseId));
}

// Code-unit order, so results do not depend on the host's locale.
function compare(a: string, b: string): number {
  return a < b ? -1 : a > b ? 1 : 0;
}
