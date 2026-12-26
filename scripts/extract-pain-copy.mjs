#!/usr/bin/env node
// Extracts the designer page's pain-log copy into <outdir>/copy/pain-copy.json (D9: the page stays out of git).
// Usage: node scripts/extract-pain-copy.mjs <index.html> <outdir>
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';

const [htmlPath, outDir] = process.argv.slice(2);
if (!htmlPath || !outDir) fail('usage: node scripts/extract-pain-copy.mjs <index.html> <outdir>');
const html = fs.readFileSync(htmlPath, 'utf8');

function fail(msg) { console.error(`extract-pain-copy: ${msg}`); process.exit(1); }
function need(m, what) { if (!m) fail(`marker not found: ${what}`); return m; }
const decode = s => s.replace(/&nbsp;/g, '\u00a0').replace(/&lt;/g, '<').replace(/&gt;/g, '>')
  .replace(/&quot;/g, '"').replace(/&#39;/g, "'").replace(/&amp;/g, '&');

// --- painNote(): slice the function source and run it in an empty vm context with stubbed state.
const start = need(html.indexOf('function painNote(){') + 1, 'function painNote(){') - 1;
const end = need(html.indexOf('\n}\n', start) + 1, 'end of painNote()') - 1;
const src = html.slice(start, end + 2);
const keys = [...src.matchAll(/f\('(\w+)'\)/g)].map(m => m[1]);
if (keys.length !== 2) fail(`expected 2 pain areas in painNote(), found ${keys.length}`);

function render(scores) {
  const ctx = vm.createContext(Object.create(null));
  ctx.S = { log: { today: Object.fromEntries(keys.map((k, i) => [k, scores[i]])) } };
  ctx.wk = 0; ctx.dy = 0; ctx.id = () => 'today';
  vm.runInContext(src, ctx);
  const out = vm.runInContext('painNote()', ctx);
  return [...out.matchAll(/<p><strong>(.*?)<\/strong> (.*?)<\/p>/g)].map(m => ({ heading: decode(m[1]), text: decode(m[2]) }));
}

const SCORE = 4;
const ease = render([SCORE, SCORE]);
const stopped = render([6, 6]);
if (ease.length !== 2 || stopped.length !== 2) fail('painNote() did not give one line per area at scores 4 and 6');
const headingRe = new RegExp(`^(.*) at ${SCORE}\\.$`);
const labels = ease.map(l => need(l.heading.match(headingRe), `heading "<label> at ${SCORE}."`)[1]);
const headingTemplate = ease[0].heading.replace(labels[0], '{label}').replace(String(SCORE), '{score}');
if (stopped[0].text !== stopped[1].text) fail('stop text differs between areas');

// --- Static HTML: log labels, "not logged" option and the safety panel.
const logLabel = k => decode(need(html.match(new RegExp(`<label>([^<]*)<select [^>]*data-l="${k}"`)), `log label for ${k}`)[1]);
const notLogged = decode(need(html.match(/<option value="">([^<]*)<\/option>/), 'not-logged option')[1]);
const panel = need(html.match(/<details class="fold" id="f-pain"><summary>(.*?)<\/summary>([\s\S]*?)<\/details>/), 'f-pain panel');
const rulesBlock = need(panel[2].match(/<div class="rules">([\s\S]*?)\n\s*<\/div>/), 'rules block');
const rulesHtml = rulesBlock[1];
const afterRules = panel[2].slice(rulesBlock.index + rulesBlock[0].length);
const rules = [...rulesHtml.matchAll(/<div><h3>(.*?)<\/h3><p>(.*?)<\/p><\/div>/g)].map(m => ({ heading: decode(m[1]), text: decode(m[2]) }));
if (rules.length !== 3) fail(`expected 3 rules, found ${rules.length}`);
const urgent = need(afterRules.match(/<p[^>]*><strong>(.*?)<\/strong> (.*?)<\/p>/), 'urgent advice');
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
const dest = path.join(outDir, 'copy', 'pain-copy.json');
fs.mkdirSync(path.dirname(dest), { recursive: true });
fs.writeFileSync(dest, JSON.stringify(copy, null, 2) + '\n', 'utf8');
console.log(`extract-pain-copy: wrote ${dest}`);
