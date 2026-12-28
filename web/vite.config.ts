import { existsSync, readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { defineConfig } from "vite";
import preact from "@preact/preset-vite";

const here = dirname(fileURLToPath(import.meta.url));

/** Google Identity Services script. Only `--mode e2e` gets the same-origin fake that e2e/serve-dist.ts serves. */
export const GIS_SCRIPT_URL = "https://accounts.google.com/gsi/client";
export const E2E_GIS_SCRIPT_URL = "/__e2e__/gsi/client";
export const E2E_CLIENT_ID = "e2e-dummy-client-id.invalid";
export function gisScriptUrl(mode: string): string {
  return mode === "e2e" ? E2E_GIS_SCRIPT_URL : GIS_SCRIPT_URL;
}

function loadConfig(mode: string): { googleWebClientId: string; apiBase: string; gisScriptUrl: string } {
  // The e2e build ignores config and env: a dummy client id, the API on the same origin, the fake GIS script.
  if (mode === "e2e") return { googleWebClientId: E2E_CLIENT_ID, apiBase: "", gisScriptUrl: E2E_GIS_SCRIPT_URL };
  const local = resolve(here, "config.local.json");
  const file = existsSync(local) ? local : resolve(here, "config.example.json");
  const raw = JSON.parse(readFileSync(file, "utf8"));
  return {
    // TRAINER_WEB_CLIENT_ID / TRAINER_WEB_API_BASE override the file; an empty client id deliberately overrides it too.
    googleWebClientId: process.env.TRAINER_WEB_CLIENT_ID ?? String(raw.googleWebClientId ?? ""),
    apiBase: process.env.TRAINER_WEB_API_BASE ?? String(raw.apiBase ?? ""),
    gisScriptUrl: gisScriptUrl(mode),
  };
}

export default defineConfig(({ command, mode }) => {
  const config = loadConfig(mode);
  if (command === "build" && !config.googleWebClientId) {
    throw new Error(
      "googleWebClientId is empty. Put it in web/config.local.json (copy config.example.json) " +
        "or set TRAINER_WEB_CLIENT_ID, then run the build again.",
    );
  }
  return {
    root: here,
    plugins: [preact()],
    define: { __TRAINER_CONFIG__: JSON.stringify(config) },
    // The e2e build goes to dist-e2e/, so it can never be mistaken for a deployable dist/.
    build: {
      modulePreload: { polyfill: false },
      target: "es2020",
      outDir: mode === "e2e" ? "dist-e2e" : "dist",
      // Only the e2e build adds the fixture preview page (e2e/preview.html); dist/ never has it.
      ...(mode === "e2e" && { rollupOptions: { input: { main: resolve(here, "index.html"), preview: resolve(here, "e2e/preview.html") } } }),
    },
    test: { include: ["tests/**/*.test.ts"] },
  };
});
