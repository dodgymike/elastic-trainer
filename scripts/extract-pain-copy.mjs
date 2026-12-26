#!/usr/bin/env node
// Extracts the designer page's pain-log copy into <outdir>/copy/pain-copy.json (D9: the page stays out of git).
// Usage: node scripts/extract-pain-copy.mjs <index.html> <outdir>
// The page is untrusted and NONE of its code is run: painNote() is matched as text against a
// fixed line-by-line shape, and anything else fails closed.
import fs from 'node:fs';
import path from 'node:path';

const MAX_PAGE = 2 * 1024 * 1024;
const MAX_OUT = 64 * 1024;
const MAX_STR = 2000;
const MAX_LABEL = 80;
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
const start = script.indexOf('function painNote(){') + 'function painNote(){'.length;
const end = script.indexOf('\n}\n', start);
if (end === -1) fail('marker not found: end of painNote()');
const noteBody = script.slice(start, end);

// --- Template placeholders: only whitelisted identifiers, never an expression.
const opens = count(noteBody, '${');
const placeholders = [...noteBody.matchAll(/\$\{([^}]*)\}/g)].map(m => m[1]);
if (placeholders.length !== opens) fail('painNote() has an unterminated ${ placeholder');

// --- painNote() must be exactly these statements, in this order. Literal text may not hold ` ' $ \ or <.
const TEXT = "([^`'$\\\\<]*)";
const lines = noteBody.split('\n').map(l => l.trim()).filter(l => l.length > 0);
const expectLine = (i, re, what) => {
  if (i >= lines.length) fail(`painNote() ends early; expected ${what}`);
  const m = lines[i].match(re);
  if (!m) fail(`painNote() line ${i + 1} is not the expected ${what}`);
  return m;
};
if (lines.length !== 8) fail(`painNote() has ${lines.length} statements, expected 8`);
expectLine(0, /^const now=S\.log\[id\(wk,dy\)\]\|\|\{\}, i=wk\*7\+dy-1, prev=i>=0\?S\.log\[id\(i\/7\|0,i%7\)\]\|\|\{\}:\{\};$/, 'state line');
const vars = expectLine(1, /^const f=k=>Math\.max\(\+now\[k\]\|\|0,\+prev\[k\]\|\|0\), ([a-z])=f\('(\w+)'\), ([a-z])=f\('(\w+)'\), out=\[\];$/, 'score line');
const areaVars = [vars[1], vars[3]];
const keys = [vars[2], vars[4]];
if (areaVars[0] === areaVars[1] || ['f', 'i', 't'].includes(areaVars[0]) || ['f', 'i', 't'].includes(areaVars[1])) fail('painNote() area variables clash');
const ALLOWED = new Set([...areaVars, 'stop', 't']);
for (const p of placeholders) if (!ALLOWED.has(p)) fail('painNote() has a non-whitelisted ${...} expression');
const stopText = expectLine(2, new RegExp(`^const stop='${TEXT}';$`), 'stop line')[1];
const areaLines = areaVars.map((v, n) => {
  const stopRe = new RegExp(`^if\\(${v}>5\\) out\\.push\\(\`<strong>${TEXT}( at )\\$\\{${v}\\}(\\.)</strong> \\$\\{stop\\}\`\\);$`);
  const easeRe = new RegExp(`^else if\\(${v}>3\\) out\\.push\\(\`<strong>${TEXT}( at )\\$\\{${v}\\}(\\.)</strong> ${TEXT}\`\\);$`);
  const s = expectLine(3 + 2 * n, stopRe, `stop rule for area ${n + 1}`);
  const e = expectLine(4 + 2 * n, easeRe, `ease rule for area ${n + 1}`);
  if (s[1] !== e[1] || s[2] !== e[2] || s[3] !== e[3]) fail(`area ${n + 1} headings differ between its stop and ease rules`);
  return { label: decode(e[1]), template: `{label}${e[2]}{score}${e[3]}`, ease: decode(e[4]) };
});
expectLine(7, /^return out\.map\(t=>`<p>\$\{t\}<\/p>`\)\.join\(''\);$/, 'return line');
if (areaLines[0].template !== areaLines[1].template) fail('heading shape differs between areas');
const labels = areaLines.map(a => a.label);
const headingTemplate = areaLines[0].template;
const ease = areaLines.map(a => ({ text: a.ease }));
const stopped = [{ text: decode(stopText) }];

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
