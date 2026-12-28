// Runs check-dist.sh on dist/ when a denylist exists; a hit deletes dist/ and fails the build. Prints counts only.
// Denylist: HANDOVER_DENYLIST (blank means none), else denylist.txt next to the chosen handover page,
// else design/handover/denylist.txt here or in the main checkout. None: fails if names came from the handover
// (NAMES_OUT or generated/names.json) or NAMES_STRICT=1; else one-line note, exit 0.
import { spawnSync } from "node:child_process";
import { readFileSync, rmSync, statSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { choosePage, findHandoverFile } from "./gen-names.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const isFile = (p) => { try { return statSync(p).isFile(); } catch { return false; } };

function chooseDenylist(env = process.env) {
  if (env.HANDOVER_DENYLIST !== undefined) return env.HANDOVER_DENYLIST.trim() || null;
  const page = choosePage(undefined, env);
  const beside = page ? join(dirname(resolve(page)), "denylist.txt") : null;
  return beside && isFile(beside) ? beside : findHandoverFile("denylist.txt");
}

function namesFromHandover(env = process.env) {
  const file = resolve(env.NAMES_OUT?.trim() || join(here, "..", "generated", "names.json"));
  try { return JSON.parse(readFileSync(file, "utf8"))?.source === "handover"; } catch { return false; }
}

const dist = join(here, "..", "dist");
const list = chooseDenylist();
if (!list) {
  if (namesFromHandover() || process.env.NAMES_STRICT === "1") {
    console.error("postbuild: error: handover names or NAMES_STRICT=1 need a denylist; set HANDOVER_DENYLIST");
    process.exitCode = 1;
  } else {
    console.log("postbuild: no denylist found; skipping the dist check");
  }
} else {
  const r = spawnSync("bash", [join(here, "check-dist.sh"), resolve(list), dist], { stdio: "inherit" });
  if (r.status === 1) {
    rmSync(dist, { recursive: true, force: true });
    console.error("postbuild: error: denylist terms found; removed dist/ so this build cannot be deployed");
  }
  process.exitCode = r.status === 0 ? 0 : 1;
}
