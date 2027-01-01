import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { expect, it } from "vitest";

it("config.example.json is exactly the empty template", () => {
  const raw = readFileSync(resolve(__dirname, "../config.example.json"), "utf8").trim();
  expect(JSON.parse(raw)).toStrictEqual({ googleWebClientId: "", apiBase: "" });
  expect(Object.keys(JSON.parse(raw))).toEqual(["googleWebClientId", "apiBase"]);
});

it("only the e2e build mode selects the fake Google script", async () => {
  const { gisScriptUrl, GIS_SCRIPT_URL } = await import("../vite.config");
  expect(GIS_SCRIPT_URL).toBe("https://accounts.google.com/gsi/client");
  for (const mode of ["production", "development", "staging", "test", "E2E", "e2e "]) expect(gisScriptUrl(mode)).toBe(GIS_SCRIPT_URL);
  expect(gisScriptUrl("e2e")).toBe("/__e2e__/gsi/client");
});

it("the e2e Content-Security-Policy is the contract's, word for word", async () => {
  const { CSP } = await import("../e2e/csp");
  const doc = readFileSync(resolve(__dirname, "../../docs/backend-api.md"), "utf8");
  const block = /Content-Security-Policy:\s*```\s*([\s\S]*?)```/.exec(doc)?.[1];
  expect(block?.trim().split(/\s*\n\s*/).join(" ")).toBe(CSP);
});
