// Naming and number formats shared by the Stats and exercise detail views.
import type { Activity, UploadedResult } from "../api/types";
import type { Names } from "../names";
import { tableNumber } from "../components/BarChart";
import { skipCounts } from "../stats";
import type { ExercisePoint } from "../stats";

/**
 * Names an activity's exercises: the built-in name when the exercise was uploaded under the named programme,
 * else "Exercise N", N its place among that activity's unnamed exercises sorted by id (so the detail view agrees).
 */
export function exerciseNamer(results: readonly UploadedResult[], names: Names | null, activity: Activity): (exerciseId: string) => string {
  const named = activity === "post_run" ? names?.afterRun : names?.programme;
  const ours = new Set<string>();
  for (const r of results) if (named && r.programmeId === named.programmeId) for (const e of r.exercises) ours.add(e.exerciseId);
  const builtIn = (id: string) => (ours.has(id) ? named?.items.find((i) => i.exerciseId === id)?.name : undefined);
  const unnamed = skipCounts(results, activity).map((c) => c.exerciseId).filter((id) => builtIn(id) === undefined);
  return (id) => {
    const name = builtIn(id);
    if (name !== undefined) return name;
    const pos = unnamed.indexOf(id);
    return pos < 0 ? "Exercise" : `Exercise ${pos + 1}`;
  };
}

export type Metric = "reps" | "work";

/** Reps when any session has reps, else work time (holds and timed items). */
export function metricOf(points: readonly ExercisePoint[]): Metric {
  return points.some((p) => p.repsCompleted > 0) ? "reps" : "work";
}

export const metricValue = (p: ExercisePoint, m: Metric): number => (m === "reps" ? p.repsCompleted : p.workSeconds);
export const metricUnit = (m: Metric): string => (m === "reps" ? "Reps" : "Work time (seconds)");

export function formatWork(seconds: number): string {
  const s = Math.max(0, Math.round(Number.isFinite(seconds) ? seconds : 0));
  if (s < 60) return `${s}\u00a0s`; // no-break spaces keep each value whole when a cell wraps
  const min = Math.floor(s / 60);
  return s % 60 === 0 ? `${tableNumber(min)}\u00a0min` : `${tableNumber(min)}\u00a0min ${s % 60}\u00a0s`;
}

export function formatMetric(v: number, m: Metric): string {
  if (m === "work") return formatWork(v);
  return `${tableNumber(v)}\u00a0${v === 1 ? "rep" : "reps"}`;
}

/** "1 time", "9 times" style counts. */
export const plural = (n: number, one: string, many: string): string => `${tableNumber(n)} ${n === 1 ? one : many}`;

/** "once", "2 times". */
export const times = (n: number): string => (n === 1 ? "once" : `${tableNumber(n)} times`);

