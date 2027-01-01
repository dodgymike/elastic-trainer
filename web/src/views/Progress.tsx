import type { ComponentChildren } from "preact";
import type { ProgrammeProgress, UploadedResult } from "../api/types";
import type { Names } from "../names";
import type { TrailProgramme } from "../components/trailLayout";
import { Card } from "../components/Card";
import { StatTile } from "../components/StatTile";
import { TrailMap } from "../components/TrailMap";
import { daysDoneOf, isoWeekOf, splitByActivity, streaks, weeklyTotals } from "../stats";

export interface ProgressProps {
  results: readonly UploadedResult[];
  progress: readonly ProgrammeProgress[];
  names: Names | null;
  now: number;
  timeZone: string;
  /** Shown just after the heading (a note that some sessions are missing). */
  note?: ComponentChildren;
}

/** The built programme's weeks of days for the trail map, or null when names has no days. */
export function trailOf(names: Names | null): TrailProgramme | null {
  const days = names?.programme.days ?? [];
  if (days.length === 0) return null;
  const weeks = [...new Set(days.map((d) => d.week))].sort((a, b) => a - b);
  return {
    weeks: weeks.map((w) => ({
      days: days.filter((d) => d.week === w).sort((a, b) => a.index - b.index).map((d) => ({ index: d.index, restDay: d.rest })),
    })),
  };
}

const DAY_GROUP = /^day(\d+)\.item\d+$/;

/** A training result's name: its day's title (sessionId is the day's group id "day{index}.item{n}"), else its exercise, else generic. */
export function sessionTitle(r: UploadedResult, names: Names | null): string {
  const ours = names?.programme.programmeId === r.programmeId ? names!.programme : null;
  const m = DAY_GROUP.exec(r.sessionId);
  if (m) {
    const index = Number(m[1]);
    return ours?.days.find((d) => d.index === index)?.title ?? `Day ${index + 1}`;
  }
  return ours?.items.find((i) => i.exerciseId === r.sessionId)?.name ?? "Training session";
}

export function formatDuration(ms: number): string {
  const min = Math.round(Math.max(0, ms) / 60_000);
  if (min < 1) return "under a minute";
  if (min < 60) return `${min} min`;
  return min % 60 === 0 ? `${min / 60} h` : `${Math.floor(min / 60)} h ${min % 60} min`;
}

const plural = (n: number, one: string, many: string) => `${n} ${n === 1 ? one : many}`;

/**
 * The Progress tab: days done on the trail map, this week's training, the week streak and the last session.
 * After-run sessions get one line of their own and never count in the training figures (D48).
 * Without names the programme's shape is unknown: it shows the most recently updated programme's days done as a count, with no map.
 */
export function Progress({ results, progress, names, now, timeZone, note }: ProgressProps) {
  const trail = trailOf(names);
  const entry = trail
    ? progress.find((p) => p.programmeId === names!.programme.programmeId)
    : [...progress].sort((a, b) => b.updatedAtEpochMs - a.updatedAtEpochMs)[0];
  const total = trail ? trail.weeks.reduce((n, w) => n + w.days.length, 0) : 0;
  const doneSet = new Set((entry?.daysDone ?? []).filter((d) => Number.isInteger(d) && d >= 0 && (!trail || d < total)));
  const doneCount = trail ? daysDoneOf(entry?.daysDone ?? [], total).done : doneSet.size;

  const { training, postRun } = splitByActivity(results);
  const anyDays = progress.some((p) => p.daysDone.length > 0);
  const daysLine = trail ? `${doneCount} of ${total} days done` : doneCount > 0 ? `${plural(doneCount, "day", "days")} done` : null;

  if (results.length === 0 && !anyDays) {
    return (
      <Card title="Progress" class="progress">
        {note}
        {trail && <p class="stat big-stat days-done">{daysLine}</p>}
        {trail && <TrailMap programme={trail} done={doneSet} />}
        <p>Nothing here yet. Turn on Upload my results in the app's Settings, and your training will show here.</p>
      </Card>
    );
  }

  const thisWeek = isoWeekOf(now, timeZone).index;
  const week = weeklyTotals(training, { timeZone, activity: "training" }).find((w) => w.weekIndex === thisWeek);
  const afterRunWeek = weeklyTotals(postRun, { timeZone, activity: "post_run" }).find((w) => w.weekIndex === thisWeek);
  const streak = streaks(training, { timeZone, now }).current;
  const last = training.reduce<UploadedResult | null>(
    (a, r) => (!a || r.startedAtEpochMs > a.startedAtEpochMs || (r.startedAtEpochMs === a.startedAtEpochMs && r.resultId > a.resultId) ? r : a),
    null,
  );
  const yearOf = (ms: number) => new Intl.DateTimeFormat("en", { timeZone, year: "numeric" }).format(ms);
  const otherYear = last !== null && yearOf(last.startedAtEpochMs) !== yearOf(now);
  const when = new Intl.DateTimeFormat(undefined, {
    timeZone, weekday: "short", day: "numeric", month: "short", ...(otherYear ? { year: "numeric" } : {}), hour: "numeric", minute: "2-digit",
  });
  const afterRunCount = afterRunWeek?.sessions ?? 0;

  return (
    <div class="stack progress">
      <Card title="Progress">
        {note}
        {daysLine && <p class="stat big-stat days-done">{daysLine}</p>}
        {trail && <TrailMap programme={trail} done={doneSet} />}
      </Card>
      <Card title="Your training" level={3}>
        <dl class="tiles">
          <StatTile label="Sessions this week" value={week?.sessions ?? 0} />
          <StatTile label="Active minutes this week" value={week?.activeMinutes ?? 0} />
          <StatTile label="Weeks in a row" value={streak} />
        </dl>
        {afterRunCount > 0 && (
          <p class="after-run">Also {plural(afterRunCount, "after-run session", "after-run sessions")} this week</p>
        )}
      </Card>
      <Card title="Last session" level={3}>
        {last ? (
          <>
            <p class="session-name">{sessionTitle(last, names)}</p>
            <p class="num">
              {when.format(last.startedAtEpochMs)}, {formatDuration(last.finishedAtEpochMs - last.startedAtEpochMs)}
            </p>
            <p class={last.completed ? "status status-done" : "status"}>{last.completed ? "Completed" : "Ended early"}</p>
          </>
        ) : (
          <p>No training sessions yet.</p>
        )}
      </Card>
    </div>
  );
}
