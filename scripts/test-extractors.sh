#!/usr/bin/env bash
# Security regression tests for scripts/extract-pain-copy.mjs: hostile pages must fail
# with a non-zero exit, write no output and leave no marker file. Fixtures use invented text.
# Usage: scripts/test-extractors.sh [extractor.mjs]  (defaults to the one next to this script)
set -u
here="$(cd "$(dirname "$0")" && pwd)"
extractor="${1:-$here/extract-pain-copy.mjs}"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
pass=0; total=0

# page <file> <painNote body> <extra html> <area A ease text>
page() {
  local file="$1" body="$2" extra="$3" ease="$4"
  cat > "$file" <<EOF
<!doctype html><html><body>
<details class="fold" id="f-pain"><summary>Panel title</summary>
  <div class="rules">
    <div><h3>Rule one</h3><p>Rule one text.</p></div>
    <div><h3>Rule two</h3><p>Rule two text.</p></div>
    <div><h3>Rule three</h3><p>Rule three text.</p></div>
  </div>
  <p style="margin:0"><strong>Urgent heading</strong> Urgent text.</p>
  <p>General note.</p>
</details>
$extra
<script>
function painNote(){
  const now=S.log[id(wk,dy)]||{}, i=wk*7+dy-1, prev=i>=0?S.log[id(i/7|0,i%7)]||{}:{};
  const f=k=>Math.max(+now[k]||0,+prev[k]||0), a=f('aa'), b=f('bb'), out=[];
  $body
  const stop='Stop text.';
  if(a>5) out.push(\`<strong>Area A at \${a}.</strong> \${stop}\`);
  else if(a>3) out.push(\`<strong>Area A at \${a}.</strong> $ease\`);
  if(b>5) out.push(\`<strong>Area B at \${b}.</strong> \${stop}\`);
  else if(b>3) out.push(\`<strong>Area B at \${b}.</strong> Ease text B.\`);
  return out.map(t=>\`<p>\${t}</p>\`).join('');
}
const opts=()=>'<option value="">None</option>';
const form=\`<label>Area A, 0–10<select id="l-aa" data-l="aa"></select></label><label>Area B, 0–10<select id="l-bb" data-l="bb"></select></label>\`;
</script>
</body></html>
EOF
}

now_ms() { perl -MTime::HiRes=time -e 'printf "%d", time * 1000'; }

# check <name> <want: ok|fail> <page path> [max ms]: runs the extractor under a 5 s watchdog.
check() {
  local name="$1" want="$2" file="$3" max="${4:-5000}"
  local dir="$work/$name" marker="$work/$name/MARKER"
  mkdir -p "$dir"
  local t0; t0=$(now_ms)
  node "$extractor" "$file" "$dir/out" > "$dir/log" 2>&1 &
  local pid=$!
  ( sleep 5; kill "$pid" 2>/dev/null ) >/dev/null 2>&1 &  # watchdog: a hang counts as a failure
  local dog=$!
  wait "$pid"
  local code=$? ok=1
  local ms=$(( $(now_ms) - t0 ))
  pkill -P "$dog" 2>/dev/null; kill "$dog" 2>/dev/null; wait "$dog" 2>/dev/null
  [ $ms -ge "$max" ] && ok=0
  total=$((total + 1))
  if [ "$want" = ok ]; then
    [ $code -eq 0 ] && [ -f "$dir/out/copy/pain-copy.json" ] || ok=0
  else
    [ $code -ne 0 ] && [ ! -e "$dir/out/copy/pain-copy.json" ] || ok=0
  fi
  [ -e "$marker" ] && ok=0
  if [ $ok -eq 1 ]; then pass=$((pass + 1)); echo "PASS $name (exit $code, ${ms}ms): $(tail -1 "$dir/log")"
  else echo "FAIL $name (exit $code, ${ms}ms, marker $([ -e "$marker" ] && echo present || echo absent)): $(tail -1 "$dir/log")"; fi
}

# expect <name> <want: ok|fail> <body> [extra html] [ease text]
expect() {
  local name="$1" want="$2" body="$3" extra="${4:-}" ease="${5:-Ease text A.}"
  local dir="$work/$name" marker="$work/$name/MARKER"
  mkdir -p "$dir"
  page "$dir/index.html" "${body//MARKER_PATH/$marker}" "$extra" "$ease"
  check "$name" "$want" "$dir/index.html"
}

# flood <name> <find> <replace-prefix> <unit> [suffix]: grows the control page to the 256 KB cap
# by repeating <unit> after <replace-prefix> in place of <find>; must be rejected in under 1 s.
CAP=$((256 * 1024 - 64))
flood() {
  local name="$1" dir="$work/$1"
  mkdir -p "$dir"
  node -e '
    const fs = require("fs");
    const [src, dest, find, prefix, unit, suffix, cap] = process.argv.slice(1);
    const base = fs.readFileSync(src, "utf8");
    if (!base.includes(find)) { console.error("flood: find text missing"); process.exit(2); }
    const room = +cap - base.length - prefix.length - suffix.length;
    const page = base.replace(find, prefix + unit.repeat(Math.floor(room / unit.length)) + suffix);
    fs.writeFileSync(dest, page);
  ' "$work/control/index.html" "$dir/index.html" "$2" "$3" "$4" "${5:-}" "$CAP" || { total=$((total + 1)); echo "FAIL $name: could not build"; return; }
  check "$name" fail "$dir/index.html" 1000
}

# Reaches for the host process; if it got there it creates the marker file (513 = O_WRONLY|O_CREAT).
escape="const b=p.binding('fs'); b.open('MARKER_PATH',513,420,undefined,{path:'MARKER_PATH'});"

expect control ok ""
expect a-object-constructor fail "const p=S.constructor.constructor('return process')(); $escape"
expect b-function-constructor fail "const p=id.constructor('return process')(); $escape"
expect c-infinite-loop fail "for(;;){}"
expect d-microtask-loop fail "Promise.resolve().then(()=>{for(;;){}});"
expect e-one-megabyte fail "" "" "$(head -c 1048576 /dev/zero | tr '\0' x)"
expect f-decoy-in-comment fail "" "<!-- function painNote(){ return '' }
}
-->"
expect g-bidi-override fail "" "" "Ease $(printf '\xe2\x80\xae')text A."
expect h-dynamic-import fail "import('x').catch(e=>{const p=e.constructor.constructor('return process')(); $escape});"
expect i-throwing-getter fail "throw {get stack(){for(;;){}}};"
expect j-placeholder-expression fail "" "" "Ease \${process.exit(0)} text A."

# Bounded time (ReDoS) at the page cap.
flood k-rules-h3-flood '<div class="rules">' $'<div class="rules">\n' '<div><h3></h3><p>'
flood l-rules-newline-flood '<div class="rules">' '<div class="rules">' $'\n' 'x'
flood m-unclosed-script-flood '</body></html>' '</body></html>' '<script>'
flood n-summary-flood '<summary>Panel title</summary>' '<summary>Panel title' '</summary>'
flood o-strong-flood '  <p>General note.</p>' '  <p>General note.</p><p><strong>' '</strong> '

# Not a regular file: neither may hang or read without bound.
mkdir -p "$work/p-dev-zero" && ln -s /dev/zero "$work/p-dev-zero/index.html"
check p-symlink-to-dev-zero fail "$work/p-dev-zero/index.html" 1000
mkdir -p "$work/q-fifo" && mkfifo "$work/q-fifo/index.html"
check q-fifo fail "$work/q-fifo/index.html" 1000

# The output path is a symlink: refuse rather than write through it.
mkdir -p "$work/r-dest-symlink/out/copy" && ln -s "$work/r-dest-symlink/MARKER" "$work/r-dest-symlink/out/copy/pain-copy.json"
check r-dest-symlink fail "$work/control/index.html" 1000

echo "$pass of $total extractor tests passed"
[ $pass -eq $total ]
