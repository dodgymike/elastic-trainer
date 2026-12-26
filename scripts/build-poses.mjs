#!/usr/bin/env node
// Turns the sandboxed child's raw output into the committed poses asset, treating it as untrusted.
// Usage: node scripts/build-poses.mjs <raw.json> <assetsDir>   (writes <assetsDir>/diagrams/first-chair-poses.json)
import { openSync, readSync, fstatSync, closeSync, writeFileSync, mkdirSync } from 'node:fs';
import { join, resolve } from 'node:path';

process.on('uncaughtException', () => process.exit(1));
process.on('unhandledRejection', () => process.exit(1));
const fail = msg => { process.stderr.write(`build-poses: ${msg}\n`); process.exit(1); };
const [rawPath, outArg] = process.argv.slice(2);
if (!rawPath || !outArg) { process.stderr.write('usage: build-poses.mjs <raw.json> <assetsDir>\n'); process.exit(2); }
const MAX_RAW = 1024 * 1024, MAX_FILE = 512 * 1024;
const hasOwn = Object.hasOwn, dict = () => Object.create(null);

const fd = openSync(rawPath, 'r');
if (!fstatSync(fd).isFile()) fail('raw output is not a regular file');
const buf = Buffer.alloc(MAX_RAW + 1); let n = 0, r;
while (n < buf.length && (r = readSync(fd, buf, n, buf.length - n, null)) > 0) n += r;
closeSync(fd);
if (n > MAX_RAW) fail('raw output larger than 1 MB');
let data;
try { data = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(buf.subarray(0, n))); } catch { fail('raw output is not JSON'); }

// Control, invisible/format and bidi characters, line/paragraph separators, BOM, and lone surrogates.
const BAD_CHARS = /[\u0000-\u001f\u007f-\u009f\u00ad\u061c\u200b-\u200f\u2028\u2029\u202a-\u202e\u2066-\u2069\ufeff]|[\ud800-\udbff](?![\udc00-\udfff])|(?<![\ud800-\udbff])[\udc00-\udfff]/;
const DIAGRAM_KEY = /^[a-z][a-z0-9]{0,23}(?:_g)?$/;
const isObj = v => v !== null && typeof v === 'object' && !Array.isArray(v);
const str = (v, max, where) => {
  if (typeof v !== 'string' || v.length === 0 || v.length > max) fail(`${where}: expected a string of 1..${max} chars`);
  if (BAD_CHARS.test(v)) fail(`${where}: control, invisible or bidi character, or lone surrogate`);
  return v;
};
const absent = v => v === undefined || v === null || v === 0;
const arr = (v, min, max, where) => {
  if (!Array.isArray(v) || v.length < min || v.length > max) fail(`${where}: expected ${min}..${max} entries`);
  return v;
};
const toDict = (o, re, max, where, value) => {
  if (!isObj(o)) fail(`${where}: expected an object`);
  const ks = Object.keys(o); if (ks.length > max) fail(`${where}: more than ${max} keys`);
  const out = dict();
  for (const k of ks) { if (!re.test(k)) fail(`${where}: bad key`); out[k] = value(o[k], `${where}.${k}`); }
  return out;
};
if (!isObj(data) || Object.keys(data).join() !== 'G') fail('raw output must be exactly {G}');
data = { G: data.G };

