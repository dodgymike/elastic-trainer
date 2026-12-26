#!/usr/bin/env node
// Extracts the designer page's pain-log copy into <outdir>/copy/pain-copy.json (D9: the page stays out of git).
// Usage: node scripts/extract-pain-copy.mjs <index.html> <outdir>
// The page is untrusted: its code runs in a vm realm holding no host objects, with a timeout.
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';

const MAX_PAGE = 2 * 1024 * 1024;
const MAX_OUT = 64 * 1024;
const MAX_STR = 2000;
const MAX_LABEL = 80;
const TIMEOUT = { timeout: 2000 };
const BAD_CHARS = /[\u0000-\u001f\u007f-\u009f\u202a-\u202e\u2066-\u2069]/;

function fail(msg) { console.error(`extract-pain-copy: ${msg}`); process.exit(1); }
function need(m, what) { if (!m) fail(`marker not found: ${what}`); return m; }
function count(hay, needle) { let n = 0, i = 0; while ((i = hay.indexOf(needle, i)) !== -1) { n++; i += needle.length; } return n; }
function once(hay, needle, what) { const n = count(hay, needle); if (n !== 1) fail(`expected ${what} exactly once, found ${n}`); }
function matchOnce(hay, re, what) {
  const all = [...hay.matchAll(new RegExp(re.source, re.flags.includes('g') ? re.flags : re.flags + 'g'))];
  if (all.length !== 1) fail(`expected ${what} exactly once, found ${all.length}`);
  return all[0];
}
const decode = s => s.replace(/&nbsp;/g, '\u00a0').replace(/&lt;/g, '<').replace(/&gt;/g, '>')
  .replace(/&quot;/g, '"').replace(/&#39;/g, "'").replace(/&amp;/g, '&');

const [htmlPath, outDir] = process.argv.slice(2);
if (!htmlPath || !outDir) fail('usage: node scripts/extract-pain-copy.mjs <index.html> <outdir>');
if (fs.statSync(htmlPath).size > MAX_PAGE) fail(`page is over ${MAX_PAGE} bytes`);
const html = fs.readFileSync(htmlPath, 'utf8');

// --- The single inline <script>, and painNote() inside it.
const scripts = [...html.matchAll(/<script\b([^>]*)>([\s\S]*?)<\/script>/gi)].filter(m => !/\bsrc\s*=/i.test(m[1]));
if (scripts.length !== 1) fail(`expected exactly one inline <script>, found ${scripts.length}`);
const script = scripts[0][2];
once(html, 'function painNote(){', 'function painNote(){ in the page');
once(script, 'function painNote(){', 'function painNote(){ in the script');
const start = script.indexOf('function painNote(){');
const end = script.indexOf('\n}\n', start);
if (end === -1) fail('marker not found: end of painNote()');
const src = script.slice(start, end + 2);
const keys = [...src.matchAll(/f\('(\w+)'\)/g)].map(m => m[1]);
if (keys.length !== 2) fail(`expected 2 pain areas in painNote(), found ${keys.length}`);

/** Runs painNote() in a fresh realm; only a primitive string returns to the host. */
function runPainNote(scores) {
  const state = { log: { today: Object.fromEntries(keys.map((k, i) => [k, scores[i]])) } };
  let out;
  try {
    const ctx = vm.createContext(Object.create(null), {
      codeGeneration: { strings: false, wasm: false },
      microtaskMode: 'afterEvaluate',
    });
    vm.runInContext(`var S = JSON.parse(${JSON.stringify(JSON.stringify(state))}); var wk = 0, dy = 0; function id(){ return 'today'; }`, ctx, TIMEOUT);
    vm.runInContext(src, ctx, TIMEOUT);
    out = vm.runInContext('(function(){ var r = painNote(); return JSON.stringify(typeof r === "string" ? r : null); })()', ctx, TIMEOUT);
  } catch {
    fail('page code threw or timed out'); // the thrown value may belong to the page realm, so it is not inspected
  }
  if (typeof out !== 'string') fail('painNote() result was not a string');
  if (out.length > MAX_OUT) fail(`painNote() result is over ${MAX_OUT} characters`);
  let note;
  try { note = JSON.parse(out); } catch { fail('painNote() result was not valid JSON'); }
  if (typeof note !== 'string') fail('painNote() did not return a string');
  return [...note.matchAll(/<p><strong>(.*?)<\/strong> (.*?)<\/p>/g)].map(m => ({ heading: decode(m[1]), text: decode(m[2]) }));
}

const SCORE = 4;
const ease = runPainNote([SCORE, SCORE]);
const stopped = runPainNote([6, 6]);
if (ease.length !== 2 || stopped.length !== 2) fail('painNote() did not give one line per area at scores 4 and 6');
const headingRe = new RegExp(`^(.*) at ${SCORE}\\.$`);
const labels = ease.map(l => need(l.heading.match(headingRe), `heading "<label> at ${SCORE}."`)[1]);
const headingTemplate = ease[0].heading.replace(labels[0], '{label}').replace(String(SCORE), '{score}');
if (stopped[0].text !== stopped[1].text) fail('stop text differs between areas');

// --- Static HTML: log labels, "not logged" option and the safety panel; each marker exactly once.
const logLabel = k => decode(matchOnce(html, new RegExp(`<label>([^<]*)<select [^>]*data-l="${k}"`), `log label for area ${keys.indexOf(k) + 1}`)[1]);
const notLogged = decode(matchOnce(html, /<option value="">([^<]*)<\/option>/, 'not-logged option')[1]);
once(html, '<details class="fold" id="f-pain">', 'pain panel');
const panel = matchOnce(html, /<details class="fold" id="f-pain"><summary>(.*?)<\/summary>([\s\S]*?)<\/details>/, 'pain panel body');
once(panel[2], '<div class="rules">', 'rules block');
const rulesBlock = need(panel[2].match(/<div class="rules">([\s\S]*?)\n\s*<\/div>/), 'rules block');
const afterRules = panel[2].slice(rulesBlock.index + rulesBlock[0].length);
const rules = [...rulesBlock[1].matchAll(/<div><h3>(.*?)<\/h3><p>(.*?)<\/p><\/div>/g)].map(m => ({ heading: decode(m[1]), text: decode(m[2]) }));
if (rules.length !== 3) fail(`expected 3 rules, found ${rules.length}`);
const urgent = matchOnce(afterRules, /<p[^>]*><strong>(.*?)<\/strong> (.*?)<\/p>/, 'urgent advice');
const plain = [...afterRules.matchAll(/<p>([^<]*)<\/p>/g)].map(m => decode(m[1]));
if (plain.length !== 1) fail(`expected 1 plain note after the rules, found ${plain.length}`);

const copy = {
  areas: keys.map((k, i) => ({ id: `area${i + 1}`, label: labels[i], logLabel: logLabel(k), ease: ease[i].text })),
  stop: stopped[0].text,
  headingTemplate,
  panelTitle: decode(panel[1]),
  notLogged,
  rules,
  urgent: { heading: decode(urgent[1]), text: decode(urgent[2]) },
  notTreatment: plain[0],
};

// --- Validate the exact schema before writing anything.
function str(v, where, max = MAX_STR) {
  if (typeof v !== 'string' || v.length === 0) fail(`${where} must be a non-empty string`);
  if (v.length > max) fail(`${where} is over ${max} characters`);
  if (BAD_CHARS.test(v)) fail(`${where} contains a control or bidi character`);
}
function keysExactly(o, want, where) {
  if (o === null || typeof o !== 'object' || Array.isArray(o)) fail(`${where} must be an object`);
  const got = Object.keys(o).sort().join(','), exp = [...want].sort().join(',');
  if (got !== exp) fail(`${where} keys are ${got}, expected ${exp}`);
}
keysExactly(copy, ['areas', 'stop', 'headingTemplate', 'panelTitle', 'notLogged', 'rules', 'urgent', 'notTreatment'], 'copy');
if (!Array.isArray(copy.areas) || copy.areas.length !== 2) fail('areas must have length 2');
copy.areas.forEach((a, i) => {
  keysExactly(a, ['id', 'label', 'logLabel', 'ease'], `areas[${i}]`);
  if (a.id !== `area${i + 1}`) fail(`areas[${i}].id must be area${i + 1}`);
  str(a.label, `areas[${i}].label`, MAX_LABEL);
  str(a.logLabel, `areas[${i}].logLabel`, MAX_LABEL);
  str(a.ease, `areas[${i}].ease`);
});
for (const k of ['stop', 'headingTemplate', 'notTreatment']) str(copy[k], k);
for (const k of ['panelTitle', 'notLogged']) str(copy[k], k, MAX_LABEL);
if (!copy.headingTemplate.includes('{label}') || !copy.headingTemplate.includes('{score}')) fail('headingTemplate needs {label} and {score}');
if (!Array.isArray(copy.rules) || copy.rules.length !== 3) fail('rules must have length 3');
copy.rules.forEach((r, i) => { keysExactly(r, ['heading', 'text'], `rules[${i}]`); str(r.heading, `rules[${i}].heading`); str(r.text, `rules[${i}].text`); });
keysExactly(copy.urgent, ['heading', 'text'], 'urgent');
str(copy.urgent.heading, 'urgent.heading');
str(copy.urgent.text, 'urgent.text');

const body = JSON.stringify(copy, null, 2) + '\n';
if (Buffer.byteLength(body, 'utf8') > MAX_OUT) fail(`output is over ${MAX_OUT} bytes`);
const dest = path.join(outDir, 'copy', 'pain-copy.json');
fs.mkdirSync(path.dirname(dest), { recursive: true });
fs.writeFileSync(dest, body, 'utf8');
console.log(`extract-pain-copy: wrote ${dest}`);
