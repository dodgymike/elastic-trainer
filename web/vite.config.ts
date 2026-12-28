import { existsSync, readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { defineConfig } from "vite";
import preact from "@preact/preset-vite";

const here = dirname(fileURLToPath(import.meta.url));

function loadConfig(): { googleWebClientId: string; apiBase: string } {
  const local = resolve(here, "config.local.json");
  const file = existsSync(local) ? local : resolve(here, "config.example.json");
  const raw = JSON.parse(readFileSync(file, "utf8"));
  return {
    // TRAINER_WEB_CLIENT_ID / TRAINER_WEB_API_BASE override the file; an empty client id deliberately overrides it too.
    googleWebClientId: process.env.TRAINER_WEB_CLIENT_ID ?? String(raw.googleWebClientId ?? ""),
    apiBase: process.env.TRAINER_WEB_API_BASE ?? String(raw.apiBase ?? ""),
  };
}

export default defineConfig(({ command }) => {
  const config = loadConfig();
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
    build: { modulePreload: { polyfill: false }, target: "es2020" },
    test: { include: ["tests/**/*.test.ts"] },
  };
});
