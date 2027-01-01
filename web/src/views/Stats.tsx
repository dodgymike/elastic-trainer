import type { ComponentChildren } from "preact";
import type { Activity, UploadedResult } from "../api/types";
import type { Names } from "../names";
import { Card } from "../components/Card";
import { StatTile } from "../components/StatTile";
import { BarChart, maxClean, tableNumber } from "../components/BarChart";
import type { Bar } from "../components/BarChart";
import { Sparkline } from "../components/Sparkline";
import { exerciseHref } from "./exerciseRoute";
import { exerciseNamer, formatMetric, metricOf, metricValue, plural } from "./exerciseFormat";
import { completionCounts, exerciseSeries, isoWeekOf, isoWeekOfIndex, skipCounts, splitByActivity, streaks, weeklyTotals } from "../stats";
import type { WeekTotal } from "../stats";

export interface StatsProps {
  results: readonly UploadedResult[];
  names: Names | null;
  now: number;
  timeZone: string;
  /** Shown just after the heading (a note that some sessions are missing). */
  note?: ComponentChildren;
}

export const WEEKS_SHOWN = 12;

/** The last `count` ISO weeks up to `now`'s week, oldest first, empty weeks as zeros. */
export function recentWeeks(results: readonly UploadedResult[], activity: Activity, now: number, timeZone: string, count = WEEKS_SHOWN): WeekTotal[] {
  const totals = weeklyTotals(results, { timeZone, activity });
  const last = isoWeekOf(now, timeZone).index;
  const out: WeekTotal[] = [];
  for (let i = last - count + 1; i <= last; i++) {
    const w = isoWeekOfIndex(i);
    out.push(totals.find((t) => t.weekIndex === i) ?? { weekKey: w.key, monday: w.monday, weekIndex: i, sessions: 0, activeSeconds: 0, activeMinutes: 0 });
  }
  return out;
}

const mondayMs = (monday: string) => Date.parse(`${monday}T00:00:00Z`);
const shortDay = new Intl.DateTimeFormat(undefined, { timeZone: "UTC", day: "numeric", month: "short" });
const longDay = new Intl.DateTimeFormat(undefined, { timeZone: "UTC", day: "numeric", month: "short", year: "numeric" });

/** Bars for a week series: axis label "21 Dec", table label "21 Dec 2026". */
export function weekBars(weeks: readonly WeekTotal[], value: (w: WeekTotal) => number): Bar[] {
  return weeks.map((w) => ({ key: w.weekKey, label: shortDay.format(mondayMs(w.monday)), fullLabel: longDay.format(mondayMs(w.monday)), value: value(w) }));
}

type Tone = "training" | "after-run";
const toneOf = (a: Activity): Tone => (a === "post_run" ? "after-run" : "training");

function ExerciseTrends({ results, names, activity, labelledBy }: { results: readonly UploadedResult[]; names: Names | null; activity: Activity; labelledBy: string }) {
  const series = exerciseSeries(results, activity);
  const nameOf = exerciseNamer(results, names, activity);
  if (series.length === 0) return <p>No exercises done yet.</p>;
  return (
    <table class="data-table" aria-labelledby={labelledBy}>
      <thead>
        <tr>
          <th scope="col">Exercise</th>
          <th scope="col" class="num">Times done</th>
          <th scope="col" class="num">Latest and best</th>
          <th scope="col" class="sr-cell"><span class="visually-hidden">Trend</span></th>
        </tr>
      </thead>
      <tbody>
        {series.map((s) => {
          const m = metricOf(s.points);
          const values = s.points.map((p) => metricValue(p, m));
          const latest = values[values.length - 1];
          const best = maxClean(values);
          const trend = values.length === 1 ? `${formatMetric(latest, m)}, done once` : `From ${formatMetric(values[0], m)} to ${formatMetric(latest, m)}`;
          return (
            <tr key={s.exerciseId}>
              <th scope="row">
                <a class="text-link exercise-link" href={exerciseHref(s.exerciseId)}>
                  <span>{nameOf(s.exerciseId)}</span>
                  <Sparkline values={values} tone={toneOf(activity)} />
                </a>
              </th>
              <td class="num">{tableNumber(values.length)}</td>
              <td class="num">
                <span>{formatMetric(latest, m)}</span>
                <span class="cell-sub">Best {formatMetric(best, m)}</span>
              </td>
              <td class="sr-cell"><span class="visually-hidden">{trend}</span></td>
            </tr>
          );
        })}
      </tbody>
    </table>
  );
}

