import { existsSync, mkdtempSync, readFileSync, rmSync, readdirSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { afterAll, beforeAll, describe, expect, it } from "vitest";
import { build } from "vite";

const root = resolve(__dirname, "..");
let out = "";

async function buildTo(dir: string, mode?: string) {
  await build({ root, mode, configFile: resolve(root, "vite.config.ts"), logLevel: "silent", build: { outDir: dir, emptyOutDir: true } });
}

describe("production build", () => {
  const saved = process.env.TRAINER_WEB_CLIENT_ID;
  beforeAll(async () => {
    out = mkdtempSync(join(tmpdir(), "trainer-web-"));
    process.env.TRAINER_WEB_CLIENT_ID = "dummy-client-id.example";
    await buildTo(out);
  }, 120_000);
  afterAll(() => {
    if (saved === undefined) delete process.env.TRAINER_WEB_CLIENT_ID;
    else process.env.TRAINER_WEB_CLIENT_ID = saved;
    rmSync(out, { recursive: true, force: true });
  });

  it("index.html has no inline scripts, handlers or style attributes", () => {
    const html = readFileSync(join(out, "index.html"), "utf8");
    const scripts = [...html.matchAll(/<script\b([^>]*)>([\s\S]*?)<\/script>/gi)];
    expect(scripts.length).toBeGreaterThan(0);
    for (const s of scripts) expect(s[2].trim()).toBe("");
    expect(html).not.toMatch(/<style\b/i);
    expect(html).not.toMatch(/\son[a-z]+\s*=/i);
    expect(html).not.toMatch(/\sstyle\s*=/i);
  });

  it("normal build output has no e2e hooks or dummy client id", () => {
    const files = (readdirSync(out, { recursive: true }) as string[]).map((f) => join(out, f));
    for (const f of files) {
      let text: string;
      try { text = readFileSync(f, "utf8"); } catch { continue; }
      expect(text, f).not.toContain("/__e2e__/");
      expect(text, f).not.toContain("e2e-dummy-client-id");
      for (const hook of ["fakeGis.account", "load-more-fails", "session-ends"]) expect(text, f).not.toContain(hook);
    }
  });

  it("has no e2e preview page or fixtures", () => {
    expect(existsSync(join(out, "e2e"))).toBe(false);
    const files = (readdirSync(out, { recursive: true }) as string[]).map((f) => join(out, f));
    expect(files.some((f) => /preview/i.test(f))).toBe(false);
    for (const f of files) {
      let text: string;
      try { text = readFileSync(f, "utf8"); } catch { continue; }
      expect(text, f).not.toContain("e2e-fixture-");
    }
  });

  it("the e2e build has the preview page with its fixtures", async () => {
    const e2e = mkdtempSync(join(tmpdir(), "trainer-web-e2e-"));
    try {
      await buildTo(e2e, "e2e");
      const html = readFileSync(join(e2e, "e2e", "preview.html"), "utf8");
      expect(html).not.toMatch(/\sstyle\s*=/i);
      const src = /<script\b[^>]*src="([^"]+)"/.exec(html)![1];
      expect(readFileSync(join(e2e, src), "utf8")).toContain("e2e-fixture-");
    } finally {
      rmSync(e2e, { recursive: true, force: true });
    }
  }, 120_000);

  it("normal build output loads the real Google Identity Services script (positive control)", () => {
    const js = readdirSync(join(out, "assets")).filter((f) => f.endsWith(".js"));
    const texts = js.map((f) => readFileSync(join(out, "assets", f), "utf8"));
    expect(texts.some((t) => t.includes("https://accounts.google.com/gsi/client"))).toBe(true);
    expect(texts.some((t) => t.includes("dummy-client-id.example"))).toBe(true);
  });

  it("emits no module-preload polyfill", () => {
    const js = readdirSync(join(out, "assets")).filter((f) => f.endsWith(".js"));
    for (const f of js) expect(readFileSync(join(out, "assets", f), "utf8")).not.toContain("modulepreload");
  });

  it("fails clearly without a client id", async () => {
    process.env.TRAINER_WEB_CLIENT_ID = "";
    await expect(buildTo(join(out, "never"))).rejects.toThrow(/googleWebClientId is empty/);
  });

  it("fails clearly without a client id in staging mode too", async () => {
    process.env.TRAINER_WEB_CLIENT_ID = "";
    await expect(buildTo(join(out, "never"), "staging")).rejects.toThrow(/googleWebClientId is empty/);
  });
});
