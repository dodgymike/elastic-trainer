import { spawnSync } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { afterAll, beforeAll, describe, expect, it } from "vitest";

const web = resolve(__dirname, "..");
const repo = resolve(web, "..");
const gen = join(web, "scripts/gen-names.mjs");
const checkDist = join(web, "scripts/check-dist.sh");
// Page and denylist come from the env or the script's own discovery (this checkout, then the main checkout).
const genMod: any = await import(/* @vite-ignore */ gen);
const envPage = process.env.HANDOVER_PAGE;
const realPage: string = envPage !== undefined ? envPage.trim() : genMod.choosePage(undefined, {});
const envList = process.env.HANDOVER_DENYLIST;
const besideList = realPage ? join(dirname(resolve(realPage)), "denylist.txt") : "";
const denylist: string =
  envList !== undefined ? envList.trim() : existsSync(besideList) ? besideList : (genMod.findHandoverFile("denylist.txt") ?? "");
const postRun = JSON.parse(readFileSync(join(repo, "android/app/src/main/assets/programmes/post-run-v1.json"), "utf8"));

let tmp = "";
beforeAll(() => { tmp = mkdtempSync(join(tmpdir(), "et84-")); });
afterAll(() => rmSync(tmp, { recursive: true, force: true }));

let seq = 0;
const fresh = (label: string) => {
  const d = join(tmp, `${label}-${seq++}`);
  mkdirSync(d, { recursive: true });
  return d;
};

// Runs the generator with a private TMPDIR and --out; checks nothing is left in TMPDIR.
function run(page: string | undefined, extra: NodeJS.ProcessEnv = {}) {
  const work = fresh("run");
  const tmpdirFor = join(work, "tmpdir");
  mkdirSync(tmpdirFor);
  const out = join(work, "names.json");
  const env: NodeJS.ProcessEnv = { ...process.env, TMPDIR: tmpdirFor, ...extra };
  delete env.NAMES_OUT;
  if (!("NAMES_STRICT" in extra)) delete env.NAMES_STRICT;
  if (!("NAMES_GENERATOR" in extra)) delete env.NAMES_GENERATOR;
  for (const k of Object.keys(env)) if (env[k] === undefined) delete env[k]; // an explicit undefined drops the var
  if (page === undefined) delete env.HANDOVER_PAGE; else env.HANDOVER_PAGE = page;
  const r = spawnSync("node", [gen, "--out", out], { env, encoding: "utf8", cwd: web });
  return {
    status: r.status,
    stdout: r.stdout,
    stderr: r.stderr,
    leftovers: readdirSync(tmpdirFor),
    names: r.status === 0 ? JSON.parse(readFileSync(out, "utf8")) : null,
    out,
  };
}

// A fake generator: a bash script that either copies a JSON file into place or exits with a code.
function fakeGen(opts: { json?: string; exit?: number }) {
  const d = fresh("fake");
  const script = join(d, "gen.sh");
  let body = "";
  if (opts.json !== undefined) {
    const j = join(d, "src.json");
    writeFileSync(j, opts.json);
    body += `mkdir -p "$2/programmes" && cp '${j}' "$2/programmes/first-chair-28d.json"\n`;
  }
  if (opts.exit !== undefined) body += `exit ${opts.exit}\n`;
  writeFileSync(script, `#!/usr/bin/env bash\n${body}`);
  return script;
}
const fakePage = () => join(fresh("page"), "index.html");

const keys = (o: object) => Object.keys(o).sort();
const ID = /^[a-z][a-z0-9-]{0,47}$/;

// Keep-list: exact keys at every level.
const TOP = ["afterRun", "programme", "schema", "source"];
const PROGRAMME = ["days", "items", "programmeId"];
const DAY = ["exerciseIds", "index", "rest", "title", "week"];
const ITEM = ["exerciseId", "name"];
const AFTER = ["items", "programmeId", "sessions"];
const SESSION = ["sessionId", "title"];

