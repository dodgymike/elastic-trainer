// Hash route for one exercise's detail view: "#/exercise/<id>", the id URI-encoded.
const PREFIX = "#/exercise/";

export function exerciseHref(exerciseId: string): string {
  return PREFIX + encodeURIComponent(exerciseId);
}

/** The exercise id in a "#/exercise/<id>" hash, or null for any other hash or a malformed id. */
export function parseExerciseRoute(hash: string): string | null {
  if (!hash.startsWith(PREFIX)) return null;
  const raw = hash.slice(PREFIX.length);
  if (raw === "" || raw.includes("/")) return null;
  try {
    const id = decodeURIComponent(raw);
    return id === "" ? null : id;
  } catch {
    return null;
  }
}
