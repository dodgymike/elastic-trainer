import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";
import { FAILURE_TEXT } from "../src/views/SignIn";

// SignIn uses hooks (no DOM here), so the sign-in page's note is checked in its source, whitespace-collapsed.
const flat = (path: string) => readFileSync(resolve(process.cwd(), path), "utf8").replace(/\s+/g, " ");
const SHARED = "uses your internet address briefly to limit how many requests one address can make.";
const SIGN_IN_NOTE = `It also ${SHARED} We don't store it.`;

describe("address-limit wording (ET-99)", () => {
  it("the sign-in page and README carry the new privacy phrase, and neither the old one", () => {
    for (const path of ["src/views/SignIn.tsx", "../README.md"]) {
      const text = flat(path);
      expect(text, path).toContain(SHARED);
      expect(text, path).not.toContain("limit repeated sign-in attempts");
    }
  });
  it("the sign-in page note reads in full", () => {
    expect(flat("src/views/SignIn.tsx")).toContain(SIGN_IN_NOTE);
  });
  it("the network limit message is the agreed text", () => {
    expect(FAILURE_TEXT.limited).toBe("Too many requests from this network. Wait a few minutes, then try again.");
    expect(FAILURE_TEXT.limited).not.toMatch(/sign-in tries/);
  });
});