function assertShape(n: any) {
  expect(keys(n)).toEqual(TOP);
  expect(n.schema).toBe(1);
  expect(["handover", "fallback"]).toContain(n.source);
  expect(keys(n.programme)).toEqual(PROGRAMME);
  expect(n.programme.programmeId).toMatch(ID);
  for (const d of n.programme.days) {
    expect(keys(d)).toEqual(DAY);
    expect(Number.isInteger(d.index) && Number.isInteger(d.week)).toBe(true);
    expect(typeof d.rest).toBe("boolean");
    expect(typeof d.title).toBe("string");
    expect(d.title.length).toBeGreaterThan(0);
    expect(d.title.length).toBeLessThanOrEqual(40);
    for (const e of d.exerciseIds) expect(e).toMatch(ID);
  }
  const lists = [n.programme.items, n.afterRun.items];
  for (const l of lists) for (const i of l) {
    expect(keys(i)).toEqual(ITEM);
    expect(i.exerciseId).toMatch(ID);
    expect(typeof i.name).toBe("string");
    expect(i.name.length).toBeGreaterThan(0);
    expect(i.name.length).toBeLessThanOrEqual(40);
  }
  expect(keys(n.afterRun)).toEqual(AFTER);
  expect(n.afterRun.programmeId).toMatch(ID);
  for (const s of n.afterRun.sessions) {
    expect(keys(s)).toEqual(SESSION);
    expect(s.sessionId).toMatch(ID);
    expect(s.title.length).toBeGreaterThan(0);
    expect(s.title.length).toBeLessThanOrEqual(40);
  }
}

function assertAfterRunMatchesCommitted(n: any) {
  expect(n.afterRun.programmeId).toBe(postRun.id);
  expect(n.afterRun.items.map((i: any) => i.exerciseId)).toEqual(Object.keys(postRun.exercises));
  expect(n.afterRun.sessions.map((s: any) => s.sessionId)).toEqual(postRun.sessions.map((s: any) => s.key));
}

describe("gen-names fallback", () => {
  for (const [label, page] of [["blank", ""], ["spaces", "  "], ["nonexistent path", "/nonexistent-et84/index.html"]] as const) {
    it(`HANDOVER_PAGE ${label}: exit 0, generic labels, committed after-run names`, () => {
      const r = run(page);
      expect(r.status).toBe(0);
      const n = r.names;
      assertShape(n);
      expect(n.source).toBe("fallback");
      expect(n.programme.days).toHaveLength(28);
      n.programme.days.forEach((d: any, i: number) => {
        expect(d.title).toBe(`Day ${i + 1}`);
        expect(d.index).toBe(i);
        expect(d.week).toBe(Math.floor(i / 7));
        expect(d.exerciseIds).toEqual([]);
      });
      expect(n.programme.items).toEqual([]);
      assertAfterRunMatchesCommitted(n);
      expect(r.stderr).toMatch(/warning/);
      expect(r.leftovers).toEqual([]);
    });
  }
});

describe.skipIf(!realPage || !existsSync(realPage))("gen-names with the local handover page", () => {
  it("writes handover source with an exact-key allow-list and sane counts", () => {
    const r = run(realPage);
    expect(r.status).toBe(0);
    const n = r.names;
    assertShape(n);
    // Source is "handover" when the page matches its pin; otherwise the script falls back (still valid).
    if (n.source === "handover") {
      expect(n.programme.days).toHaveLength(28);
      expect(n.programme.items.length).toBeGreaterThan(0);
      const known = new Set(n.programme.items.map((i: any) => i.exerciseId));
      for (const d of n.programme.days) for (const e of d.exerciseIds) expect(known.has(e)).toBe(true);
      n.programme.days.forEach((d: any, i: number) => expect(d.index).toBe(i));
      expect(n.programme.days.some((d: any) => d.rest)).toBe(true);
    } else {
      console.warn("real page did not match its pin: fallback used");
    }
    assertAfterRunMatchesCommitted(n);
  });

  describe.skipIf(!denylist || !existsSync(denylist))("denylist", () => {
    it("names.json contains no denylist terms", () => {
      const r = run(realPage);
      expect(r.status).toBe(0);
      const dir = join(tmp, "gen-copy");
      mkdirSync(dir, { recursive: true });
      writeFileSync(join(dir, "names.json"), readFileSync(r.out));
      const c = spawnSync("bash", [checkDist, denylist, dir], { encoding: "utf8" });
      expect(c.status, "check-dist exit (output withheld)").toBe(0);
    });
  });
});

