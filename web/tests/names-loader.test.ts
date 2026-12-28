import { describe, expect, it } from "vitest";
import { dayTitle, exerciseName } from "../src/names";

// Uses an unknown programme id so results do not depend on whether generated/names.json exists.
describe("names loader fallbacks", () => {
  it("dayTitle falls back to a 1-based Day N", () => {
    expect(dayTitle("no-such-programme", 0)).toBe("Day 1");
    expect(dayTitle("no-such-programme", 27)).toBe("Day 28");
  });
  it("exerciseName falls back to Exercise N from the 0-based position, or plain Exercise", () => {
    expect(exerciseName("no-such-programme", "x", 0)).toBe("Exercise 1");
    expect(exerciseName("no-such-programme", "x", 4)).toBe("Exercise 5");
    expect(exerciseName("no-such-programme", "x")).toBe("Exercise");
  });
});
