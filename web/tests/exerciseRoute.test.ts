import { describe, expect, it } from "vitest";
import { exerciseHref, parseExerciseRoute } from "../src/views/exerciseRoute";

describe("exercise route", () => {
  it("round trips ids, including awkward ones", () => {
    for (const id of ["ex-1", "a b", "a/b", "100%", "é☃", "#/x", "../..", "a?b=c&d", "<script>"]) {
      expect(parseExerciseRoute(exerciseHref(id))).toBe(id);
    }
  });
  it("the href has no raw slash after the prefix", () => {
    expect(exerciseHref("a/b")).toBe("#/exercise/a%2Fb");
  });
  it("rejects other hashes, empty and malformed ids", () => {
    for (const h of ["", "#/stats", "#/exercise", "#/exercise/", "#/exercise/a/b", "#/exercise/%", "#/exercise/%E0%A4%A", "#/exercises/x", "exercise/x", "#/Exercise/x"]) {
      expect(parseExerciseRoute(h), h).toBeNull();
    }
  });
});