describe("check-dist.sh", () => {
  const term = "zzqterm";
  const mk = (name: string, content: string) => {
    const d = join(tmp, name);
    mkdirSync(d, { recursive: true });
    writeFileSync(join(d, "a.js"), content);
    return d;
  };
  let list = "";
  const sh = (...args: string[]) => spawnSync("bash", [checkDist, ...args], { encoding: "utf8" });
  beforeAll(() => { list = join(tmp, "deny.txt"); writeFileSync(list, `# comment\n\n${term}\nother-term\n`); });

  it("clean dist: exit 0 and a count message", () => {
    const r = sh(list, mk("clean", "hello world"));
    expect(r.status).toBe(0);
    expect(r.stdout).toMatch(/clean: 0 of 2 terms in 1 files/);
  });

  it("hit: exit 1, counts only, term never printed (case-insensitive match)", () => {
    const r = sh(list, mk("dirty", `xx ${term.toUpperCase()} yy`));
    expect(r.status).toBe(1);
    expect(r.stderr).toMatch(/FAIL: 1 of 2 terms found in 1 of 1 files/);
    expect(r.stdout + r.stderr).not.toContain(term);
    expect((r.stdout + r.stderr).toLowerCase()).not.toContain(term);
  });

  it("exit 2 on missing args, missing denylist, missing dist, empty denylist", () => {
    expect(sh().status).toBe(2);
    expect(sh(join(tmp, "absent.txt"), mk("c2", "x")).status).toBe(2);
    expect(sh(list, join(tmp, "no-such-dir")).status).toBe(2);
    const empty = join(tmp, "empty.txt");
    writeFileSync(empty, "# only comments\n\n");
    expect(sh(empty, mk("c3", "x")).status).toBe(2);
  });

  it("hit under inherited xtrace (SHELLOPTS) and under bash -x: term never printed", () => {
    const d = mk("dirty-x", `xx ${term} yy`);
    const a = spawnSync("bash", [checkDist, list, d], { encoding: "utf8", env: { ...process.env, SHELLOPTS: "xtrace" } });
    const b = spawnSync("bash", ["-x", checkDist, list, d], { encoding: "utf8" });
    for (const r of [a, b]) {
      expect(r.status).toBe(1);
      expect(r.stdout + r.stderr).not.toContain(term);
    }
  });
});

const GOOD = {
  id: "fake-prog",
  weeks: [{ days: [
    { title: "  Alpha day  ", minutes: 10, howTo: "LEAKDAYVALUE", items: [{ exercise: "ex-a", cues: "LEAKITEMVALUE" }] },
    { title: "Rest", minutes: 0, items: [] },
    ...Array.from({ length: 5 }, () => ({ title: "Rest", minutes: 0, items: [] })),
  ] }],
  exercises: { "ex-a": { homeName: "  Move A  ", howTo: "LEAKHOWTOVALUE", cues: ["LEAKCUEVALUE"] } },
};
const withEx = (f: (g: any) => void) => { const g = JSON.parse(JSON.stringify(GOOD)); f(g); return JSON.stringify(g); };

