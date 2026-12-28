import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { expect, it } from "vitest";

it("config.example.json is exactly the empty template", () => {
  const raw = readFileSync(resolve(__dirname, "../config.example.json"), "utf8").trim();
  expect(JSON.parse(raw)).toStrictEqual({ googleWebClientId: "", apiBase: "" });
  expect(Object.keys(JSON.parse(raw))).toEqual(["googleWebClientId", "apiBase"]);
});
