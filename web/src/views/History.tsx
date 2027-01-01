import { useState } from "preact/hooks";
import type { Activity, ExerciseResult, UploadedResult } from "../api/types";
import type { NamedItem, Names } from "../names";
import { MAX_RESULTS } from "../api/client";
import { Card } from "../components/Card";
import { activityOf, civilDayNumber, localDateOf } from "../stats";
import { formatDuration, sessionTitle } from "./Progress";

export interface HistoryProps {
  results: readonly UploadedResult[];
  names: Names | null;
  now: number;
  timeZone: string;
  onLoadMore?: () => void;
  hasMore?: boolean;
  truncated?: boolean;
  /** Load more is under way: the button reads "Loading…" and ignores presses; the status line says what is loading. */
  loadingMore?: boolean;
  /** Why the last Load more (or the first read's later page) failed; shown above the button. */
  loadMoreError?: string;
  /** What the last Load more that worked added; the line stays (and takes focus) once the button goes. */
  loadMoreStatus?: string;
}

/** The stateless History: the chosen tab and expanded rows come in, changes go out. */
export interface HistoryViewProps extends HistoryProps {
  tab: Activity;
  onTab: (tab: Activity) => void;
  expanded: ReadonlySet<string>;
  onToggle: (resultId: string) => void;
}

export interface HistoryGroup {
  day: number; // civil day number in the time zone
  results: UploadedResult[];
}

/** Newest first; equal start times by resultId (descending) so the order is deterministic. */
const newestFirst = (a: UploadedResult, b: UploadedResult) =>
  b.startedAtEpochMs - a.startedAtEpochMs || (a.resultId < b.resultId ? 1 : a.resultId > b.resultId ? -1 : 0);

/** Results grouped by local calendar date in `timeZone`, newest date first, newest session first within a date. */
export function groupByDate(results: readonly UploadedResult[], timeZone: string): HistoryGroup[] {
  const groups: HistoryGroup[] = [];
  for (const r of [...results].sort(newestFirst)) {
    const day = civilDayNumber(localDateOf(r.startedAtEpochMs, timeZone));
    const last = groups[groups.length - 1];
    if (last && last.day === day) last.results.push(r);
    else groups.push({ day, results: [r] });
  }
  return groups;
}

/** "Today", "Yesterday", else e.g. "Monday 21 December" (weekday and date joined by one space), year only when not now's year. */
export function dateHeading(epochMs: number, now: number, timeZone: string): string {
  const d = localDateOf(epochMs, timeZone);
  const today = localDateOf(now, timeZone);
  const diff = civilDayNumber(today) - civilDayNumber(d);
  if (diff === 0) return "Today";
  if (diff === 1) return "Yesterday";
  const weekday = new Intl.DateTimeFormat(undefined, { timeZone, weekday: "long" }).format(epochMs);
  const date = new Intl.DateTimeFormat(undefined, {
    timeZone, day: "numeric", month: "long", ...(d.year !== today.year ? { year: "numeric" } : {}),
  }).format(epochMs);
  return `${weekday} ${date}`;
}

/** An id-safe token for a resultId: letters, digits and "-" kept, anything else as "_" plus its hex code, so distinct ids stay distinct. */
export function idToken(resultId: string): string {
  return resultId.replace(/[^A-Za-z0-9-]/g, (c) => `_${c.codePointAt(0)!.toString(16)}`);
}

function afterRunItems(r: UploadedResult, names: Names | null): NamedItem[] {
  return names?.afterRun.programmeId === r.programmeId ? names.afterRun.items : [];
}

function trainingItems(r: UploadedResult, names: Names | null): NamedItem[] {
  return names?.programme.programmeId === r.programmeId ? names.programme.items : [];
}

/** An after-run result's name: its session's title, else its exercise's name, else generic. */
export function afterRunTitle(r: UploadedResult, names: Names | null): string {
  const ours = names?.afterRun.programmeId === r.programmeId ? names!.afterRun : null;
  return (
    ours?.sessions.find((s) => s.sessionId === r.sessionId)?.title ??
    ours?.items.find((i) => i.exerciseId === r.sessionId)?.name ??
    "After-run routine"
  );
}

/** The exercise's name from the result's own programme, else "Exercise N" by its 1-based place in the result. */
export function exerciseLabel(r: UploadedResult, e: ExerciseResult, position: number, names: Names | null): string {
  const items = activityOf(r) === "post_run" ? afterRunItems(r, names) : trainingItems(r, names);
  return items.find((i) => i.exerciseId === e.exerciseId)?.name ?? `Exercise ${position + 1}`;
}

/** Work time as "45 s", "2 min" or "2 min 5 s". */
export function formatWork(seconds: number): string {
  const s = Math.max(0, Math.round(seconds));
  if (s < 60) return `${s} s`;
  const m = Math.floor(s / 60);
  return s % 60 === 0 ? `${m} min` : `${m} min ${s % 60} s`;
}

const plural = (n: number, one: string, many: string) => `${n} ${n === 1 ? one : many}`;

/** "3 sets, 30 reps, 2 min 5 s of work", leaving out any figure that is 0; "" when none remain. */
export function exerciseFigures(e: ExerciseResult): string {
  const parts: string[] = [];
  if (e.setsCompleted > 0) parts.push(plural(e.setsCompleted, "set", "sets"));
  if (e.repsCompleted > 0) parts.push(plural(e.repsCompleted, "rep", "reps"));
  if (Math.round(e.workSeconds) > 0) parts.push(`${formatWork(e.workSeconds)} of work`);
  return parts.join(", ");
}

