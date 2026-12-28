// No tokens or data in browser storage (contract 5b, D45): web/src and a built site never mention it.
import { mkdtempSync, readFileSync, readdirSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { afterAll, beforeAll, describe, expect, it } from "vitest";
import { build } from "vite";

const root = resolve(__dirname, "..");
const STORAGE = /localStorage|sessionStorage|indexedDB|IDBFactory|IDBDatabase|caches\.open|document\.cookie/i;

function textFiles(dir: string): string[] {
  return (readdirSync(dir, { recursive: true }) as string[])
    .map((f) => join(dir, f))
    .filter((f) => /\.(tsx?|jsx?|mjs|html|css|json)$/.test(f));
}

describe("no browser storage", () => {
  let out = "";
  const saved = process.env.TRAINER_WEB_CLIENT_ID;
  beforeAll(async () => {
    out = mkdtempSync(join(tmpdir(), "trainer-web-storage-"));
    process.env.TRAINER_WEB_CLIENT_ID = "dummy-client-id.example";
    await build({ root, configFile: resolve(root, "vite.config.ts"), logLevel: "silent", build: { outDir: out, emptyOutDir: true } });
  }, 120_000);
  afterAll(() => {
    if (saved === undefined) delete process.env.TRAINER_WEB_CLIENT_ID;
    else process.env.TRAINER_WEB_CLIENT_ID = saved;
    rmSync(out, { recursive: true, force: true });
  });

  it("web/src never uses localStorage, sessionStorage, IndexedDB, Cache Storage or document.cookie", () => {
    const files = textFiles(resolve(root, "src"));
    expect(files.length).toBeGreaterThan(5);
    for (const f of files) expect(readFileSync(f, "utf8"), f).not.toMatch(STORAGE);
  });

  it("web/src/api never touches browser storage under other spellings", () => {
    for (const f of textFiles(resolve(root, "src/api"))) expect(readFileSync(f, "utf8"), f).not.toMatch(/\bstorage\b|window\[|globalThis\[|navigator\.storage|StorageManager/i);
  });

  it("the built site never uses them either", () => {
    const files = textFiles(out);
    expect(files.some((f) => f.endsWith(".js"))).toBe(true);
    for (const f of files) expect(readFileSync(f, "utf8"), f).not.toMatch(STORAGE);
  });
});
