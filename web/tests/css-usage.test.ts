import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";
import { ratio, luminance } from "../src/theme/contrast";
import { PAIRS } from "../src/theme/tokens";

const read = (p: string) => readFileSync(resolve(__dirname, p), "utf8");
const tokens = read("../src/theme/tokens.css");
const styles = read("../src/styles.css");
const hex = (name: string) => {
  const m = new RegExp(`--color-${name}:\\s*(#[0-9a-fA-F]{6})`).exec(tokens);
  if (!m) throw new Error(`--color-${name} missing`);
  return m[1];
};
const covered = (fg: string, bg: string, min: number) =>
  PAIRS.some((p) => p.fg === fg && p.bg === bg && p.min >= min);

describe("styles.css colour usage", () => {
  it("only uses colour tokens that exist", () => {
    for (const m of styles.matchAll(/var\(--color-([a-z0-9-]+)\)/g)) expect(() => hex(m[1])).not.toThrow();
  });

  // Text pairs the stylesheet really produces (body, h2, p, inactive tabs on page or bar, active tab on its pill, tiles, status).
  const text: [string, string][] = [
    ["text", "background"], ["text", "surface"], ["text", "surface-high"],
    ["text-muted", "background"], ["text-muted", "surface"], ["done", "surface"],
  ];
  for (const [fg, bg] of text) {
    it(`text ${fg} on ${bg} is covered at 4.5:1 and passes`, () => {
      expect(covered(fg, bg, 4.5)).toBe(true);
      expect(ratio(hex(fg), hex(bg))).toBeGreaterThanOrEqual(4.5);
    });
  }

  it("focus ring (rest) hits 3:1 on page, bar and the active pill", () => {
    for (const bg of ["background", "surface", "surface-high"]) expect(ratio(hex("rest"), hex(bg))).toBeGreaterThanOrEqual(3);
  });

  it("the active tab uses text on surface-high, not the accent", () => {
    const active = /\.tab\[aria-current="page"\][^{]*\{[^}]*\}/g;
    const rules = styles.match(active) ?? [];
    expect(rules.length).toBeGreaterThan(0);
    for (const r of rules) expect(r).not.toContain("accent");
    expect(styles).toContain("var(--color-surface-high)");
  });

  it("every declared pair has a min of 3 or 4.5 and resolves", () => {
    for (const p of PAIRS) {
      expect([3, 4.5]).toContain(p.min);
      expect(() => hex(p.fg)).not.toThrow();
      expect(() => hex(p.bg)).not.toThrow();
    }
  });
});

describe("contrast.ts vs Contrast.kt", () => {
  it("has the same formula constants as the Kotlin source", () => {
    const kt = read("../../android/app/src/main/java/com/elasticninja/trainer/ui/theme/Contrast.kt");
    for (const s of ["0.03928", "12.92", "0.055", "1.055", "2.4", "0.2126", "0.7152", "0.0722", "0.05"]) {
      expect(kt).toContain(s);
    }
  });
  it("gives known values", () => {
    expect(ratio("#000000", "#ffffff")).toBeCloseTo(21, 5);
    expect(ratio("#ffffff", "#000000")).toBeCloseTo(21, 5);
    expect(luminance("#ffffff")).toBeCloseTo(1, 6);
    expect(luminance("#000000")).toBe(0);
    expect(() => luminance("red")).toThrow();
  });
});

describe("tokens.css vs the app theme", () => {
  it("core colours equal Theme.kt", () => {
    const kt = read("../../android/app/src/main/java/com/elasticninja/trainer/ui/theme/Theme.kt");
    const map: Record<string, string> = {
      background: "Background", surface: "Surface", "surface-high": "SurfaceHigh", accent: "Accent", rest: "Rest",
      text: "Text", "text-muted": "TextMuted", done: "Done", track: "Track", outline: "Outline",
      "week-1": "Week1", "week-2": "Week2", "week-3": "Week3", "week-4": "Week4",
      "map-ice": "MapIce", "map-snow": "MapSnow", "map-shade": "MapShade", "map-pine": "MapPine",
    };
    for (const [css, k] of Object.entries(map)) {
      const m = new RegExp(`val ${k} = Color\\(0xFF([0-9A-Fa-f]{6})\\)`).exec(kt);
      expect(m, k).not.toBeNull();
      expect(hex(css).toLowerCase()).toBe(`#${m![1].toLowerCase()}`);
    }
  });
  it("accent-fill is week 4 and on-accent is white, as AccentFill and OnAccent in Theme.kt", () => {
    const kt = read("../../android/app/src/main/java/com/elasticninja/trainer/ui/theme/Theme.kt");
    expect(kt).toMatch(/val AccentFill get\(\) = Week4/);
    expect(kt).toMatch(/val OnAccent = Color\.White/);
    expect(hex("accent-fill").toLowerCase()).toBe(hex("week-4").toLowerCase());
    expect(hex("on-accent").toLowerCase()).toBe("#ffffff");
  });
});