const HINT = 'In the app, go to Settings and turn on "Upload my results". Your sessions will then show here.';

const TABS: { id: Activity; label: string; empty: string }[] = [
  { id: "training", label: "Training", empty: "No training sessions yet." },
  { id: "post_run", label: "After-run", empty: "No after-run sessions yet." },
];

/** The History tab without state, so it can be rendered and checked directly. */
export function HistoryView(props: HistoryViewProps) {
  const { results, names, now, timeZone, onLoadMore, hasMore, truncated, loadingMore, loadMoreError, loadMoreStatus, tab, onTab, expanded, onToggle } = props;
  const shown = results.filter((r) => activityOf(r) === tab);
  const groups = groupByDate(shown, timeZone);
  const time = new Intl.DateTimeFormat(undefined, { timeZone, hour: "numeric", minute: "2-digit" });
  const title = (r: UploadedResult) => (tab === "post_run" ? afterRunTitle(r, names) : sessionTitle(r, names));
  const tabEmpty = TABS.find((t) => t.id === tab)!.empty;
  const more = hasMore === true && !truncated;
  const capped = `Showing your latest ${new Intl.NumberFormat("en").format(MAX_RESULTS)} sessions, training and after-run together. Older ones aren't shown.`;

  return (
    <Card title="History" class="history">
      {truncated && (
        <p class="history-note">{results.length >= MAX_RESULTS ? capped : "Some older sessions couldn't be loaded."}</p>
      )}
      <div class="segmented" role="group" aria-label="Session type">
        {TABS.map((t) => (
          <button key={t.id} type="button" class="seg-btn" aria-pressed={t.id === tab} onClick={() => onTab(t.id)}>
            {t.label}
          </button>
        ))}
      </div>
      {groups.length === 0 ? (
        <div class="history-empty">
          {hasMore && !truncated ? (
            <p>None in your latest sessions. Load more to see older ones.</p>
          ) : (
            <>
              <p>{tabEmpty}</p>
              {results.length === 0 && <p>{HINT}</p>}
            </>
          )}
        </div>
      ) : (
        groups.map((g) => (
          <section key={g.day} class="history-day">
            <h3>{dateHeading(g.results[0].startedAtEpochMs, now, timeZone)}</h3>
            <ul class="history-list">
              {g.results.map((r) => {
                const open = expanded.has(r.resultId);
                const panelId = `history-${idToken(r.resultId)}`;
                const name = title(r);
                const startTime = time.format(r.startedAtEpochMs);
                const duration = formatDuration(r.finishedAtEpochMs - r.startedAtEpochMs);
                const status = r.completed ? "Completed" : "Ended early";
                // aria-label equals the visible text (WCAG label in name).
                const label = `${name}, ${startTime}, ${duration}, ${status}`;
                return (
                  <li key={r.resultId} class="history-item">
                    <button type="button" class="history-row" aria-label={label} aria-expanded={open} aria-controls={panelId} onClick={() => onToggle(r.resultId)}>
                      <span class="session-name">{name}</span>
                      <span class="history-meta num">
                        {startTime}, {duration},{" "}
                        <span class={r.completed ? "status-done" : "status-early"}>{status}</span>
                      </span>
                    </button>
                    <div id={panelId} class="history-panel" hidden={!open}>
                      {r.exercises.length === 0 ? (
                        <p>No exercises recorded.</p>
                      ) : (
                        <ul class="history-exercises">
                          {r.exercises.map((e, i) => {
                            const figures = exerciseFigures(e);
                            return (
                              <li key={i} class="history-exercise">
                                <span class="history-ex-name">{exerciseLabel(r, e, i, names)}</span>
                                {e.skipped && " "}
                                {e.skipped && <span class="history-skipped">Skipped</span>}
                                {figures && <span class="history-ex-figures num">{figures}</span>}
                              </li>
                            );
                          })}
                        </ul>
                      )}
                    </div>
                  </li>
                );
              })}
            </ul>
          </section>
        ))
      )}
      {/* Once the read has stopped (truncated) there is nothing more to load. */}
      {/* aria-disabled, not disabled, while loading, so the button keeps focus. */}
      {(more || loadMoreStatus) && (
        <div class="load-more-status" role="status" tabIndex={-1}>
          {loadingMore ? "Loading older sessions…" : loadMoreError ?? loadMoreStatus ?? ""}
        </div>
      )}
      {more && (
        <button
          type="button"
          class="load-more"
          aria-disabled={loadingMore ? "true" : undefined}
          onClick={() => {
            if (!loadingMore) onLoadMore?.();
          }}
        >
          {loadingMore ? "Loading…" : "Load more"}
        </button>
      )}
    </Card>
  );
}

/**
 * The History tab: sessions by local date, Training or After-run, each row expanding to its exercises.
 * Pure apart from the tab choice and expanded rows, kept in local state (Training first).
 */
export function History(props: HistoryProps) {
  const [tab, setTab] = useState<Activity>("training");
  const [expanded, setExpanded] = useState<ReadonlySet<string>>(new Set());
  const onToggle = (id: string) =>
    setExpanded((prev) => {
      const next = new Set(prev);
      if (!next.delete(id)) next.add(id);
      return next;
    });
  return <HistoryView {...props} tab={tab} onTab={setTab} expanded={expanded} onToggle={onToggle} />;
}
