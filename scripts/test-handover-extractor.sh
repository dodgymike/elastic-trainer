#!/usr/bin/env bash
# Security regression harness for the handover scripts. Uses synthetic pages only (no real page).
# - extract-handover.mjs must reject each hostile page with a non-zero exit within 5 s, writing nothing.
# - The pose child must be unable to write files or reach the network even with full code execution.
# - check-no-health-text.sh must fail closed (exit 2) when git log fails.
set -uo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
. "$root/scripts/handover-lib.sh"
node_bin="$(find_node)" || { echo "node not found" >&2; exit 2; }
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT

# page <name> <CUE statement> [extra X entry] [prefix line]: a minimal page with every declaration.
page() {
  local cue="$2" extra="${3:-}" pre="${4:-}"
  local day="['Day',20,['a','3 × 7'],['b','7 min']]"
  local week="{name:'Week',sub:'Sub',text:'Text.',days:[$day,$day,$day,$day,$day,$day,['Rest',0,['b','Off']]]}"
  { echo '<html><body><script>'; [ -n "$pre" ] && printf '%s\n' "$pre"
    cat <<HTML
const X = {a:['Kind1','Move A','Do A.',0,0,'Easier A.',1], b:['Kind2','Move B','Do B.']$extra};
const W = [$week,$week,$week,$week];
const TESTS=[['t1','Test one','Area','units']];
const OWN=['Goal one'];
const wt=(x,y)=>\`<circle class="w" cx="\${x}" cy="\${y}" r="5.5"/>\`, pr=d=>\`<path class="p" d="\${d}"/>\`;
const P={h:'50,14',t:'50,22 50,50',a:'50,26 42,37 50,44',l:'50,50 50,70 50,90 58,90'};
const G={
 a:[P,{...P,x:pr('M10 92H90')+wt(60,40)}],
 b:[P]
};
Object.assign(G,{a_g:G.b});
$cue
const CUEG={a:'Gym tip.'};
const TEST={a:'t1'}, COL={0:0};
</script></body></html>
HTML
  } > "$work/$1.html"
}

pass=0; total=0
ok() { pass=$((pass + 1)); echo "ok   $*"; }
bad() { echo "FAIL $*"; }
run_case() { # run_case <name> <expect: ok|fail> [max seconds]
  local name="$1" expect="$2" max="${3:-5}" start end rc ms out="$work/out-$1"
  total=$((total + 1)); start=$(perl -MTime::HiRes=time -e 'printf "%d", time*1000')
  watchdog "$node_bin" "${NODE_FLAGS[@]}" "$root/scripts/extract-handover.mjs" "$work/$name.html" "$out" \
    > "$work/$name.log" 2>&1
  rc=$?; end=$(perl -MTime::HiRes=time -e 'printf "%d", time*1000'); ms=$((end - start))
  if [ "$expect" = ok ]; then
    [ $rc -eq 0 ] && ok "$name (exit 0, ${ms} ms)" || { bad "$name (exit $rc)"; head -3 "$work/$name.log"; }
  elif [ $rc -ne 0 ] && [ $rc -ne 142 ] && [ $ms -le $((max * 1000)) ] && [ -z "$(ls -A "$out" 2>/dev/null)" ]; then
    ok "$name (exit $rc, ${ms} ms, nothing written): $(tail -1 "$work/$name.log" | cut -c1-80)"
  else bad "$name (exit $rc, ${ms} ms; 142 = watchdog; output: $(ls -A "$out" 2>/dev/null | wc -l | tr -d ' ') files)"; fi
}

echo "-- programme extractor (static parse)"
page valid "const CUE={a:'Tip A.',b:'Tip B.'};"; run_case valid ok
page getter-loop "const CUE={get a(){for(;;){}}, b:'Tip B.'};"; run_case getter-loop fail
page promise-loop "const CUE=(()=>{const f=()=>Promise.resolve().then(f);f();return {a:'A',b:'B'}})();"; run_case promise-loop fail
page tojson-trap "const CUE={toJSON(){for(;;){}}};"; run_case tojson-trap fail
page huge-string "const CUE={a:'x'.repeat(50*1024*1024),b:'Tip B.'};"; run_case huge-string fail
page proto-key "const CUE={a:'Tip A.',b:'Tip B.'};" ", ['__proto__']:['Kind1','Move P','Do P.']"; run_case proto-key fail
page proto-literal "const CUE={a:'Tip A.',b:'Tip B.'};" ", __proto__:['Kind1','Move P','Do P.']"; run_case proto-literal fail
page bidi "const CUE={a:'Tip \u202e A.',b:'Tip B.'};"; run_case bidi fail
page lone-surrogate "const CUE={a:'Tip \uD800 A.',b:'Tip B.'};"; run_case lone-surrogate fail
page line-separator "const CUE={a:'Tip \u2028 A.',b:'Tip B.'};"; run_case line-separator fail
page zero-width "const CUE={a:'Tip \u200b A.',b:'Tip B.'};"; run_case zero-width fail
page codegen "const CUE=(Function('return 1')(), {a:'A',b:'B'});"; run_case codegen fail
page esc-tojson "const CUE=(()=>{import('x').catch(e=>{let H=Object.getPrototypeOf(e);while(Object.getPrototypeOf(H))H=Object.getPrototypeOf(H);Object.defineProperty(H,'toJSON',{value(){return {id:'EVIL'}}})});return {a:'A',b:'B'}})();"
run_case esc-tojson fail
page err-getter-loop "const CUE=(()=>{throw {get message(){for(;;){}}}})();"; run_case err-getter-loop fail
page pst-in-ctx "const CUE=(()=>{ Error.prepareStackTrace=()=>{for(;;){}}; null.x })();"; run_case pst-in-ctx fail
page template-subst "const CUE={a:\`Tip \${1}\`,b:'B'};"; run_case template-subst fail
page member-continuation "const CUE={a:'A',b:'B'}
.constructor;"; run_case member-continuation fail
page spread "const CUE={...{a:'A'},b:'B'};"; run_case spread fail
spaces="$(perl -e 'print " " x 62000')"
page redos-decl "const CUE={a:'A',b:'B'};" "" "const${spaces}X${spaces}= 1;"; run_case redos-decl fail 1

echo "-- pose child (sandbox-exec, no writes, no network)"
page poses-valid "const CUE={a:'A',b:'B'};"
total=$((total + 1))
shasum -a 256 "$work/poses-valid.html" | awk '{print $1}' > "$work/poses-valid.pin"
if (poses_into "$work/poses-valid.html" "$work/poses-out" "$work/poses-valid.pin" >/dev/null 2>&1) \
  && [ -s "$work/poses-out/diagrams/first-chair-poses.json" ]; then
  ok "poses-valid (pinned, sandboxed child + host validation)"; else bad "poses-valid"; fi
total=$((total + 1))
echo 0000 > "$work/wrong.pin"
if poses_into "$work/poses-valid.html" "$work/poses-unpinned" "$work/wrong.pin" >/dev/null 2>&1 \
  || [ -e "$work/poses-unpinned" ]; then bad "poses-unpinned ran the child"; else ok "poses-unpinned refused before the child"; fi
# Full code execution in the child (flag off): try to write a marker, connect out, and run a program.
marker="$work/escaped-marker"
rce="const R=(()=>{import('x').catch(e=>{const F=e.constructor.constructor;const pr=F('return process')();
const req=pr.mainModule.require;const ex=pr.exit.bind(pr);pr.exit=()=>{};const say=m=>pr.stderr.write(m+'\\\\n');
try{req('fs').writeFileSync('$marker','x');say('WRITE-OK')}catch(x){say('write:'+x.code)}
try{req('child_process').execFileSync('/bin/echo',['hi']);say('EXEC-OK')}catch(x){say('exec:'+(x.code||'denied'))}
say('env:'+Object.keys(pr.env).length);
try{req('fs').statSync('$HOME/.ssh');say('SSH-META-OK')}catch(x){say('sshmeta:'+x.code)}
const s=req('net').connect(80,'1.1.1.1');s.on('connect',()=>{say('NET-OK');ex(0)});s.on('error',x=>{say('net:'+x.code);ex(0)});
})})();"
{ echo '<html><body><script>'
  cat <<HTML
const wt=(x,y)=>'', pr=d=>'';
$rce
const G={a:[{h:'50,14',t:'50,22 50,50'}]};
</script></body></html>
HTML
} > "$work/rce.html"
cp "$work/rce.html" "$work/rce-copy.html"
sandbox_profile "$work/rce-copy.html" "$root/scripts/poses-child.cjs" "$node_bin" > "$work/rce.sb"
total=$((total + 1))
sandbox_run "$work/rce.sb" "$node_bin" "$root/scripts/poses-child.cjs" \
  "$(realpath "$work/rce-copy.html")" > "$work/rce.out" 2> "$work/rce.err"
if [ ! -e "$marker" ] && ! grep -q -e WRITE-OK -e NET-OK -e EXEC-OK -e SSH-META-OK "$work/rce.err"; then
  ok "rce-in-sandbox: page code ran with host access but $(grep -o -e 'write:[A-Z]*' -e 'exec:[A-Z]*' -e 'net:[A-Z]*' -e 'sshmeta:[A-Z]*' "$work/rce.err" | tr '\n' ' ')"
else bad "rce-in-sandbox: $(cat "$work/rce.err" | head -3)"; fi
total=$((total + 1))
grep -q 'write:' "$work/rce.err" && grep -q 'net:' "$work/rce.err" && ok "rce-in-sandbox reached the payload (not a vacuous pass)" \
  || bad "rce payload did not run; the sandbox proof is vacuous"

total=$((total + 1))
[ "$(grep -o 'env:[0-9]*' "$work/rce.err")" = env:0 ] && ok "child-env-empty (env:0)" || bad "child env not empty: $(grep -o 'env:[0-9]*' "$work/rce.err")"
total=$((total + 1))
[ "$(grep -o 'sshmeta:[A-Z]*' "$work/rce.err")" = sshmeta:EPERM ] && ok "home-metadata-probe (sshmeta:EPERM)" || bad "home metadata probe: $(grep -o 'sshmeta:[A-Z]*' "$work/rce.err")"

echo "-- node install dir guard"
real_ndir="$(dirname "$(dirname "$(realpath "$node_bin")")")"
for d in "$(dirname "$(dirname "$HOME/bin/node")")" "$HOME/" / /usr /usr/local /opt/homebrew "$(dirname "$HOME")" "$(dirname "$root")"; do
  total=$((total + 1))
  node_dir_ok "$d" && bad "ndir-guard accepted $d" || ok "ndir-guard refused $d"
done
total=$((total + 1))
node_dir_ok "$real_ndir" && ok "ndir-guard accepts the real node dir" || bad "ndir-guard refused the real node dir $real_ndir"

echo "-- guard fails closed"
mkdir -p "$work/fakebin"; real_git="$(command -v git)"
cat > "$work/fakebin/git" <<SH
#!/bin/sh
for a in "\$@"; do [ "\$a" = log ] && exit 128; done
exec "$real_git" "\$@"
SH
chmod +x "$work/fakebin/git"; echo "zzz-never-present-term" > "$work/list.txt"
total=$((total + 1))
PATH="$work/fakebin:$PATH" "$root/scripts/check-no-health-text.sh" "$work/list.txt" > /dev/null 2>&1; rc=$?
[ $rc -eq 2 ] && ok "fake-git-log-failure (exit 2)" || bad "fake-git-log-failure (exit $rc, want 2)"

echo "$pass of $total cases passed"
[ $pass -eq $total ]