describe("gen-names with fake generators", () => {
  const go = (g: string, extra: NodeJS.ProcessEnv = {}) => run(fakePage(), { NAMES_GENERATOR: g, ...extra });

  it("valid fake: trims names, keeps only allow-listed keys, drops extra fields", () => {
    const r = go(fakeGen({ json: JSON.stringify(GOOD) }));
    expect(r.status).toBe(0);
    assertShape(r.names);
    expect(r.names.source).toBe("handover");
    expect(r.names.programme.items).toEqual([{ exerciseId: "ex-a", name: "Move A" }]);
    expect(r.names.programme.days.map((d: any) => d.title)).toEqual(["Alpha day", ...Array(6).fill("Rest")]);
    expect(r.names.programme.days.map((d: any) => d.rest)).toEqual([false, ...Array(6).fill(true)]);
    expect(r.names.programme.days[0].exerciseIds).toEqual(["ex-a"]);
    const text = JSON.stringify(r.names);
    for (const leak of ["LEAKDAYVALUE", "LEAKITEMVALUE", "LEAKHOWTOVALUE", "LEAKCUEVALUE"]) expect(text).not.toContain(leak);
    expect(r.leftovers).toEqual([]);
  });

  it("generator exit 1: exit 1, nothing left in TMPDIR", () => {
    const r = go(fakeGen({ exit: 1 }));
    expect(r.status).toBe(1);
    expect(r.leftovers).toEqual([]);
  });

  for (const code of [3, 4]) {
    it(`generator exit ${code}: fallback exit 0; NAMES_STRICT=1 exits 1`, () => {
      const g = fakeGen({ exit: code });
      const ok = go(g);
      expect(ok.status).toBe(0);
      expect(ok.names.source).toBe("fallback");
      expect(ok.leftovers).toEqual([]);
      const strict = go(g, { NAMES_STRICT: "1" });
      expect(strict.status).toBe(1);
      expect(strict.leftovers).toEqual([]);
    });
  }

  it("blank page with NAMES_STRICT=1: exit 1", () => {
    expect(run("", { NAMES_STRICT: "1" }).status).toBe(1);
  });

  const bad: [string, string][] = [
    ["malformed JSON", "{not json"],
    ["6-day week", withEx((g) => { g.weeks[0].days = g.weeks[0].days.slice(0, 6); })],
    ["8-day week", withEx((g) => { g.weeks[0].days = Array.from({ length: 8 }, () => ({ title: "D", minutes: 5, items: [] })); })],
    ["name over 40 chars", withEx((g) => { g.exercises["ex-a"].homeName = "x".repeat(41); })],
    ["day title over 40 chars", withEx((g) => { g.weeks[0].days[0].title = "y".repeat(41); })],
    ["name with a newline", withEx((g) => { g.exercises["ex-a"].homeName = "Move\nA"; })],
    ["title with a control char", withEx((g) => { g.weeks[0].days[0].title = "Al\u0007pha"; })],
    ["unknown exercise reference", withEx((g) => { g.weeks[0].days[0].items[0].exercise = "ex-zzz"; })],
  ];
  for (const [label, json] of bad) {
    it(`${label}: exit 1, nothing left in TMPDIR`, () => {
      const r = go(fakeGen({ json }));
      expect(r.status).toBe(1);
      expect(r.leftovers).toEqual([]);
    });
  }

  it("a name of exactly 40 chars is accepted", () => {
    const r = go(fakeGen({ json: withEx((g) => { g.exercises["ex-a"].homeName = "n".repeat(40); }) }));
    expect(r.status).toBe(0);
    expect(r.names.programme.items[0].name).toHaveLength(40);
  });
});

describe("NAMES_GENERATOR outside vitest", () => {
  it("is ignored when VITEST is not set: the fake never runs, a warning is printed", () => {
    const d = fresh("marker");
    const marker = join(d, "ran");
    const script = join(d, "gen.sh");
    writeFileSync(script, `#!/usr/bin/env bash\ntouch '${marker}'\nexit 0\n`);
    // Nonexistent page: the real generator reports "no page" (exit 3), so the result is a fallback.
    const r = run("/nonexistent-et84/index.html", { NAMES_GENERATOR: script, VITEST: undefined });
    expect(r.status).toBe(0);
    expect(existsSync(marker)).toBe(false);
    expect(r.names.source).toBe("fallback");
    expect(r.stderr).toMatch(/ignoring NAMES_GENERATOR/);
    expect(r.leftovers).toEqual([]);
  });
});

// postbuild always scans web/dist, so only the paths that never reach the scan are run here.
describe("postbuild denylist requirement", () => {
  const post = join(web, "scripts/postbuild.mjs");
  const runPost = (source: string, extra: NodeJS.ProcessEnv = {}) => {
    const d = fresh("post");
    const names = join(d, "names.json");
    writeFileSync(names, JSON.stringify({ schema: 1, source }));
    const env: NodeJS.ProcessEnv = { ...process.env, NAMES_OUT: names, HANDOVER_DENYLIST: "", ...extra };
    delete env.NAMES_STRICT;
    if ("NAMES_STRICT" in extra) env.NAMES_STRICT = extra.NAMES_STRICT;
    return spawnSync("node", [post], { env, encoding: "utf8", cwd: web });
  };

  it("handover names and no denylist: exit 1", () => {
    const r = runPost("handover");
    expect(r.status).toBe(1);
    expect(r.stderr).toMatch(/need a denylist/);
  });
  it("fallback names, no denylist: exit 0 with a skip note", () => {
    const r = runPost("fallback");
    expect(r.status).toBe(0);
    expect(r.stdout).toMatch(/skipping the dist check/);
  });
  it("NAMES_STRICT=1 with no denylist: exit 1 even for fallback names", () => {
    expect(runPost("fallback", { NAMES_STRICT: "1" }).status).toBe(1);
  });
});