// ---------- diagrams ----------
const coord = (v, where) => { if (!Number.isFinite(v) || v < 0 || v > 100) fail(`${where}: coordinate off the 100 x 100 grid`); return v; };
const pt = (s, where) => {
  const v = s.split(',').map(Number);
  if (v.length !== 2) fail(`${where}: bad point`);
  return v.map(n => coord(n, where));
};
const line = (s, where) => {
  if (s === undefined) return null;
  return str(s, 400, where).trim().split(/\s+/).map(p => pt(p, where));
};
const STYLE = Object.assign(dict(), { p: 'prop', w: 'weight', e: 'band', r: 'arrow' });
function pathOps(d, where) {
  str(d, 400, where);
  const tok = d.match(/[A-Za-z]|-?\d*\.?\d+/g) ?? []; const ops = []; let i = 0, cmd = null, x = 0, y = 0;
  const num = () => coord(Number(tok[i++]), where);
  while (i < tok.length) {
    if (/[A-Za-z]/.test(tok[i])) cmd = tok[i++];
    switch (cmd) {
      case 'M': x = num(); y = num(); ops.push({ op: 'M', x, y }); cmd = 'L'; break;
      case 'L': x = num(); y = num(); ops.push({ op: 'L', x, y }); break;
      case 'H': x = num(); ops.push({ op: 'L', x, y }); break;
      case 'V': y = num(); ops.push({ op: 'L', x, y }); break;
      case 'Q': { const cx = num(), cy = num(); x = num(); y = num(); ops.push({ op: 'Q', cx, cy, x, y }); break; }
      default: fail(`${where}: unsupported path command`);
    }
  }
  return ops;
}
function props(svg, where) {
  if (svg === undefined) return [];
  str(svg, 4000, where);
  const out = []; const re = /<(path|circle|rect)\s([^>]*?)\/>/g; let m, used = 0;
  while ((m = re.exec(svg))) {
    used += m[0].length;
    const a = dict();
    for (const q of m[2].matchAll(/([a-z]+)="([^"]*)"/g)) a[q[1]] = q[2];
    if (!hasOwn(a, 'class') || !hasOwn(STYLE, a.class)) fail(`${where}: unknown prop class`);
    const style = STYLE[a.class], n = k => coord(Number(a[k] ?? 0), `${where} ${k}`);
    if (m[1] === 'path') out.push({ shape: 'path', style, ops: pathOps(a.d ?? '', where) });
    else if (m[1] === 'circle') out.push({ shape: 'circle', style, cx: n('cx'), cy: n('cy'), r: n('r') });
    else out.push({ shape: 'rect', style, x: n('x'), y: n('y'), width: n('width'), height: n('height'), rx: n('rx') });
  }
  if (used !== svg.length) fail(`${where}: unparsed prop markup`);
  return out;
}
const POSE_KEYS = ['h', 't', 'a', 'l', 'b', 'k', 'x', 'top'];
const frame = (p, where) => {
  if (!isObj(p)) fail(`${where}: expected an object`);
  for (const k of Object.keys(p)) if (!POSE_KEYS.includes(k)) fail(`${where}: unknown pose key`);
  if (!absent(p.top) && p.top !== 1 && p.top !== true) fail(`${where}: top must be 1 or absent`);
  const f = { head: pt(str(p.h, 20, `${where}.h`), `${where}.h`), torso: line(p.t, `${where}.t`),
    nearArm: line(p.a, `${where}.a`), nearLeg: line(p.l, `${where}.l`),
    farArm: line(p.b, `${where}.b`), farLeg: line(p.k, `${where}.k`), ground: absent(p.top),
    props: props(p.x, `${where}.x`) };
  if (!f.torso) fail(`${where}: no torso`);
  for (const k of Object.keys(f)) if (f[k] === null) delete f[k];
  return f;
};
const diagrams = toDict(data.G, DIAGRAM_KEY, 200, 'G', (frames, w) => arr(frames, 1, 4, w).map((p, i) => frame(p, `${w}[${i}]`)));
const poses = {
  schema: {
    grid: '100 x 100 viewBox, origin top-left, y down',
    entry: 'key -> list of frames (1 or 2, shown side by side). Key "<exercise>_g" is the gym variant; if absent, gym uses the home key.',
    frame: 'head [x,y] filled circle r 6.5; torso/nearArm/nearLeg/farArm/farLeg are polylines [[x,y],...]; ground true draws a line M2 93 H98; ground false means seen from above, with the caption "Seen from above" under the figures.',
    drawOrder: 'ground, props, farLeg, farArm, torso, nearLeg, nearArm, head',
    strokes: 'near limbs and head: ink #13283a, width 5.5 (torso 8); far limbs: ghost #8ba3b3 width 5; ground #b3c6d3 width 2; round caps and joins',
    props: 'shape path (ops M/L/Q, absolute) | circle | rect; style prop = #6d8594 stroke 2.5; weight = flag #d8430f fill; band and arrow = flag #d8430f stroke 3 (highlight)',
  },
  diagrams,
};


// Keep each [x, y] pair on one line so the pose file stays readable.
const posesJson = JSON.stringify(poses, null, 2).replace(/\[\s+(-?[\d.]+),\s+(-?[\d.]+)\s+\]/g, '[$1, $2]') + '\n';
if (Buffer.byteLength(posesJson) > MAX_FILE) fail('poses JSON larger than 512 KB');
const outDir = resolve(outArg);
mkdirSync(join(outDir, 'diagrams'), { recursive: true });
writeFileSync(join(outDir, 'diagrams/first-chair-poses.json'), posesJson);
console.log(`wrote ${Object.keys(diagrams).length} diagrams to ${outDir}`);