function SkipTable({ results, names, activity, labelledBy }: { results: readonly UploadedResult[]; names: Names | null; activity: Activity; labelledBy: string }) {
  const nameOf = exerciseNamer(results, names, activity);
  const rows = skipCounts(results, activity).filter((c) => c.skipped > 0).sort((a, b) => b.skipped - a.skipped);
  if (rows.length === 0) return <p>No exercises skipped.</p>;
  return (
    <table class="data-table" aria-labelledby={labelledBy}>
      <thead>
        <tr>
          <th scope="col">Exercise</th>
          <th scope="col" class="num">Skipped</th>
        </tr>
      </thead>
      <tbody>
        {rows.map((c) => (
          <tr key={c.exerciseId}>
            <th scope="row">{nameOf(c.exerciseId)}</th>
            <td class="num">{`${tableNumber(c.skipped)} of ${plural(c.total, "time", "times")}`}</td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}

function WeekCharts({ results, activity, now, timeZone }: { results: readonly UploadedResult[]; activity: Activity; now: number; timeZone: string }) {
  const weeks = recentWeeks(results, activity, now, timeZone);
  const tone = toneOf(activity);
  const quiet = weeks.every((w) => w.sessions === 0);
  const x = "Week starting Monday";
  return (
    <>
      {quiet && <p>No sessions in the last {WEEKS_SHOWN} weeks.</p>}
      <div class="chart-row">
        <BarChart id={`${tone}-sessions`} caption={`Sessions per week, last ${WEEKS_SHOWN} weeks`} unit="Sessions" rowHeading="Week starting" xTitle={x} bars={weekBars(weeks, (w) => w.sessions)} tone={tone} />
        <BarChart id={`${tone}-minutes`} caption={`Active minutes per week, last ${WEEKS_SHOWN} weeks`} unit="Minutes" rowHeading="Week starting" xTitle={x} bars={weekBars(weeks, (w) => w.activeMinutes)} tone={tone} />
      </div>
    </>
  );
}

const TREND_NOTE = "The line shows your reps (or time, for holds) each session. Choose an exercise to see every session.";

/** The per-exercise and skipped tables for one activity, under level-4 headings that label them. */
function ExerciseSections({ results, names, activity }: { results: readonly UploadedResult[]; names: Names | null; activity: Activity }) {
  const tone = toneOf(activity);
  return (
    <>
      <h4 class="stats-sub" id={`${tone}-exercises`}>Each exercise</h4>
      <p class="stats-note">{TREND_NOTE}</p>
      <ExerciseTrends results={results} names={names} activity={activity} labelledBy={`${tone}-exercises`} />
      <h4 class="stats-sub" id={`${tone}-skips`}>Skipped exercises</h4>
      <SkipTable results={results} names={names} activity={activity} labelledBy={`${tone}-skips`} />
    </>
  );
}

/**
 * The Stats tab: weekly training charts, the week streak, each exercise's trend and skips.
 * After-run sessions have their own section and never count in the training figures (D48).
 */
export function Stats({ results, names, now, timeZone, note }: StatsProps) {
  if (results.length === 0) {
    return (
      <Card title="Stats" class="stats">
        {note}
        <p>Nothing here yet. Turn on Upload my results in the app's Settings, and your stats will show here.</p>
      </Card>
    );
  }
  const { training, postRun } = splitByActivity(results);
  const streak = streaks(training, { timeZone, now });
  const total = completionCounts(training, "training").total;

  return (
    <div class="stack stats">
      <h2 class="visually-hidden">Stats</h2>
      {note}
      <Card title="Training" level={3}>
        {training.length === 0 ? (
          <p>No training sessions yet.</p>
        ) : (
          <>
            <dl class="tiles stats-tiles">
              <StatTile label="Weeks in a row" value={streak.current} />
              <StatTile label="Most weeks in a row" value={streak.longest} />
              <StatTile label="Sessions so far" value={total} />
            </dl>
            <WeekCharts results={training} activity="training" now={now} timeZone={timeZone} />
            <ExerciseSections results={training} names={names} activity="training" />
          </>
        )}
      </Card>
      <Card title="After-run" level={3} class="after-run-section">
        {postRun.length === 0 ? (
          <p>No after-run sessions yet.</p>
        ) : (
          <>
            <p class="stats-note">{plural(postRun.length, "after-run session", "after-run sessions")} so far. They're kept separate and don't count towards your training.</p>
            <WeekCharts results={postRun} activity="post_run" now={now} timeZone={timeZone} />
            <ExerciseSections results={postRun} names={names} activity="post_run" />
          </>
        )}
      </Card>
    </div>
  );
}
