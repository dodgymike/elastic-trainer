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
  // Stats chart marks rely on accent-fill/surface and rest/surface (4.5 above) and axes on outline/surface (graphics).
  // Trail map: markers and lines on the mountain, ticks on done markers, the rider inside its white outline.
  ...[1, 2, 3, 4].flatMap((w) => [
    t(`week-${w}/map-snow (trail)`, `week-${w}`, "map-snow", 3),
    t(`week-${w}/map-shade (trail)`, `week-${w}`, "map-shade", 3),
    t(`week-${w}/map-ice (trail)`, `week-${w}`, "map-ice", 3),
    t(`on-accent/week-${w} (tick)`, "on-accent", `week-${w}`, 3),
  ]),
  t("text/map-ice (trail, week 5+)", "text", "map-ice", 3),
  t("text/map-snow (trail, week 5+)", "text", "map-snow", 3),
  t("text/map-shade (trail, week 5+)", "text", "map-shade", 3),
  t("on-accent/text (tick, week 5+)", "on-accent", "text", 3),
  t("accent/on-accent (rider outline)", "accent", "on-accent", 3),
];
