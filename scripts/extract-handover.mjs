#!/usr/bin/env node
// Extracts the 28-day programme from the designer page WITHOUT running any page code.
// Usage: node scripts/extract-handover.mjs <index.html> <outDir>   (writes <outDir>/programmes/first-chair-28d.json)
// The page is untrusted: the named declarations must be plain literals, parsed by a linear parser
// that rejects anything else (calls, member access, operators, spread, functions, ${...}).
import { openSync, readSync, fstatSync, closeSync, writeFileSync, mkdirSync } from 'node:fs';
import { join, resolve } from 'node:path';

process.on('uncaughtException', () => process.exit(1));
process.on('unhandledRejection', () => process.exit(1));
const fail = msg => { process.stderr.write(`extract-handover: ${msg}\n`); process.exit(1); };
const args = process.argv.slice(2);
if (args.length !== 2) { process.stderr.write('usage: extract-handover.mjs <index.html> <outDir>\n'); process.exit(2); }
const [htmlPath, outArg] = args;
const outDir = resolve(outArg);

const MAX_PAGE = 2 * 1024 * 1024, MAX_FILE = 512 * 1024, MAX_DEPTH = 32;
const hasOwn = Object.hasOwn;
const dict = () => Object.create(null);

// ---------- bounded read of a regular file ----------
function readPage(path) {
  let fd;
  try { fd = openSync(path, 'r'); } catch { fail('cannot open page'); }
  if (!fstatSync(fd).isFile()) fail('page is not a regular file');
  const buf = Buffer.alloc(MAX_PAGE + 1); let n = 0, r;
  while (n < buf.length && (r = readSync(fd, buf, n, buf.length - n, null)) > 0) n += r;
  closeSync(fd);
  if (n > MAX_PAGE) fail('page larger than 2 MB');
  try { return new TextDecoder('utf-8', { fatal: true }).decode(buf.subarray(0, n)); } catch { fail('page is not UTF-8'); }
}
const html = readPage(htmlPath);

// ---------- the single inline script, by indexOf (linear) ----------
const OPEN = '<script>', CLOSE = '</script>';
const s0 = html.indexOf(OPEN);
if (s0 < 0 || html.indexOf(OPEN, s0 + 1) >= 0) fail('expected exactly one inline <script>');
const s1 = html.indexOf(CLOSE, s0);
if (s1 < 0) fail('unterminated <script>');
const src = html.slice(s0 + OPEN.length, s1);

