import { describe, expect, it } from "vitest";
import { h } from "preact";
import {
  CAPPED_NOTE, EXERCISE_PARTIAL_NOTE, PARTIAL_NOTE, SESSION_ENDED, SIGNING_OUT, loadedText, mergeResults, partialNoteOf, readErrorText, signOutFailedText,
} from "../src/App";
import { FAILURE_TEXT } from "../src/views/SignIn";
import { Progress } from "../src/views/Progress";
import { Stats } from "../src/views/Stats";
import { ExerciseDetail } from "../src/views/ExerciseDetail";
import type { UploadedResult } from "../src/api/types";
import { expand, textOf, walk, type Node } from "./vnode";

const res = (id: string, start = 1_767_000_000_000): UploadedResult => ({
  resultId: id, sessionId: "day0.item0", programmeId: "p-demo", startedAtEpochMs: start, finishedAtEpochMs: start + 1_200_000,
  activeSeconds: 900, completed: true, activity: "training", exercises: [{ exerciseId: "e-1", setsCompleted: 2, repsCompleted: 10, workSeconds: 60, skipped: false }],
});

describe("readErrorText", () => {
  it("reuses the sign-in wording for waking up and offline on the first read", () => {
    expect(readErrorText({ kind: "waking_up", retryAfterSeconds: 5 })).toBe(FAILURE_TEXT.waking);
    expect(readErrorText({ kind: "generic", status: 0, code: "network" })).toBe(FAILURE_TEXT.offline);
  });
  it("says what failed for other first-read errors", () => {
    expect(readErrorText({ kind: "generic", status: 500 })).toBe("Couldn't load your results.");
    expect(readErrorText({ kind: "too_many_attempts" })).toBe("Too many requests from this network. Wait a few minutes, then try again.");
  });
  it("says the network limit for a bare 403, on the first read and on Load more", () => {
    const limited = "Too many requests from this network. Wait a few minutes, then try again.";
    expect(readErrorText({ kind: "too_many_attempts" })).toBe(limited);
    expect(readErrorText({ kind: "too_many_attempts" }, true)).toBe(`Older sessions couldn't be loaded. ${limited}`);
    expect(readErrorText({ kind: "generic", status: 403, code: "bad_origin" })).toBe("Couldn't load your results.");
  });
  it("points at Load more for every Load more error", () => {
    expect(readErrorText({ kind: "generic", status: 200, code: "bad_response" }, true)).toBe(
      "Older sessions couldn't be loaded. Press Load more to try again.",
    );
    expect(readErrorText({ kind: "waking_up", retryAfterSeconds: 5 }, true)).toBe(
      "Older sessions couldn't be loaded. The server is waking up. Press Load more in a moment.",
    );
    expect(readErrorText({ kind: "generic", status: 0, code: "network" }, true)).toBe(
      "Older sessions couldn't be loaded. Check your connection, then press Load more.",
    );
  });
  it("has plain signed-out and sign-out texts", () => {
    expect(SESSION_ENDED).toBe("You've been signed out. Sign in again to see your results.");
    expect(SIGNING_OUT).toBe("Signing you out…");
  });
  it("has one sign-out failure line per kind, each saying the results stay hidden", () => {
    const tail = " Your results stay hidden until you do.";
    expect(signOutFailedText("offline")).toBe("Couldn't sign out. Check your connection, then press Sign out again." + tail);
    expect(signOutFailedText("waking")).toBe("Couldn't sign out. The server is waking up. Press Sign out again in a moment." + tail);
    expect(signOutFailedText("limited")).toBe(
      "Couldn't sign out. Too many requests from this network. Wait a few minutes, then try again. Your results stay hidden until you're signed out.",
    );
    for (const kind of ["failed", "too_many", "no_account"] as const)
      expect(signOutFailedText(kind)).toBe("Couldn't sign out. Press Sign out to try again." + tail);
    for (const kind of ["offline", "waking", "failed"] as const) expect(signOutFailedText(kind)).not.toMatch(/reload/i);
  });
});

describe("mergeResults", () => {
  it("appends the new results in order and counts them", () => {
    const m = mergeResults([res("a"), res("b")], [res("c"), res("d")]);
    expect(m.results.map((r) => r.resultId)).toEqual(["a", "b", "c", "d"]);
    expect(m.added).toBe(2);
  });
  it("drops results already shown, and repeats within the new page", () => {
    const m = mergeResults([res("a")], [res("a"), res("b"), res("b")]);
    expect(m.results.map((r) => r.resultId)).toEqual(["a", "b"]);
    expect(m.added).toBe(1);
  });
  it("leaves the shown list untouched", () => {
    const shown = [res("a")];
    mergeResults(shown, [res("b")]);
    expect(shown).toHaveLength(1);
  });
});

