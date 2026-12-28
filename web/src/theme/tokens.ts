/** Colour pairs the site uses; the contrast test checks each against tokens.css. min 4.5 = text, 3 = large text or graphics (as ContrastTest.kt). */
export interface Pair {
  name: string;
  fg: string;
  bg: string;
  min: number;
}

const t = (name: string, fg: string, bg: string, min = 4.5): Pair => ({ name, fg, bg, min });

export const PAIRS: Pair[] = [
  t("text/background", "text", "background"),
  t("text/surface", "text", "surface"),
  t("text/surface-high", "text", "surface-high"),
  t("text-muted/background", "text-muted", "background"),
  t("text-muted/surface", "text-muted", "surface"),
  t("on-accent/accent-fill", "on-accent", "accent-fill"),
  t("accent-fill/surface (link text)", "accent-fill", "surface"),
  t("accent-fill/background (button or badge text)", "accent-fill", "background"),
  t("done/surface", "done", "surface"),
  t("rest/surface", "rest", "surface"),
  t("accent/background (large only)", "accent", "background", 3),
  t("accent/surface (large only)", "accent", "surface", 3),
  t("outline/background (graphics)", "outline", "background", 3),
  t("outline/surface (graphics)", "outline", "surface", 3),
  t("done/surface-high (graphics)", "done", "surface-high", 3),
  t("accent/track (graphics)", "accent", "track", 3),
  ...[1, 2, 3, 4].map((w) => t(`week-${w}/surface`, `week-${w}`, "surface", 3)),
];
