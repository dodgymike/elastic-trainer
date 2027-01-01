import { describe, expect, it } from "vitest";
import { parseHash } from "../src/route";

describe("parseHash", () => {
  it.each([
    ["#/progress", "progress"],
    ["#/history", "history"],
    ["#/stats", "stats"],
    ["#history", "history"],
    ["", "progress"],
    ["#", "progress"],
    ["#/", "progress"],
    ["#/nope", "progress"],
    ["#/history/extra", "progress"],
    ["#/HISTORY", "progress"],
  ])("%j -> %s", (hash, tab) => {
    expect(parseHash(hash)).toBe(tab);
  });
});
