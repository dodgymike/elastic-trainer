// Writes web/generated/names.json: short exercise and day names only, built field by field.
// Usage: node scripts/gen-names.mjs [page] [--out <file>]   (env: HANDOVER_PAGE, NAMES_OUT, NAMES_STRICT)
// Page: the argument, else HANDOVER_PAGE, else design/handover/index.html here or in the main checkout;
// HANDOVER_PAGE="" (blank) means no page. No page, or a pin mismatch (generator exit 3/4): generic labels and
// exit 0, unless NAMES_STRICT=1 (then exit 1). Any other failure: exit 1. The temp folder is always removed.
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, renameSync, rmSync, statSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, isAbsolute, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const web = resolve(dirname(fileURLToPath(import.meta.url)), "..");
export const repo = resolve(web, "..");
const PROGRAMME_ID = "first-chair-28d";
const FALLBACK_DAYS = 28;
const DAYS_PER_WEEK = 7;
const MAX_TEXT = 40;
const ID = /^[a-z][a-z0-9-]{0,47}$/;
const CONTROL = /[\u0000-\u001f\u007f-\u009f\u2028\u2029]/;

class NamesError extends Error {}
const fail = (msg) => { throw new NamesError(msg); };

const shortText = (v) => {
  if (typeof v !== "string") return null;
  const t = v.trim();
  return t.length > 0 && t.length <= MAX_TEXT && !CONTROL.test(t) ? t : null;
};
const id = (v) => (typeof v === "string" && ID.test(v) ? v : null);
const isFile = (p) => { try { return statSync(p).isFile(); } catch { return false; } };

// Main checkout of a git worktree (via .git file -> gitdir -> commondir), else this checkout. Mirrors build.gradle.kts.
export function mainCheckout(root = repo) {
  const dotGit = join(root, ".git");
  if (!isFile(dotGit)) return root;
  try {
    let gitDir = readFileSync(dotGit, "utf8").trim().replace(/^gitdir:/, "").trim();
    if (!isAbsolute(gitDir)) gitDir = resolve(root, gitDir);
    const commondir = join(gitDir, "commondir");
    if (!isFile(commondir)) return root;
    let common = readFileSync(commondir, "utf8").trim();
    if (!isAbsolute(common)) common = resolve(gitDir, common);
    return dirname(resolve(common));
  } catch {
    return root;
  }
}

// First existing design/handover/<file> in this checkout, then the main checkout; null if none.
export function findHandoverFile(file) {
  for (const root of [repo, mainCheckout()]) {
    const p = join(root, "design", "handover", file);
    if (isFile(p)) return p;
  }
  return null;
}

// Explicit (argument or HANDOVER_PAGE, blank means none) else discovered; "" means no page.
export function choosePage(arg, env = process.env) {
  if (arg !== undefined) return arg.trim();
  if (env.HANDOVER_PAGE !== undefined) return env.HANDOVER_PAGE.trim();
  return findHandoverFile("index.html") ?? "";
}

function fallbackProgramme() {
  const days = [];
  for (let i = 0; i < FALLBACK_DAYS; i++) {
    days.push({ index: i, week: Math.floor(i / DAYS_PER_WEEK), title: `Day ${i + 1}`, rest: false, exerciseIds: [] });
  }
  return { programmeId: PROGRAMME_ID, days, items: [] };
}

// Only allow-listed fields from the generated programme; how-to, cues, tests and copy are never read.
function fromHandover(raw) {
  const programmeId = id(raw?.id);
  if (!programmeId || !Array.isArray(raw.weeks) || !raw.exercises || typeof raw.exercises !== "object") {
    fail("generated programme has an unexpected shape");
  }
  const items = [];
  for (const key of Object.keys(raw.exercises)) {
    const exerciseId = id(key), name = shortText(raw.exercises[key]?.homeName);
    if (!exerciseId || !name) fail("generated programme has an unexpected exercise entry");
    items.push({ exerciseId, name });
  }
  const known = new Set(items.map((i) => i.exerciseId));
  const days = [];
  raw.weeks.forEach((wk, wi) => {
    if (!Array.isArray(wk?.days)) fail("generated programme has an unexpected week entry");
    if (wk.days.length !== DAYS_PER_WEEK) fail("generated programme has a week without exactly 7 days");
    wk.days.forEach((d, di) => {
      const title = shortText(d?.title);
      if (!title || !Number.isInteger(d.minutes) || !Array.isArray(d.items)) fail("generated programme has an unexpected day entry");
      const exerciseIds = d.items.map((it) => {
        const e = id(it?.exercise);
        if (!e || !known.has(e)) fail("generated programme has an unexpected day item");
        return e;
      });
      days.push({ index: wi * DAYS_PER_WEEK + di, week: wi, title, rest: d.minutes === 0, exerciseIds });
    });
  });
  return { programmeId, days, items };
}

