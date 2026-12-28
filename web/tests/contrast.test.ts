import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";
import { ratio } from "../src/theme/contrast";
import { PAIRS } from "../src/theme/tokens";

const css = readFileSync(resolve(__dirname, "../src/theme/tokens.css"), "utf8");
const colour = (name: string): string => {
  const m = new RegExp(`--color-${name}:\\s*(#[0-9a-fA-F]{6})`).exec(css);
  if (!m) throw new Error(`--color-${name} missing from tokens.css`);
  return m[1];
};

describe("contrast", () => {
  it("matches known WCAG values", () => {
    expect(ratio("#000000", "#ffffff")).toBeCloseTo(21, 5);
    expect(ratio("#777777", "#777777")).toBeCloseTo(1, 5);
  });

  for (const p of PAIRS) {
    it(`${p.name} >= ${p.min}:1`, () => {
      expect(ratio(colour(p.fg), colour(p.bg))).toBeGreaterThanOrEqual(p.min);
    });
  }
});