describe("loadedText", () => {
  it("says how many came in, or that nothing is left", () => {
    expect(loadedText(1, false)).toBe("Loaded 1 older session.");
    expect(loadedText(500, false)).toBe("Loaded 500 older sessions.");
    expect(loadedText(20, true)).toBe("That's all your sessions.");
    expect(loadedText(0, true)).toBe("That's all your sessions.");
  });
  it("never says it loaded 0 sessions", () => {
    expect(loadedText(0, false)).toBe("No new sessions on that page. Press Load more for older ones.");
  });
});

describe("partial-data note", () => {
  it("has plain copy", () => {
    expect(PARTIAL_NOTE).toBe("Some older sessions couldn't be loaded, so these totals may be too low.");
    expect(CAPPED_NOTE).toBe("Only your latest 5,000 sessions are counted here.");
    expect(EXERCISE_PARTIAL_NOTE).toBe("Some older sessions couldn't be loaded, so this history may be missing some.");
  });

  describe("partialNoteOf", () => {
    const base = { exercise: false, resume: false, truncated: false, count: 10, dropped: 0 };
    it("is null when everything was read and nothing dropped", () => {
      expect(partialNoteOf(base)).toBeNull();
      expect(partialNoteOf({ ...base, exercise: true })).toBeNull();
    });
    it("links to Load more after a failed later page, with the exercise wording on the exercise route", () => {
      expect(partialNoteOf({ ...base, resume: true })).toEqual({ text: PARTIAL_NOTE, link: true });
      expect(partialNoteOf({ ...base, resume: true, exercise: true })).toEqual({ text: EXERCISE_PARTIAL_NOTE, link: true });
      expect(partialNoteOf({ ...base, resume: true, dropped: 3 })).toEqual({ text: PARTIAL_NOTE, link: true });
    });
    it("says capped at the cap, else the plain partial note, when the read stopped", () => {
      expect(partialNoteOf({ ...base, truncated: true, count: 5000, dropped: 2 })).toEqual({ text: CAPPED_NOTE, link: false });
      expect(partialNoteOf({ ...base, truncated: true })).toEqual({ text: PARTIAL_NOTE, link: false });
      expect(partialNoteOf({ ...base, truncated: true, exercise: true })).toEqual({ text: EXERCISE_PARTIAL_NOTE, link: false });
    });
    it("shows the plain partial note when the server sent invalid or repeated rows", () => {
      expect(partialNoteOf({ ...base, dropped: 1 })).toEqual({ text: PARTIAL_NOTE, link: false });
      expect(partialNoteOf({ ...base, dropped: 4, exercise: true })).toEqual({ text: EXERCISE_PARTIAL_NOTE, link: false });
    });
  });

  const note = h("p", { class: "partial-note" }, "NOTE");
  const tree = (v: unknown) => walk({ type: "#root", props: {}, kids: expand(v), text: "" });
  /** The node just after the first h2, in document order among the h2's siblings. */
  const afterH2 = (nodes: Node[]) => {
    const parent = nodes.find((n) => n.kids.some((k) => k.type === "h2"))!;
    const i = parent.kids.findIndex((k) => k.type === "h2");
    return parent.kids[i + 1];
  };
  const common = { names: null, now: 1_767_100_000_000, timeZone: "UTC", note };

  it("comes just after the heading on Progress, Stats and the exercise page, with data or without", () => {
    for (const results of [[res("a")], []]) {
      expect(textOf(afterH2(tree(h(Progress, { ...common, results, progress: [] }))))).toBe("NOTE");
      expect(textOf(afterH2(tree(h(Stats, { ...common, results }))))).toBe("NOTE");
      expect(textOf(afterH2(tree(h(ExerciseDetail, { ...common, results, exerciseId: "e-1" }))))).toBe("NOTE");
    }
  });
  it("is absent when not given", () => {
    const { note: _, ...plain } = common;
    const nodes = tree(h(Progress, { ...plain, results: [res("a")], progress: [] }));
    expect(nodes.some((n) => String(n.props.class ?? "").includes("partial-note"))).toBe(false);
  });
});
