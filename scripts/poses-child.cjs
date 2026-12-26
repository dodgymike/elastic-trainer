#!/usr/bin/env node
'use strict';
// Sandboxed child for the pose diagrams: only run via scripts/handover-lib.sh (sandbox-exec, no
// writes, no network, watchdog). Evaluates the pose helpers and G from a page copy and prints
// JSON on stdout; the parent (build-poses.mjs) treats that output as untrusted bytes.
process.on('uncaughtException', () => process.exit(1));
process.on('unhandledRejection', () => process.exit(1));
const fs = require('node:fs');
const vm = require('node:vm');
const fail = msg => { process.stderr.write(`poses-child: ${msg}\n`); process.exit(1); };
const MAX_PAGE = 2 * 1024 * 1024;

const fd = fs.openSync(process.argv[2], 'r');
if (!fs.fstatSync(fd).isFile()) fail('page is not a regular file');
const buf = Buffer.alloc(MAX_PAGE + 1); let n = 0, r;
while (n < buf.length && (r = fs.readSync(fd, buf, n, buf.length - n, null)) > 0) n += r;
if (n > MAX_PAGE) fail('page larger than 2 MB');
const html = buf.subarray(0, n).toString('utf8');
const s0 = html.indexOf('<script>'), s1 = html.indexOf('</script>', s0);
if (s0 < 0 || s1 < 0 || html.indexOf('<script>', s0 + 1) >= 0) fail('expected exactly one inline <script>');
const src = html.slice(s0 + 8, s1);

// Reads one top-level statement starting at `from`, skipping strings and comments so brackets balance.
// Only the named declarations are scanned, so regex literals elsewhere in the page cannot confuse it.
function statementAt(code, from) {
  let depth = 0, i = from;
  const skipQuoted = q => { i++; while (i < code.length && code[i] !== q) { if (code[i] === '\\') i++; i++; } };
  while (i < code.length) {
    const c = code[i], n = code[i + 1];
    if (c === '/' && n === '/') { while (i < code.length && code[i] !== '\n') i++; continue; }
    if (c === '/' && n === '*') { const e = code.indexOf('*/', i + 2); if (e < 0) break; i = e + 2; continue; }
    if (c === "'" || c === '"' || c === '`') skipQuoted(c);
    else if ('([{'.includes(c)) depth++;
    else if (')]}'.includes(c)) depth--;
    else if (depth === 0 && (c === ';' || c === '\n')) {
      const s = code.slice(from, i + 1).trim();
      if (c === ';' || !/[=,(+]$/.test(s)) return { text: s, end: i + 1 };
    }
    i++;
  }
  fail('unterminated statement');
}

// Linear scan: column-0 `const NAME` lines and the `Object.assign(G,` line.
const isId = c => /[A-Za-z0-9_$]/.test(c);
const starts = name => {
  const out = [];
  for (let at = 0; at < src.length;) {
    const eol = src.indexOf('\n', at), end = eol < 0 ? src.length : eol;
    if (src.startsWith('const', at) && (src[at + 5] === ' ' || src[at + 5] === '\t')) {
      let i = at + 5; while (i < end && (src[i] === ' ' || src[i] === '\t')) i++;
      const n0 = i; while (i < end && isId(src[i])) i++;
      if (src.slice(n0, i) === name) out.push(at);
    }
    at = end + 1;
  }
  return out;
};
const one = name => { const s = starts(name); if (s.length !== 1) fail(`expected one declaration of ${name}`); return statementAt(src, s[0]); };
const wt = one('wt'), g = one('G'), gStart = g.end - g.text.length;
if (gStart <= wt.end) fail('pose helpers not found above G');
const picked = [wt.text];
for (let at = wt.end; ;) {
  let next = at; while (next < src.length && /\s/.test(src[next])) next++;
  if (next >= gStart) break;
  const s = statementAt(src, next); picked.push(s.text); at = s.end;
}
picked.push(g.text);
const alias = src.indexOf('\nObject.assign(G,');
if (alias >= 0) picked.push(statementAt(src, alias + 1).text);

let out;
try {
  const ctx = vm.createContext(Object.create(null),
    { codeGeneration: { strings: false, wasm: false }, microtaskMode: 'afterEvaluate' });
  out = new vm.Script(picked.join('\n') + '\n;JSON.stringify({G})').runInContext(ctx, { timeout: 2000, displayErrors: false });
} catch { fail('page code failed'); }
if (typeof out !== 'string') fail('no JSON');
process.stdout.write(out, () => process.exit(0));
