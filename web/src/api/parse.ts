// Strict checks of the website's reads against contract section 4 / 5b. Bad items are dropped and counted, never
// thrown, so bad server data can never crash or loop the stats code. Each kept item is a fresh object.
import type { Activity, ExerciseResult, ProgrammeProgress, UploadedResult } from "./types";

const ID = /^[A-Za-z0-9._:-]{1,64}$/;
/** Sane epoch range for the site: 2000-01-01 to 2100-01-01 UTC (the server bounds the future end itself). */
export const MIN_EPOCH_MS = 946_684_800_000;
export const MAX_EPOCH_MS = 4_102_444_800_000;
export const MAX_EXERCISES = 100;
export const MAX_DAY = 999;
export const MAX_PROGRAMMES = 50;
export const MAX_CURSOR_LENGTH = 1024;
/** The largest page the server may send (section 5b limit); a longer page is malformed. */
export const MAX_PAGE_RESULTS = 500;

type Obj = Record<string, unknown>;
const isObj = (v: unknown): v is Obj => v !== null && typeof v === "object" && !Array.isArray(v);
const isId = (v: unknown): v is string => typeof v === "string" && ID.test(v);
const isCount = (v: unknown, max: number): v is number => Number.isInteger(v) && (v as number) >= 0 && (v as number) <= max;
const isEpoch = (v: unknown): v is number => Number.isInteger(v) && (v as number) >= MIN_EPOCH_MS && (v as number) <= MAX_EPOCH_MS;

function parseExercise(v: unknown): ExerciseResult | null {
  if (!isObj(v)) return null;
  const { exerciseId, setsCompleted, repsCompleted, workSeconds, skipped } = v;
  if (!isId(exerciseId) || !isCount(setsCompleted, 1_000) || !isCount(repsCompleted, 100_000)) return null;
  if (!isCount(workSeconds, 86_400) || typeof skipped !== "boolean") return null;
  return { exerciseId, setsCompleted, repsCompleted, workSeconds, skipped };
}

/** One result with only the upload fields, or null if any field breaks section 4. Missing `activity` is training. */
export function parseResult(v: unknown): UploadedResult | null {
  if (!isObj(v)) return null;
  const { resultId, sessionId, programmeId, startedAtEpochMs, finishedAtEpochMs, activeSeconds, completed } = v;
  if (!isId(resultId) || !isId(sessionId) || !isId(programmeId)) return null;
  if (!isEpoch(startedAtEpochMs) || !isEpoch(finishedAtEpochMs) || finishedAtEpochMs < startedAtEpochMs) return null;
  if (!isCount(activeSeconds, 86_400) || typeof completed !== "boolean") return null;
  let activity: Activity = "training";
  if ("activity" in v) {
    if (v.activity !== "training" && v.activity !== "post_run") return null;
    activity = v.activity;
  }
  if (!Array.isArray(v.exercises) || v.exercises.length > MAX_EXERCISES) return null;
  const exercises: ExerciseResult[] = [];
  for (const e of v.exercises) {
    const parsed = parseExercise(e);
    if (!parsed) return null;
    exercises.push(parsed);
  }
  return { resultId, sessionId, programmeId, startedAtEpochMs, finishedAtEpochMs, activeSeconds, completed, activity, exercises };
}

export interface ResultsPage {
  results: UploadedResult[];
  /** Results on this page that failed the checks. */
  dropped: number;
  /** How many results the page carried, valid or not (for the client's cap). */
  received: number;
  nextCursor: string | null;
}

/** A results page, or null when the envelope itself is malformed (the client reports that as an error). */
export function parseResultsPage(v: unknown): ResultsPage | null {
  if (!isObj(v) || !Array.isArray(v.results) || v.results.length > MAX_PAGE_RESULTS) return null;
  const c = v.nextCursor;
  if (c !== null && !(typeof c === "string" && c.length >= 1 && c.length <= MAX_CURSOR_LENGTH)) return null;
  const results: UploadedResult[] = [];
  for (const r of v.results) {
    const parsed = parseResult(r);
    if (parsed) results.push(parsed);
  }
  return { results, dropped: v.results.length - results.length, received: v.results.length, nextCursor: c };
}

/** One programme's days done (ascending, without repeats), or null if a field is bad. */
export function parseProgramme(v: unknown): ProgrammeProgress | null {
  if (!isObj(v) || !isId(v.programmeId) || !isEpoch(v.updatedAtEpochMs)) return null;
  if (!Array.isArray(v.daysDone) || v.daysDone.length > MAX_DAY + 1) return null;
  if (!v.daysDone.every((d) => isCount(d, MAX_DAY))) return null;
  const daysDone = [...new Set(v.daysDone as number[])].sort((a, b) => a - b);
  return { programmeId: v.programmeId, daysDone, updatedAtEpochMs: v.updatedAtEpochMs };
}

export interface ProgressReply {
  programmes: ProgrammeProgress[];
  dropped: number;
}

/** GET /v1/web/progress: bad or repeated programmes, and any past 50, are dropped and counted; null if malformed. */
export function parseProgress(v: unknown): ProgressReply | null {
  if (!isObj(v) || !Array.isArray(v.programmes)) return null;
  const programmes: ProgrammeProgress[] = [];
  const seen = new Set<string>();
  for (const p of v.programmes) {
    const parsed = parseProgramme(p);
    if (!parsed || seen.has(parsed.programmeId) || programmes.length >= MAX_PROGRAMMES) continue;
    seen.add(parsed.programmeId);
    programmes.push(parsed);
  }
  return { programmes, dropped: v.programmes.length - programmes.length };
}
