export const TABS = [
  { id: "progress", label: "Progress" },
  { id: "history", label: "History" },
  { id: "stats", label: "Stats" },
] as const;

export type TabId = (typeof TABS)[number]["id"];

/** Hash like "#/history" to a tab; anything unknown is Progress. */
export function parseHash(hash: string): TabId {
  const id = hash.replace(/^#\/?/, "");
  return TABS.find((t) => t.id === id)?.id ?? "progress";
}