// After-run names come from the committed post-run routine.
function afterRun() {
  const raw = JSON.parse(readFileSync(join(repo, "android/app/src/main/assets/programmes/post-run-v1.json"), "utf8"));
  const programmeId = id(raw.id) ?? fail("post-run routine has no valid id");
  const sessions = (raw.sessions ?? []).map((s) => ({
    sessionId: id(s?.key) ?? fail("post-run session has no valid key"),
    title: shortText(s?.title) ?? fail("post-run session has no valid title"),
  }));
  const items = Object.keys(raw.exercises ?? {}).map((key) => ({
    exerciseId: id(key) ?? fail("post-run exercise has no valid key"),
    name: shortText(raw.exercises[key]?.name) ?? fail("post-run exercise has no valid name"),
  }));
  return { programmeId, sessions, items };
}

function generate(page, generator) {
  if (!page) return { source: "fallback", why: "no handover page (HANDOVER_PAGE blank or none found)" };
  const tmp = mkdtempSync(join(tmpdir(), "trainer-names-"));
  try {
    const assets = join(tmp, "assets");
    // Generator output is not relayed: its error lines can name page keys.
    const r = spawnSync("bash", [generator, resolve(page), assets], { stdio: ["ignore", "ignore", "ignore"] });
    if (r.status === 3) return { source: "fallback", why: "no handover page at the given path" };
    if (r.status === 4) return { source: "fallback", why: "handover page does not match its pin" };
    if (r.status !== 0) fail(`handover generator failed (exit ${r.status ?? r.signal})`);
    let raw;
    try {
      raw = JSON.parse(readFileSync(join(assets, "programmes", `${PROGRAMME_ID}.json`), "utf8"));
    } catch {
      fail("generated programme is missing or not JSON");
    }
    return { source: "handover", programme: fromHandover(raw) };
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
}

function parseArgs(argv) {
  let page, out;
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === "--out") { out = argv[++i]; if (!out) fail("--out needs a file"); }
    else if (page === undefined) page = argv[i];
    else fail(`unexpected argument ${i + 1}`);
  }
  return { page, out };
}

export function main(argv = process.argv.slice(2), env = process.env) {
  const args = parseArgs(argv);
  const outFile = resolve(args.out ?? (env.NAMES_OUT?.trim() || join(web, "generated", "names.json")));
  // NAMES_GENERATOR: test-only override (<script> <page> <assetsDir>), honoured only under vitest (VITEST set).
  const override = env.NAMES_GENERATOR?.trim();
  if (override && !env.VITEST) console.warn("gen-names: warning: ignoring NAMES_GENERATOR outside tests");
  const generator = (env.VITEST && override) || join(repo, "scripts/generate-handover-assets.sh");
  const got = generate(choosePage(args.page, env), generator);
  if (got.source === "fallback" && env.NAMES_STRICT === "1") fail(`${got.why} (NAMES_STRICT=1)`);
  const names = { schema: 1, source: got.source, programme: got.programme ?? fallbackProgramme(), afterRun: afterRun() };
  mkdirSync(dirname(outFile), { recursive: true });
  writeFileSync(`${outFile}.tmp`, JSON.stringify(names) + "\n");
  renameSync(`${outFile}.tmp`, outFile);
  if (got.source === "fallback") console.warn(`gen-names: warning: ${got.why}; using generic day and exercise labels`);
  else console.log(`gen-names: wrote ${names.programme.items.length} exercise and ${names.programme.days.length} day names`);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    main();
  } catch (e) {
    console.error(`gen-names: error: ${e instanceof NamesError ? e.message : "unexpected failure"}`);
    process.exitCode = 1;
  }
}