// ---------- linear line scan for column-0 declarations ----------
const isIdStart = c => (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c === '_' || c === '$';
const isIdChar = c => isIdStart(c) || (c >= '0' && c <= '9');
const lineOf = i => { let n = 1; for (let k = src.indexOf('\n'); k >= 0 && k < i; k = src.indexOf('\n', k + 1)) n++; return n; };
function declarations() {
  const out = [];
  for (let at = 0; at < src.length;) {
    const eol = src.indexOf('\n', at), end = eol < 0 ? src.length : eol;
    for (const kw of ['const', 'let', 'var']) {
      if (!src.startsWith(kw, at)) continue;
      let i = at + kw.length;
      if (src[i] !== ' ' && src[i] !== '\t') continue;
      while (i < end && (src[i] === ' ' || src[i] === '\t')) i++;
      const n0 = i;
      while (i < end && isIdChar(src[i])) i++;
      if (i > n0 && isIdStart(src[n0])) out.push({ name: src.slice(n0, i), at });
    }
    at = end + 1;
  }
  return out;
}

// ---------- strict literal parser ----------
// Grammar: object/array/string/number/true/false/null, unary minus on numbers, templates without
// ${...}, and references to earlier parsed constants. One pass, bounded nesting.
function parseStatement(at, env) {
  let i = at;
  const err = what => fail(`line ${lineOf(i)}: ${what} (only plain literals are allowed)`);
  // Skips spaces and comments; reports whether a newline was crossed.
  const ws = () => {
    let nl = false;
    for (;;) {
      const c = src[i];
      if (c === ' ' || c === '\t' || c === '\r') i++;
      else if (c === '\n') { nl = true; i++; }
      else if (c === '/' && src[i + 1] === '/') { const e = src.indexOf('\n', i); i = e < 0 ? src.length : e; }
      else if (c === '/' && src[i + 1] === '*') {
        const e = src.indexOf('*/', i + 2); if (e < 0) err('unterminated comment');
        if (src.slice(i, e).includes('\n')) nl = true; i = e + 2;
      } else return nl;
    }
  };
  const ident = () => {
    if (!isIdStart(src[i] ?? '')) return null;
    const s = i; while (i < src.length && isIdChar(src[i])) i++;
    return src.slice(s, i);
  };
  const hex = (n) => {
    const h = src.slice(i, i + n);
    if (h.length !== n || !/^[0-9a-fA-F]+$/.test(h)) err('bad escape');
    i += n; return parseInt(h, 16);
  };
  const quoted = (q) => {
    i++; let out = '';
    for (;;) {
      if (i >= src.length) err('unterminated string');
      const c = src[i];
      if (c === q) { i++; return out; }
      if (q === '`' && c === '$' && src[i + 1] === '{') err('template substitution');
      if (c === '\r' || (c === '\n' && q !== '`')) err('line break in string');
      if (c !== '\\') { out += c; i++; continue; }
      const e = src[i + 1]; i += 2;
      const simple = { n: '\n', t: '\t', r: '\r', b: '\b', f: '\f', v: '\v', 0: '\0', '\\': '\\', "'": "'", '"': '"', '`': '`', $: '$' };
      if (e === 'x') out += String.fromCharCode(hex(2));
      else if (e === 'u' && src[i] === '{') {
        const close = src.indexOf('}', i); if (close < 0 || close - i > 7) err('bad escape');
        const cp = parseInt(src.slice(i + 1, close), 16);
        if (!/^[0-9a-fA-F]{1,6}$/.test(src.slice(i + 1, close)) || cp > 0x10ffff) err('bad escape');
        out += String.fromCodePoint(cp); i = close + 1;
      } else if (e === 'u') out += String.fromCharCode(hex(4));
      else if (e === '0' && /[0-9]/.test(src[i] ?? '')) err('octal escape');
      else if (hasOwn(simple, e)) out += simple[e];
      else err('unsupported escape');
    }
  };
  const number = () => {
    const s = i;
    if (src[i] === '-') i++;
    const d0 = i; while (src[i] >= '0' && src[i] <= '9') i++;
    if (i === d0) err('expected a number after unary minus');
    if (src[d0] === '0' && i - d0 > 1) err('leading zero');
    if (src[i] === '.') { i++; const f = i; while (src[i] >= '0' && src[i] <= '9') i++; if (i === f) err('bad number'); }
    if (src[i] === 'e' || src[i] === 'E') {
      i++; if (src[i] === '+' || src[i] === '-') i++;
      const f = i; while (src[i] >= '0' && src[i] <= '9') i++; if (i === f) err('bad number');
    }
    if (isIdChar(src[i] ?? '')) err('bad number');
    return Number(src.slice(s, i));
  };
  const value = (depth) => {
    if (depth > MAX_DEPTH) err('nesting too deep');
    ws();
    const c = src[i];
    if (c === '{') {
      i++; const o = dict();
      for (;;) {
        ws();
        if (src[i] === '}') { i++; return o; }
        let k;
        if (src[i] === "'" || src[i] === '"') k = quoted(src[i]);
        else if (src[i] >= '0' && src[i] <= '9') k = String(number());
        else { k = ident(); if (k === null) err('unsupported object key'); }
        if (k === '__proto__') err('__proto__ key');
        ws(); if (src[i] !== ':') err('expected ":" (no shorthand, methods, getters or spread)');
        i++; o[k] = value(depth + 1);
        ws();
        if (src[i] === ',') { i++; continue; }
        if (src[i] === '}') { i++; return o; }
        err('expected "," or "}"');
      }
    }
    if (c === '[') {
      i++; const a = [];
      for (;;) {
        ws();
        if (src[i] === ']') { i++; return a; }
        if (src[i] === ',') err('array hole');
        a.push(value(depth + 1));
        ws();
        if (src[i] === ',') { i++; continue; }
        if (src[i] === ']') { i++; return a; }
        err('expected "," or "]"');
      }
    }
    if (c === "'" || c === '"' || c === '`') return quoted(c);
    if (c === '-' || (c >= '0' && c <= '9')) return number();
    const id = ident();
    if (id === null) err('unsupported expression');
    if (id === 'true') return true;
    if (id === 'false') return false;
    if (id === 'null') return null;
    if (hasOwn(env, id)) return env[id];
    err('reference to a name that is not an earlier literal constant');
  };

  const kw = ident(); if (kw !== 'const') err('expected const');
  const decls = [];
  for (;;) {
    ws();
    const nm = ident(); if (nm === null) err('expected a name');
    ws(); if (src[i] !== '=') err('expected "="'); i++;
    if (src[i] === '=' || src[i] === '>') err('unsupported expression');
    const v = value(0);
    decls.push([nm, v]);
    const nl = ws();
    if (src[i] === ',') { i++; continue; }
    if (src[i] === ';' || i >= src.length) break;
    // A newline ends the statement only if the next line cannot continue the expression.
    if (nl && !'.([+-*/%?&|^<>=,`!~'.includes(src[i])) break;
    err('expected "," or ";" after a value');
  }
  return decls;
}

// ---------- pick and parse the programme declarations ----------
const WANT = ['X', 'W', 'CUE', 'CUEG', 'TESTS', 'TEST', 'OWN'];
const all = declarations();
const starts = WANT.map(nm => {
  const hits = all.filter(d => d.name === nm);
  if (hits.length !== 1) fail(`expected one top-level declaration of ${nm}, found ${hits.length}`);
  return hits[0].at;
}).sort((a, b) => a - b);
const env = dict();
for (const at of [...new Set(starts)]) for (const [nm, v] of parseStatement(at, env)) {
  if (hasOwn(env, nm)) fail(`${nm} declared twice`);
  env[nm] = v;
}
const data = dict();
for (const nm of WANT) data[nm] = env[nm];
data.COL = hasOwn(env, 'COL') ? env.COL : null;

// ---------- validation helpers ----------
// Control, invisible/format and bidi characters, line/paragraph separators, BOM, and lone surrogates.
const BAD_CHARS = /[\u0000-\u001f\u007f-\u009f\u00ad\u061c\u200b-\u200f\u2028\u2029\u202a-\u202e\u2066-\u2069\ufeff]|[\ud800-\udbff](?![\udc00-\udfff])|(?<![\ud800-\udbff])[\udc00-\udfff]/;
const KEY = /^[a-z][a-z0-9]{0,23}$/;
const isObj = v => v !== null && typeof v === 'object' && !Array.isArray(v) && Object.getPrototypeOf(v) === null;
const str = (v, max, where) => {
  if (typeof v !== 'string' || v.length === 0 || v.length > max) fail(`${where}: expected a string of 1..${max} chars`);
  if (BAD_CHARS.test(v)) fail(`${where}: control, invisible or bidi character, or lone surrogate`);
  return v;
};
const name = (v, where) => str(v, 80, where), text = (v, where) => str(v, 2000, where);
const absent = v => v === undefined || v === null || v === 0;
const arr = (v, min, max, where) => {
  if (!Array.isArray(v) || v.length < min || v.length > max) fail(`${where}: expected ${min}..${max} entries`);
  return v;
};
const keys = (o, re, max, where) => {
  if (!isObj(o)) fail(`${where}: expected an object`);
  const ks = Object.keys(o);
  if (ks.length > max) fail(`${where}: more than ${max} keys`);
  for (const k of ks) if (!re.test(k)) fail(`${where}: bad key`);
  return ks;
};
const exactKeys = (o, want, where) => {
  if (!isObj(o)) fail(`${where}: expected an object`);
  const ks = Object.keys(o).sort();
  if (ks.join() !== [...want].sort().join()) fail(`${where}: keys must be exactly ${want}`);
};
const toDict = (o, re, max, where, value) => {
  const out = dict();
  for (const k of keys(o, re, max, where)) out[k] = value(o[k], `${where}.${k}`);
  return out;
};
exactKeys(data, ['X', 'W', 'CUE', 'CUEG', 'TESTS', 'TEST', 'OWN', 'COL'], 'page data');

// ---------- programme ----------
const exercises = dict();
for (const key of keys(data.X, KEY, 200, 'X')) {
  const x = arr(data.X[key], 3, 7, `X.${key}`), w = `X.${key}`;
  const homeName = name(x[1], `${w} home name`), homeHow = text(x[2], `${w} home how-to`);
  if (x.length > 6 && !absent(x[6]) && x[6] !== 1) fail(`${w}: logs weight must be 1 or absent`);
  exercises[key] = {
    kind: name(x[0], `${w} kind`), homeName, homeHow,
    gymName: absent(x[3]) ? homeName : name(x[3], `${w} gym name`),
    gymHow: absent(x[4]) ? homeHow : text(x[4], `${w} gym how-to`),
    easier: absent(x[5]) ? null : text(x[5], `${w} easier`),
    logsWeight: !!x[6],
  };
}
const exercise = (k, where) => { if (typeof k !== 'string' || !hasOwn(exercises, k)) fail(`${where}: unknown exercise`); return k; };
const weeks = arr(data.W, 4, 4, 'W').map((wk, wi) => {
  exactKeys(wk, ['name', 'sub', 'text', 'days'], `W[${wi}]`);
  return {
    name: name(wk.name, `W[${wi}].name`), sub: name(wk.sub, `W[${wi}].sub`), text: text(wk.text, `W[${wi}].text`),
    days: arr(wk.days, 7, 7, `W[${wi}].days`).map((d, di) => {
      const w = `W[${wi}].days[${di}]`;
      arr(d, 3, 22, w);
      const [title, minutes, ...items] = d;
      if (!Number.isInteger(minutes) || minutes < 0 || minutes > 300) fail(`${w}: minutes must be an integer 0..300`);
      return {
        title: name(title, `${w} title`), minutes,
        items: items.map((it, ii) => {
          arr(it, 2, 2, `${w} item ${ii}`);
          return { exercise: exercise(it[0], `${w} item ${ii}`), dose: name(it[1], `${w} item ${ii} dose`) };
        }),
      };
    }),
  };
});
const cueValue = (v, w) => text(v, w);
const cues = toDict(data.CUE, KEY, 200, 'CUE', cueValue), gymCues = toDict(data.CUEG, KEY, 200, 'CUEG', cueValue);
for (const k of [...Object.keys(cues), ...Object.keys(gymCues)]) exercise(k, `cue ${k}`);
const tests = arr(data.TESTS, 1, 20, 'TESTS').map((t, i) => {
  arr(t, 4, 4, `TESTS[${i}]`);
  return { key: str(t[0], 24, `TESTS[${i}] key`), name: name(t[1], `TESTS[${i}] name`),
    area: name(t[2], `TESTS[${i}] area`), unit: name(t[3], `TESTS[${i}] unit`) };
});
const testKeys = new Set(tests.map(t => t.key));
const testFeeds = toDict(data.TEST, KEY, 50, 'TEST', (v, w) => {
  if (!testKeys.has(v)) fail(`${w}: unknown test`); return v;
});
for (const k of Object.keys(testFeeds)) exercise(k, `TEST ${k}`);
const testColumns = data.COL === null ? dict() : toDict(data.COL, /^[0-3]$/, 4, 'COL', (v, w) => {
  if (!Number.isInteger(v) || v < 0 || v > 3) fail(`${w}: column must be 0..3`); return v;
});
const ownAchievements = arr(data.OWN, 0, 50, 'OWN').map((s, i) => text(s, `OWN[${i}]`));
const programme = {
  id: 'first-chair-28d',
  source: 'designer handover index.html (X, W, CUE, CUEG, TESTS, TEST, COL, OWN)',
  exercises, weeks, cues, gymCues, tests, testFeeds, testColumns, ownAchievements,
};


const programmeJson = JSON.stringify(programme, null, 2) + '\n';
if (Buffer.byteLength(programmeJson) > MAX_FILE) fail('programme JSON larger than 512 KB');
mkdirSync(join(outDir, 'programmes'), { recursive: true });
writeFileSync(join(outDir, 'programmes/first-chair-28d.json'), programmeJson);
console.log(`wrote ${Object.keys(exercises).length} exercises, ${weeks.length} weeks to ${outDir}`);
