import type { ComponentChildren } from "preact";
import type { Activity, UploadedResult } from "../api/types";
import type { Names } from "../names";
import { Card } from "../components/Card";
import { tableNumber } from "../components/BarChart";
import { TrendChart } from "../components/Sparkline";
import { exerciseSeries, skipCounts, splitByActivity } from "../stats";
import { exerciseNamer, formatWork, metricOf, metricUnit, metricValue, times } from "./exerciseFormat";

export interface ExerciseDetailProps {
  results: readonly UploadedResult[];
  names: Names | null;
  now: number;
  timeZone: string;
  exerciseId: string;
  /** Shown just after the heading (a note that some sessions are missing). */
  note?: ComponentChildren;
}

const BackLink = () => (
  <p class="back">
    <a class="text-link back-link" href="#/stats"><span aria-hidden="true">‹</span>Back to stats</a>
  </p>
);

/** "Done 8 times, skipped once.", "Done once.", or "Skipped every time so far." */
export function doneSummary(done: number, skipped: number): string {
  if (done === 0) return "Skipped every time so far.";
  return skipped > 0 ? `Done ${times(done)}, skipped ${times(skipped)}.` : `Done ${times(done)}.`;
}

function ActivityHistory({ results, names, activity, exerciseId, now, timeZone, heading }: {
  results: readonly UploadedResult[]; names: Names | null; activity: Activity; exerciseId: string; now: number; timeZone: string; heading: string | null;
}) {
  const points = exerciseSeries(results, activity).find((s) => s.exerciseId === exerciseId)?.points ?? [];
  const skipped = skipCounts(results, activity).find((c) => c.exerciseId === exerciseId)?.skipped ?? 0;
  const m = metricOf(points);
  const tone = activity === "post_run" ? "after-run" : "training";
  const year = new Intl.DateTimeFormat("en", { timeZone, year: "numeric" });
  const otherYear = points.some((p) => year.format(p.startedAtEpochMs) !== year.format(now));
  const axisDay = new Intl.DateTimeFormat(undefined, { timeZone, day: "numeric", month: "short" });
  const when = new Intl.DateTimeFormat(undefined, {
    timeZone, weekday: "short", day: "numeric", month: "short", ...(otherYear ? { year: "numeric" } : {}), hour: "numeric", minute: "2-digit",
  });
  const caption = m === "reps" ? "Reps each session" : "Time each session";
  const showReps = points.some((p) => p.repsCompleted > 0);
  return (
    <section class="exercise-activity">
      {heading && <h3>{heading}</h3>}
      <p class="stats-note">{doneSummary(points.length, skipped)}</p>
      {points.length > 0 && (
        <>
          <TrendChart
            caption={caption}
            unit={metricUnit(m)}
            tone={tone}
            data={points.map((p, i) => ({ key: `${p.resultId}-${i}`, label: axisDay.format(p.startedAtEpochMs), value: metricValue(p, m) }))}
          />
          <table class="data-table">
            <caption class="visually-hidden">Every session, newest first</caption>
            <thead>
              <tr>
                <th scope="col">When</th>
                <th scope="col" class="num">Sets</th>
                {showReps && <th scope="col" class="num">Reps</th>}
                <th scope="col" class="num">Work time</th>
              </tr>
            </thead>
            <tbody>
              {points.map((p, i) => ({ p, i })).reverse().map(({ p, i }) => (
                <tr key={`${p.resultId}-${i}`}>
                  <th scope="row" class="num">{when.format(p.startedAtEpochMs)}</th>
                  <td class="num">{tableNumber(p.setsCompleted)}</td>
                  {showReps && <td class="num">{tableNumber(p.repsCompleted)}</td>}
                  <td class="num">{formatWork(p.workSeconds)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </>
      )}
    </section>
  );
}

/** The activities the exercise appears in (training first), each with that activity's results. */
function activitiesOf(results: readonly UploadedResult[], exerciseId: string) {
  const { training, postRun } = splitByActivity(results);
  const has = (rs: UploadedResult[], a: Activity) => skipCounts(rs, a).some((c) => c.exerciseId === exerciseId);
  return ([["training", training], ["post_run", postRun]] as const).filter(([a, rs]) => has(rs, a));
}

/** The detail view's heading for an exercise, or null when nothing was uploaded for it. */
export function exerciseTitle(results: readonly UploadedResult[], names: Names | null, exerciseId: string): string | null {
  const found = activitiesOf(results, exerciseId);
  if (found.length === 0) return null;
  const [firstActivity, firstResults] = found[0];
  return exerciseNamer(firstResults, names, firstActivity)(exerciseId);
}

/** One exercise's history: a trend chart and a table per activity it appears in (training first), or a not-found state. */
export function ExerciseDetail({ results, names, now, timeZone, exerciseId, note }: ExerciseDetailProps) {
  const found = activitiesOf(results, exerciseId);
  if (found.length === 0) {
    return (
      <Card title="Exercise" class="exercise-detail">
        {note}
        <p>Nothing uploaded for this exercise yet.</p>
        <BackLink />
      </Card>
    );
  }
  const title = exerciseTitle(results, names, exerciseId)!;
  const only = found.length === 1 ? found[0][0] : null;
  return (
    <Card title={title} class="exercise-detail">
      {note}
      <BackLink />
      {only === "post_run" && <p class="stats-note">After-run exercise</p>}
      {found.map(([a, rs]) => (
        <ActivityHistory
          key={a}
          results={rs}
          names={names}
          activity={a}
          exerciseId={exerciseId}
          now={now}
          timeZone={timeZone}
          heading={only ? null : a === "post_run" ? "After-run" : "Training"}
        />
      ))}
    </Card>
  );
}
