#!/usr/bin/env bash
# Security regression tests for scripts/extract-pain-copy.mjs: hostile pages must fail
# with a non-zero exit, write no output and leave no marker file. Fixtures use invented text.
set -u
here="$(cd "$(dirname "$0")" && pwd)"
extractor="$here/extract-pain-copy.mjs"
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
  const now=S.log[id(wk,dy)]||{}, f=k=>+now[k]||0, a=f('aa'), b=f('bb'), out=[];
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

# expect <name> <want: ok|fail> <body> [extra html] [ease text]
expect() {
  local name="$1" want="$2" body="$3" extra="${4:-}" ease="${5:-Ease text A.}"
  local dir="$work/$name" marker="$work/$name/MARKER"
  mkdir -p "$dir"
  page "$dir/index.html" "${body//MARKER_PATH/$marker}" "$extra" "$ease"
  local start=$SECONDS
  node "$extractor" "$dir/index.html" "$dir/out" > "$dir/log" 2>&1 &
  local pid=$!
  ( sleep 15; kill "$pid" 2>/dev/null ) &  # watchdog: a hang counts as a failure, not a stuck run
  local dog=$!
  wait "$pid"
  local code=$? took=$((SECONDS - start)) ok=1
  kill "$dog" 2>/dev/null; wait "$dog" 2>/dev/null
  [ $took -ge 15 ] && ok=0
  total=$((total + 1))
  if [ "$want" = ok ]; then
    [ $code -eq 0 ] && [ -f "$dir/out/copy/pain-copy.json" ] || ok=0
  else
    [ $code -ne 0 ] && [ ! -e "$dir/out/copy/pain-copy.json" ] || ok=0
  fi
  [ -e "$marker" ] && ok=0
  if [ $ok -eq 1 ]; then pass=$((pass + 1)); echo "PASS $name (exit $code, ${took}s): $(tail -1 "$dir/log")"
  else echo "FAIL $name (exit $code, marker $([ -e "$marker" ] && echo present || echo absent)): $(tail -1 "$dir/log")"; fi
}

# Reaches for the host process; if it got there it would write the marker, or exit 0 as a fallback.
escape="const fs=p.getBuiltinModule?p.getBuiltinModule('fs'):null; if(fs) fs.writeFileSync('MARKER_PATH','x'); else p.exit(0);"

expect control ok ""
expect a-object-constructor fail "const p=S.constructor.constructor('return process')(); $escape"
expect b-function-constructor fail "const p=id.constructor('return process')(); $escape"
expect c-infinite-loop fail "for(;;){}"
expect d-microtask-loop fail "Promise.resolve().then(()=>{for(;;){}});"
expect e-one-megabyte fail "return '<p><strong>Area A at 4.</strong> '+'x'.repeat(1048576)+'</p>';"
expect f-decoy-in-comment fail "" "<!-- function painNote(){ return '' }
}
-->"
expect g-bidi-override fail "" "" "Ease $(printf '\xe2\x80\xae')text A."

echo "$pass of $total extractor tests passed"
[ $pass -eq $total ]
