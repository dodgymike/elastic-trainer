// Typed access to web/generated/names.json (written by scripts/gen-names.mjs, gitignored).
// The glob is empty when the file is missing, so dev and tests work without it.
// Shape: { schema: 1, source, programme: { programmeId, days[], items[] }, afterRun: { programmeId, sessions[], items[] } }.
// Day index = week * 7 + day; the app's per-item group id is "day{index}.item{position}", position in exerciseIds.
// After-run group ids are "postrun.item{position}", position = the item's place in that session's routine.
// Build only with `npm run build` (plain `vite build` skips names and the dist check); deploys set NAMES_STRICT=1.
export interface NamedItem { exerciseId: string; name: string }
export interface NamedDay { index: number; week: number; title: string; rest: boolean; exerciseIds: string[] }
export interface Names {
  schema: 1;
  source: "handover" | "fallback";
  programme: { programmeId: string; days: NamedDay[]; items: NamedItem[] };
  afterRun: { programmeId: string; sessions: { sessionId: string; title: string }[]; items: NamedItem[] };
}

const found = Object.values(import.meta.glob<Names>("../generated/names.json", { eager: true, import: "default" }));
export const names: Names | null = found[0]?.schema === 1 ? found[0] : null;

function itemsFor(programmeId: string): NamedItem[] {
  if (names?.programme.programmeId === programmeId) return names.programme.items;
  if (names?.afterRun.programmeId === programmeId) return names.afterRun.items;
  return [];
}

/** The day's short title, else "Day N" (1-based). */
export function dayTitle(programmeId: string, dayIndex: number): string {
  const day = names?.programme.programmeId === programmeId ? names.programme.days.find((d) => d.index === dayIndex) : undefined;
  return day?.title ?? `Day ${dayIndex + 1}`;
}

/** The exercise's short name, else "Exercise N" from its 0-based position (or plain "Exercise"). */
export function exerciseName(programmeId: string, exerciseId: string, position?: number): string {
  const hit = itemsFor(programmeId).find((i) => i.exerciseId === exerciseId);
  if (hit) return hit.name;
  return position === undefined ? "Exercise" : `Exercise ${position + 1}`;
}
