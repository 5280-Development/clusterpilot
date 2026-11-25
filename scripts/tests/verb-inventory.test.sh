#!/usr/bin/env bash
# Regression suite for scripts/probes/verb-inventory.sh (REQ-602.5).
#
# Hermetic: builds scratch probe dirs under TMPDIR; no cluster, no server,
# no network — the scan itself issues none either. Bash 3.2-safe.
#
#   scripts/tests/verb-inventory.test.sh
#
# Exit 0 when every check passes, 1 otherwise.

set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCAN="$ROOT/scripts/probes/verb-inventory.sh"

PASS=0; FAIL=0
ok()  { PASS=$((PASS+1)); echo "ok   - $1"; }
bad() { FAIL=$((FAIL+1)); echo "FAIL - $1" >&2; }

expect() { # expect <desc> <actual> <expected>
  if [[ "$2" == "$3" ]]; then ok "$1"
  else bad "$1 — expected [$3], got [$2]"; fi
}

SCRATCH="$(mktemp -d "${TMPDIR:-/tmp}/clusterpilot-verbscan-test.XXXXXX")"
trap 'rm -rf "$SCRATCH"' EXIT

mk_leg() { # mk_leg <name> <body...> — executable probe in $PROBES
  local f="$1"; shift
  printf '%s\n' "$@" > "$PROBES/$f"
  chmod +x "$PROBES/$f"
}

run_scan() { # run_scan -> stdout; rc in $?
  CLUSTERPILOT_PROBE_DIR="$PROBES" "$SCAN" 2>&1
}

echo "== verb-inventory regression suite =="

# ==============================================================================
# 1. counterfactual red: a leg with `curl -X DELETE` FAILs naming file:line;
#    removing it returns PASS (the IMPL task's mandated TDD pair)
# ==============================================================================
PROBES="$SCRATCH/p1"; mkdir -p "$PROBES"
mk_leg 01-dirty.sh '#!/bin/sh' \
  '# a probe leg that mutates' \
  'curl -sS -X DELETE "$ORIGIN/api/clusters/x/kinds/pods/foo"'
mk_leg 02-clean.sh '#!/bin/sh' \
  '# POSTed earlier is fine in comments; GET is the allowed verb' \
  'curl -sS -X GET "$ORIGIN/api/health"'

out="$(run_scan)"; rc=$?
expect "dirty suite exit" "$rc" "1"
echo "$out" | grep -q '01-dirty.sh:3' \
  && ok "FAIL names 01-dirty.sh:3" \
  || bad "violation not named as file:line — got: $out"

rm "$PROBES/01-dirty.sh"
out="$(run_scan)"; rc=$?
expect "clean suite exit after removal" "$rc" "0"
echo "$out" | grep -q 'PASS' && ok "clean suite PASS" || bad "clean suite not PASS"

# ==============================================================================
# 2. exemptions: fixture-* legs, fixture.sh and the scan itself are skipped —
#    but a NON-EXECUTABLE *.sh is still audited (finding 5: legs can source it)
# ==============================================================================
PROBES="$SCRATCH/p2"; mkdir -p "$PROBES"
mk_leg fixture-10-mutate.sh '#!/bin/sh' 'curl -sS -X DELETE "$O/x"'
printf '#!/bin/sh\ncurl -X DELETE "$O/y"\n' > "$PROBES/fixture.sh"   # sourced lib
printf '#!/bin/sh\ncurl -X DELETE "$O/z"\n' > "$PROBES/noexec.sh"    # sourced non-exec lib
cp "$SCAN" "$PROBES/verb-inventory.sh"; chmod +x "$PROBES/verb-inventory.sh"
mk_leg 01-clean.sh '#!/bin/sh' 'curl -sS "$O/api/health"'
out="$(run_scan)"; rc=$?
expect "sourced-lib suite exit" "$rc" "1"
echo "$out" | grep -q 'noexec.sh:2' \
  && ok "non-executable lib audited — noexec.sh:2 flagged" \
  || bad "non-executable lib not audited — got: $out"
echo "$out" | grep -q 'fixture-10-mutate\|fixture.sh\|verb-inventory.sh:' \
  && bad "exempt file reported — got: $out" \
  || ok "fixture-*, fixture.sh, self still skipped"
rm "$PROBES/noexec.sh"
out="$(run_scan)"; rc=$?
expect "suite clean once non-exec lib removed" "$rc" "0"

# ==============================================================================
# 3. .sh call sites: mutating verbs flag; reads + comments do not
# ==============================================================================
PROBES="$SCRATCH/p3"; mkdir -p "$PROBES"
mk_leg 01-edges.sh '#!/bin/sh' \
  '# the DELETE endpoint lives elsewhere' \
  'set -uo pipefail' \
  'request POST "/api/clusters/$ENC/connect"' \
  'request GET "/api/contexts"' \
  'echo "POSTed $REQ_METHOD"' \
  'kubectl config get-contexts -o name' \
  'kubectl --context "$C" get --raw=/readyz' \
  'curl -sS -X GET "$O/api/health"' \
  'curl -sS -G -d "q=1" "$O/api/search"'
mk_leg 02-bad.sh '#!/bin/sh' \
  'request DELETE "/api/x"' \
  'curl -sS --request=PUT "$O/api/y"' \
  'curl -sS -X "PATCH" "$O/api/z"' \
  'curl -sS -d "{\"a\":1}" "$O/api/w"' \
  'kubectl -n default delete pod foo' \
  'kubectl scale deploy/web --replicas=2' \
  'request POST "/api/things"'
out="$(run_scan)"; rc=$?
expect "verb suite exit" "$rc" "1"
n=$(echo "$out" | grep -c '^  02-bad.sh')
expect "02-bad.sh violation count" "$n" "7"
for want in '02-bad.sh:2' '02-bad.sh:3' '02-bad.sh:4' '02-bad.sh:5' '02-bad.sh:6' '02-bad.sh:7' '02-bad.sh:8'; do
  echo "$out" | grep -q "$want" || bad "missing violation $want"
done
PASS=$((PASS+1)); echo "ok   - all seven 02-bad.sh sites named"
echo "$out" | grep -qE 'exempt: 01-edges\.sh:4.*connect POST' \
  && ok "connect POST exempted on its call line" \
  || bad "connect POST not exempted — got: $out"
echo "$out" | grep -qE '^  01-edges\.sh:' \
  && bad "clean edge leg flagged — got: $out" \
  || ok "clean edge leg produced no violations"

# ==============================================================================
# 4. .mjs: WS subscribe/unsubscribe only; fetch GET/connect-POST only
# ==============================================================================
PROBES="$SCRATCH/p4"; mkdir -p "$PROBES"
mk_leg 01-watch-good.mjs '#!/usr/bin/env node' \
  '//   send {"type":"subscribe"}' \
  '//   recv {"type":"exec-input"}   (comment — not a call site)' \
  'const sub = { type: "subscribe", channel: "resources", context: "c", kind: "pods" };' \
  'const ws = new WebSocket("ws://127.0.0.1:1/ws");' \
  'ws.send(JSON.stringify(sub));' \
  'ws.send(JSON.stringify({ ...sub, type: "unsubscribe" }));' \
  'ws.addEventListener("message", (ev) => { if (JSON.parse(ev.data).type === "resource-delta") process.exit(0); });'
mk_leg 02-ws-bad.mjs '#!/usr/bin/env node' \
  'const ws = new WebSocket("ws://x/ws");' \
  'ws.send(JSON.stringify({ type: "exec-input", data: "ls" }));'
mk_leg 03-ws-bad-decl.mjs '#!/usr/bin/env node' \
  'const cmd = { type: "exec-input", data: "ls" };' \
  'const ws = new WebSocket("ws://x/ws");' \
  'ws.send(JSON.stringify(cmd));'
mk_leg 04-ws-unauditable.mjs '#!/usr/bin/env node' \
  'const ws = new WebSocket("ws://x/ws");' \
  'let payload = build();' \
  'ws.send(JSON.stringify(payload));'
mk_leg 05-fetch-bad.mjs '#!/usr/bin/env node' \
  'await fetch("http://x/api/t", { method: "DELETE" });'
mk_leg fixture-06-exec.mjs '#!/usr/bin/env node' \
  'ws.send(JSON.stringify({ type: "exec-input" }));'
out="$(run_scan)"; rc=$?
expect "mjs suite exit" "$rc" "1"
echo "$out" | grep -q '02-ws-bad.mjs:3.*exec-input' \
  && ok "literal exec-input send flagged at :3" \
  || bad "exec-input send missed — got: $out"
echo "$out" | grep -q '03-ws-bad-decl.mjs:2.*exec-input' \
  && ok "declared exec-input payload flagged at its decl :2" \
  || bad "declared payload missed — got: $out"
echo "$out" | grep -q '04-ws-unauditable.mjs:4' \
  && ok "unauditable send flagged" \
  || bad "unauditable send missed — got: $out"
echo "$out" | grep -q "05-fetch-bad.mjs:2.*DELETE" \
  && ok "fetch method DELETE flagged" \
  || bad "fetch DELETE missed — got: $out"
echo "$out" | grep -q '01-watch-good\|fixture-06' \
  && bad "good watch leg or fixture flagged — got: $out" \
  || ok "subscribe/unsubscribe watch leg and fixture .mjs clean"

# ==============================================================================
# 5. probe-dir edge: absent -> SKIP(2); empty -> PASS(0)
# ==============================================================================
out="$(CLUSTERPILOT_PROBE_DIR="$SCRATCH/nonexistent" "$SCAN" 2>&1)"; rc=$?
expect "absent probe dir exit" "$rc" "2"
PROBES="$SCRATCH/p5"; mkdir -p "$PROBES"
out="$(run_scan)"; rc=$?
expect "empty probe dir exit" "$rc" "0"

# ==============================================================================
# 6. finding 1 (CRITICAL): backslash continuations join into logical lines —
#    curl -d / -XVERB / --data-* / kubectl subcommands on wrapped lines flag
# ==============================================================================
PROBES="$SCRATCH/p6"; mkdir -p "$PROBES"
mk_leg 01-ev07.sh '#!/bin/sh' \
  'curl -sS "$ORIGIN/api/x" \' \
  '  -d @payload'
mk_leg 02-ev09.sh '#!/bin/sh' \
  'curl -sS \' \
  '  -XDELETE "$ORIGIN/api/x"'
mk_leg 03-ev09b.sh '#!/bin/sh' \
  'curl -sS \' \
  '  --data-binary @blob "$ORIGIN/api/x"'
mk_leg 04-ev10.sh '#!/bin/sh' \
  'kubectl -n default \' \
  '  delete pod foo'
mk_leg 05-clean-cont.sh '#!/bin/sh' \
  'curl -sS "$ORIGIN/api/health" \' \
  '  -w "\n%{http_code}"'
out="$(run_scan)"; rc=$?
expect "continuation suite exit" "$rc" "1"
for want in '01-ev07.sh:2' '02-ev09.sh:2' '03-ev09b.sh:2' '04-ev10.sh:2'; do
  echo "$out" | grep -q "$want" || bad "continuation evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - all four wrapped mutation sites flag file:line"
echo "$out" | grep -q '05-clean-cont' \
  && bad "clean continuation flagged — got: $out" \
  || ok "clean curl continuation produces no violations"

# ==============================================================================
# 7. finding 2: curl checks scope to the curl command segment — downstream
#    text-tool flags (-d/-F) on the far side of a pipe are NOT curl's
# ==============================================================================
PROBES="$SCRATCH/p7"; mkdir -p "$PROBES"
mk_leg 01-pipes.sh '#!/bin/sh' \
  'curl -sS "$O/api/x" | cut -d: -f2' \
  'curl -sS "$O/api/y" | awk -F: "{print \$1}"' \
  'curl -sS "$O/api/z" | grep -F "literal"' \
  'curl -sS "$O/api/w" | grep -q "POSTed"'
mk_leg 02-pipe-bad.sh '#!/bin/sh' \
  'curl -sS "$O/api/u" | xargs curl -d @f'
out="$(run_scan)"; rc=$?
expect "pipe suite exit" "$rc" "1"
echo "$out" | grep -q '01-pipes' \
  && bad "downstream pipe flags raised — got: $out" \
  || ok "cut -d / awk -F / grep -F downstream of curl stay clean"
echo "$out" | grep -q '02-pipe-bad.sh:2' \
  && ok "curl inside a later pipe segment still flags" \
  || bad "second-segment curl missed — got: $out"

# ==============================================================================
# 8. findings 4+2: wrappers and other tools — local functions receiving
#    mutating args, wget, httpie, inline interpreters, $CURL dispatch
# ==============================================================================
PROBES="$SCRATCH/p8"; mkdir -p "$PROBES"
mk_leg 01-wrap.sh '#!/bin/sh' \
  'req() { curl "$@"; }' \
  'req -d @payload "$O/api/x"'
mk_leg 02-kubewrap.sh '#!/bin/sh' \
  'k() { kubectl "$@"; }' \
  'k get pods' \
  'k delete pod foo'
mk_leg 03-wget.sh '#!/bin/sh' \
  'wget -qO- "$O/api/ok"' \
  'wget --method=DELETE "$O/api/x"' \
  'wget --post-data=a=1 "$O/api/y"'
mk_leg 04-httpie.sh '#!/bin/sh' \
  'http GET "$O/api/ok"' \
  'http DELETE "$O/api/x"'
mk_leg 05-inline.sh '#!/bin/sh' \
  'node -e "fetch(u,{method:\"DELETE\"})"' \
  'python3 -c "import urllib.request"' \
  'ruby -e "puts 1"'
mk_leg 06-vardispatch.sh '#!/bin/sh' \
  'CURLB=curl' \
  '"$CURLB" -sS "$O/api/ok"' \
  'KCTL=kubectl' \
  'KCTL2="$KCTL"' \
  '"$KCTL" delete pod foo'
out="$(run_scan)"; rc=$?
expect "tools suite exit" "$rc" "1"
for want in '01-wrap.sh:3' '02-kubewrap.sh:4' '03-wget.sh:3' '03-wget.sh:4' \
            '04-httpie.sh:3' '05-inline.sh:2' '05-inline.sh:3' '05-inline.sh:4' \
            '06-vardispatch.sh:6'; do
  echo "$out" | grep -q "$want" || bad "tool evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo 'ok   - wrapper/wget/httpie/interpreter/$VAR sites all flag'
echo "$out" | grep -q '03-wget.sh:2\|04-httpie.sh:2\|02-kubewrap.sh:3' \
  && bad "benign tool use flagged — got: $out" \
  || ok "wget GET, httpie GET, k get stay clean"

# ==============================================================================
# 9. finding 6 + 10: lowercase and non-GET -X methods flag; GET stays clean
# ==============================================================================
PROBES="$SCRATCH/p9"; mkdir -p "$PROBES"
mk_leg 01-case.sh '#!/bin/sh' \
  'curl -sS -X delete "$O/api/x"' \
  'curl -sS -X "post" "$O/api/y"' \
  'curl -sS -X HEAD "$O/api/z"' \
  'curl -sSI "$O/api/w"' \
  'curl -sS -X OPTIONS "$O/api/v"' \
  'curl -sS -X GET "$O/api/ok"'
out="$(run_scan)"; rc=$?
expect "case suite exit" "$rc" "1"
for want in '01-case.sh:2' '01-case.sh:3' '01-case.sh:4' '01-case.sh:5' '01-case.sh:6'; do
  echo "$out" | grep -q "$want" || bad "non-GET method missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - lowercase verbs, -X HEAD/OPTIONS and -I all flag"
echo "$out" | grep -q '01-case.sh:7' \
  && bad "-X GET flagged — got: $out" \
  || ok "-X GET stays clean"

# ==============================================================================
# 10. finding 3: the connect-POST exemption is anchored — subtrees flag
# ==============================================================================
PROBES="$SCRATCH/p10"; mkdir -p "$PROBES"
mk_leg 01-evil.sh '#!/bin/sh' \
  'curl -sS -X POST "$O/api/clusters/x/connect/extra"' \
  'curl -sS -X POST "$O/api/clusters/x/evil/connect"'
mk_leg 02-good.sh '#!/bin/sh' \
  'curl -sS -X POST "$O/api/clusters/x/connect"' \
  'curl -sS -X POST "$O/api/clusters/x/connect?verbose=1"'
out="$(run_scan)"; rc=$?
expect "connect-anchor suite exit" "$rc" "1"
for want in '01-evil.sh:2' '01-evil.sh:3'; do
  echo "$out" | grep -q "$want" || bad "connect-subtree evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - /connect/extra and /evil/connect flag"
n=$(echo "$out" | grep -c 'exempt: 02-good.sh')
expect "both sanctioned connect POSTs exempt" "$n" "2"

# ==============================================================================
# 11. finding 11: ConOps §4 sanctions `kubectl exec … -- true`
# ==============================================================================
PROBES="$SCRATCH/p11"; mkdir -p "$PROBES"
mk_leg 01-exec.sh '#!/bin/sh' \
  'kubectl exec "$POD" -- true' \
  'kubectl exec -it "$POD" -- /bin/true' \
  'kubectl exec "$POD" -- rm -f /tmp/x' \
  'kubectl exec "$POD" -- curl -X DELETE http://svc/x'
out="$(run_scan)"; rc=$?
expect "exec suite exit" "$rc" "1"
echo "$out" | grep -q '01-exec.sh:2\|01-exec.sh:3' \
  && bad "sanctioned exec-true flagged — got: $out" \
  || ok "exec -- true / -- /bin/true stay clean"
echo "$out" | grep -q '01-exec.sh:4' \
  && ok "exec -- rm flags" || bad "exec -- rm missed — got: $out"
echo "$out" | grep -q '01-exec.sh:5' \
  && ok "exec -- curl -X DELETE flags" || bad "exec -- curl missed — got: $out"

# ==============================================================================
# 12. finding 12 + masking: bareword FPs stay clean — verbs inside multi-word
#     strings, grep/case/for/local/unset/test receiver positions
# ==============================================================================
PROBES="$SCRATCH/p12"; mkdir -p "$PROBES"
mk_leg 01-fps.sh '#!/bin/sh' \
  'grep "DELETE" /var/log/x.log' \
  'grep -q POST /var/log/x.log' \
  'case "$M" in POST) exit 0;; esac' \
  'for m in POST PUT; do echo "$m"; done' \
  'helper() { local POST=1; echo "$POST"; }' \
  'unset POST' \
  'echo "no POST or DELETE here"' \
  '[ "$m" = PUT ] && exit 0' \
  'log() { echo "$@"; }' \
  'log "the delete path is read-only"'
mk_leg 02-still-bad.sh '#!/bin/sh' \
  'request DELETE "/api/x"' \
  'req() { curl "$@"; }' \
  'req "DELETE" "$O/api/x"'
out="$(run_scan)"; rc=$?
expect "fp suite exit" "$rc" "1"
echo "$out" | grep -q '01-fps' \
  && bad "bareword FP raised — got: $out" \
  || ok "grep/case/for/local/unset/echo-prose/helper-log all clean"
echo "$out" | grep -q '02-still-bad.sh:2' \
  && ok "request DELETE still flags" || bad "request DELETE missed — got: $out"
echo "$out" | grep -q '02-still-bad.sh:4' \
  && ok "quoted verb to local wrapper still flags" \
  || bad "req \"DELETE\" missed — got: $out"

# ==============================================================================
# 13. findings 7+8+9: .mjs stale decls, new Request, node:http, bracket
#     dispatch, newline-before-paren
# ==============================================================================
PROBES="$SCRATCH/p13"; mkdir -p "$PROBES"
mk_leg 01-mut-prop.mjs '#!/usr/bin/env node' \
  'const p = { type: "subscribe" };' \
  'p.type = "exec-input";' \
  'ws.send(JSON.stringify(p));'
mk_leg 02-reassign.mjs '#!/usr/bin/env node' \
  'let m = { type: "subscribe" };' \
  'm = { type: "exec-input" };' \
  'ws.send(JSON.stringify(m));'
mk_leg 03-request.mjs '#!/usr/bin/env node' \
  'const r = new Request("http://x/api/t", { method: "DELETE" });' \
  'await fetch(r);'
mk_leg 04-httpmod.mjs '#!/usr/bin/env node' \
  'import http from "node:http";' \
  'http.request({ method: "DELETE" });'
mk_leg 05-bracket.mjs '#!/usr/bin/env node' \
  'const ws = new WebSocket("ws://x/ws");' \
  'ws["send"]({ type: "exec-input" });'
mk_leg 06-newline.mjs '#!/usr/bin/env node' \
  'const ws = new WebSocket("ws://x/ws");' \
  'await fetch' \
  '( "http://x/api/t", { method: "DELETE" } );' \
  'ws.send' \
  '({ type: "exec-input" });'
mk_leg 07-clean.mjs '#!/usr/bin/env node' \
  'const ws = new WebSocket("ws://x/ws");' \
  'const sub = { type: "subscribe" };' \
  'ws.send(JSON.stringify(sub));' \
  'await fetch("http://x/api/health");' \
  'const url = "http://x/api/health";' \
  'await fetch(url);'
out="$(run_scan)"; rc=$?
expect "mjs evasion suite exit" "$rc" "1"
for want in '01-mut-prop.mjs:3' '02-reassign.mjs:3' '03-request.mjs:2' \
            '04-httpmod.mjs' '05-bracket.mjs:3' '06-newline.mjs:3' \
            '06-newline.mjs:5'; do
  echo "$out" | grep -q "$want" || bad "mjs evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - stale decl, Request, node:http, bracket, newline all flag"
echo "$out" | grep -q '07-clean' \
  && bad "clean mjs leg flagged — got: $out" \
  || ok "subscribe send + bare-GET fetch + ident-arg fetch stay clean"

# ==============================================================================
# 14. r2 CRITICAL-1: node:child_process is the .mjs sh -c — static + dynamic
#     import and bare execSync/spawn/exec calls all flag
# ==============================================================================
PROBES="$SCRATCH/p14"; mkdir -p "$PROBES"
mk_leg 01-cp-import.mjs '#!/usr/bin/env node' \
  'import { execSync } from "node:child_process";' \
  'execSync("kubectl delete pod foo");'
mk_leg 02-cp-dyn.mjs '#!/usr/bin/env node' \
  'const cp = await import("node:child_process");'
mk_leg 03-cp-dyn-http.mjs '#!/usr/bin/env node' \
  'const h = await import("node:http");'
mk_leg 04-cp-require.mjs '#!/usr/bin/env node' \
  'const { exec } = require("child_process");'
mk_leg 05-cp-barecall.mjs '#!/usr/bin/env node' \
  'spawnSync("kubectl", ["delete", "pod", "foo"]);'
mk_leg 06-clean.mjs '#!/usr/bin/env node' \
  'await fetch("http://x/api/health");'
out="$(run_scan)"; rc=$?
expect "child_process suite exit" "$rc" "1"
for want in '01-cp-import.mjs:2' '02-cp-dyn.mjs:2' '03-cp-dyn-http.mjs:2' \
            '04-cp-require.mjs:2' '05-cp-barecall.mjs:2'; do
  echo "$out" | grep -q "$want" || bad "child_process evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - child_process import/require/dynamic-import/bare-call all flag"
echo "$out" | grep -q '06-clean' \
  && bad "clean mjs flagged — got: $out" \
  || ok "clean mjs leg unaffected"

# ==============================================================================
# 15. r2 CRITICAL-2: pipe-to-shell — `curl | sh`/`| bash`/`| sudo sh`/
#     `base64 -d | sh`/`| sh -s` are stdin programs — flag
# ==============================================================================
PROBES="$SCRATCH/p15"; mkdir -p "$PROBES"
mk_leg 01-pipe-sh.sh '#!/bin/sh' \
  'curl -sS "$O/api/installer.sh" | sh' \
  'curl -sS "$O/api/i.sh" | bash' \
  'base64 -d blob | sh' \
  'curl -sS "$O/api/i" | sudo sh' \
  'curl -sS "$O/api/i" | sudo sh -s' \
  'curl -sS "$O/api/i" | sh -s -- arg' \
  'curl -sS "$O/api/ok" | grep -F "literal"' \
  'curl -sS "$O/api/ok" | shasum'
out="$(run_scan)"; rc=$?
expect "pipe-to-shell suite exit" "$rc" "1"
for want in '01-pipe-sh.sh:2' '01-pipe-sh.sh:3' '01-pipe-sh.sh:4' \
            '01-pipe-sh.sh:5' '01-pipe-sh.sh:6' '01-pipe-sh.sh:7'; do
  echo "$out" | grep -q "$want" || bad "pipe-to-shell evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - | sh / | bash / base64|sh / | sudo sh(-s) all flag"
echo "$out" | grep -q '01-pipe-sh.sh:[89]' \
  && bad "clean pipe consumers flagged — got: $out" \
  || ok "grep/shasum pipe consumers stay clean"

# ==============================================================================
# 16. r2 CRITICAL-3: .mjs call-gate aliasing — `const f = fetch; f(...)`,
#     `ws.send` alias, fetch/send .call/.apply/.bind
# ==============================================================================
PROBES="$SCRATCH/p16"; mkdir -p "$PROBES"
mk_leg 01-fetch-alias.mjs '#!/usr/bin/env node' \
  'const f = fetch;' \
  'await f("http://x/api/t", { method: "DELETE" });'
mk_leg 02-send-alias.mjs '#!/usr/bin/env node' \
  'const ws = new WebSocket("ws://x/ws");' \
  'const s2 = ws.send;' \
  's2({ type: "exec-input" });'
mk_leg 03-call-apply.mjs '#!/usr/bin/env node' \
  'await fetch.apply(null, ["http://x", { method: "DELETE" }]);' \
  'await fetch.call(null, "http://x", { method: "DELETE" });' \
  'const g = fetch.bind(null);'
mk_leg 04-send-call.mjs '#!/usr/bin/env node' \
  'const ws = new WebSocket("ws://x/ws");' \
  'ws.send.call(ws, { type: "exec-input" });'
mk_leg 05-clean-alias.mjs '#!/usr/bin/env node' \
  'const f = fetch;' \
  'await f("http://x/api/health");' \
  'const ws = new WebSocket("ws://x/ws");' \
  'const s2 = ws.send;' \
  's2(JSON.stringify({ type: "subscribe" }));'
out="$(run_scan)"; rc=$?
expect "alias suite exit" "$rc" "1"
for want in '01-fetch-alias.mjs:3' '02-send-alias.mjs:4' '03-call-apply.mjs:2' \
            '03-call-apply.mjs:3' '03-call-apply.mjs:4' '04-send-call.mjs:3'; do
  echo "$out" | grep -q "$want" || bad "alias evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - ident alias + call/apply/bind dispatch all flag"
echo "$out" | grep -q '05-clean-alias' \
  && bad "aliased GET/subscribe flagged — got: $out" \
  || ok "aliased fetch GET + aliased send subscribe stay clean"

# ==============================================================================
# 17. r2 IMPORTANT-4: wrapped kubectl — global flags before the subcommand
#     (`k -n default delete`, `k --context prod delete`)
# ==============================================================================
PROBES="$SCRATCH/p17"; mkdir -p "$PROBES"
mk_leg 01-kwrap.sh '#!/bin/sh' \
  'k() { kubectl "$@"; }' \
  'k -n default delete pod foo' \
  'k --context prod delete deploy/x' \
  'k -n default get pods'
out="$(run_scan)"; rc=$?
expect "wrapped-kubectl suite exit" "$rc" "1"
for want in '01-kwrap.sh:3' '01-kwrap.sh:4'; do
  echo "$out" | grep -q "$want" || bad "wrapped-kubectl evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - k -n/--context <flags> delete flags"
echo "$out" | grep -q '01-kwrap.sh:5' \
  && bad "k -n default get flagged — got: $out" \
  || ok "wrapped read-only kubectl stays clean"

# ==============================================================================
# 18. r2 IMPORTANT-5: eval/sh -c on a quoted multi-word literal hides
#     local-function calls — the quoted interior is audited recursively
# ==============================================================================
PROBES="$SCRATCH/p18"; mkdir -p "$PROBES"
mk_leg 01-eval-literal.sh '#!/bin/sh' \
  'req() { curl "$@"; }' \
  'k() { kubectl "$@"; }' \
  'eval "req -d @f $U"' \
  'sh -c "req -d @f $U"' \
  "bash -c 'k delete pod x'" \
  'eval "k delete pod x"' \
  'sh -c "echo hi there"' \
  'eval "echo hello"'
mk_leg 02-clean.sh '#!/bin/sh' 'curl -sS "$O/api/health"'
out="$(run_scan)"; rc=$?
expect "eval-literal suite exit" "$rc" "1"
for want in '01-eval-literal.sh:4' '01-eval-literal.sh:5' \
            '01-eval-literal.sh:6' '01-eval-literal.sh:7'; do
  echo "$out" | grep -q "$want" || bad "eval-literal evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - eval/sh -c quoted interiors audited"
echo "$out" | grep -q '01-eval-literal.sh:[89]' \
  && bad "benign eval/sh -c literal flagged — got: $out" \
  || ok "eval/sh -c on read-only literals stay clean"

# ==============================================================================
# 19. r2 IMPORTANT-6: executed/sourced files outside *.sh/*.mjs —
#     ./mutate, bash mutate, source ./lib.txt, . ./mutate all flag
# ==============================================================================
PROBES="$SCRATCH/p19"; mkdir -p "$PROBES"
printf '#!/bin/sh\ncurl -sS -X DELETE "$O/api/x"\n' > "$PROBES/mutate"
printf 'payload\n' > "$PROBES/lib.txt"
printf '#!/bin/sh\ncurl -sS "$O/api/health"\n' > "$PROBES/helper.sh"
mk_leg 01-nonsh.sh '#!/bin/sh' \
  './mutate' \
  'bash mutate' \
  'source ./lib.txt' \
  '. ./mutate' \
  'sh ./lib.txt' \
  'source ./helper.sh' \
  './helper.sh' \
  'curl -sS "$O/api/health"'
out="$(run_scan)"; rc=$?
expect "non-sh-file suite exit" "$rc" "1"
for want in '01-nonsh.sh:2' '01-nonsh.sh:3' '01-nonsh.sh:4' \
            '01-nonsh.sh:5' '01-nonsh.sh:6'; do
  echo "$out" | grep -q "$want" || bad "non-sh-file evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - exec/sourced non-.sh/.mjs siblings all flag"
echo "$out" | grep -q '01-nonsh.sh:[78]' \
  && bad "audited ./helper.sh invocation flagged — got: $out" \
  || ok "exec/sourcing an audited .sh stays clean"

# ==============================================================================
# 20. r2 IMPORTANT-7: task/build runners invoke unaudited code
# ==============================================================================
PROBES="$SCRATCH/p20"; mkdir -p "$PROBES"
printf 'deploy:\n\tkubectl apply -f x\n' > "$PROBES/Makefile"
mk_leg 01-runners.sh '#!/bin/sh' \
  'make deploy' \
  'npm run mutate' \
  'npx some-pkg' \
  'yarn build' \
  'rake db:migrate' \
  'curl -sS "$O/api/health"'
out="$(run_scan)"; rc=$?
expect "task-runner suite exit" "$rc" "1"
for want in '01-runners.sh:2' '01-runners.sh:3' '01-runners.sh:4' \
            '01-runners.sh:5' '01-runners.sh:6'; do
  echo "$out" | grep -q "$want" || bad "task-runner evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - make/npm/npx/yarn/rake flag as unaudited runners"
echo "$out" | grep -q '01-runners.sh:7' \
  && bad "clean line flagged — got: $out" \
  || ok "runner-adjacent clean line unaffected"

# ==============================================================================
# 21. r2 IMPORTANT-8: split-quoting flag and method —
#     `curl "-X" "DELETE"`, `curl '--request' "PATCH"`
# ==============================================================================
PROBES="$SCRATCH/p21"; mkdir -p "$PROBES"
mk_leg 01-splitq.sh '#!/bin/sh' \
  'curl "-X" "DELETE" "$O/api/x"' \
  "curl '--request' \"PATCH\" \"\$O/api/y\"" \
  'curl "-X" "GET" "$O/api/ok"'
out="$(run_scan)"; rc=$?
expect "split-quote suite exit" "$rc" "1"
for want in '01-splitq.sh:2' '01-splitq.sh:3'; do
  echo "$out" | grep -q "$want" || bad "split-quote evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo 'ok   - "-X" "VERB" and --request "VERB" split-quotes flag'
echo "$out" | grep -q '01-splitq.sh:4' \
  && bad 'split-quoted "-X" "GET" flagged — got: '"$out" \
  || ok 'split-quoted "-X" "GET" stays clean'

# ==============================================================================
# 22. r2 minors: alias dispatch, logical-assignment mutation, backslash-
#     obfuscated tool tokens, sendBeacon, Deno.run
# ==============================================================================
PROBES="$SCRATCH/p22"; mkdir -p "$PROBES"
mk_leg 01-alias.sh '#!/bin/sh' \
  'shopt -s expand_aliases' \
  'alias k=kubectl' \
  'k delete pod foo'
mk_leg 02-logassign.mjs '#!/usr/bin/env node' \
  'const o = { method: "GET" };' \
  'o.method ??= "DELETE";' \
  'await fetch("http://x", o);'
mk_leg 03-logassign2.mjs '#!/usr/bin/env node' \
  'const p = { type: "subscribe" };' \
  'p.type ||= "exec-input";' \
  'ws.send(JSON.stringify(p));'
mk_leg 04-backslash.sh '#!/bin/sh' \
  'kube\ctl delete pod foo'
mk_leg 05-beacon.mjs '#!/usr/bin/env node' \
  'navigator.sendBeacon("http://x/api", "data");'
mk_leg 06-deno.mjs '#!/usr/bin/env node' \
  'await Deno.run({ cmd: ["kubectl", "delete", "pod", "x"] }).status();'
mk_leg 07-clean.sh '#!/bin/sh' 'echo "line1\nline2 stays prose"'
out="$(run_scan)"; rc=$?
expect "minors suite exit" "$rc" "1"
for want in '01-alias.sh:4' '02-logassign.mjs:3' '03-logassign2.mjs:3' \
            '04-backslash.sh:2' '05-beacon.mjs:2' '06-deno.mjs:2'; do
  echo "$out" | grep -q "$want" || bad "minor evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo 'ok   - alias/??=/||=/kube\ctl/sendBeacon/Deno.run all flag'
echo "$out" | grep -q '07-clean' \
  && bad "clean leg flagged — got: $out" \
  || ok "clean leg unaffected"

# ==============================================================================
# 23. r2 FP fixes: multi-line quoted strings, xargs -I attribution, and the
#     exec-true exemption extended to `-- env true` / `-- /usr/bin/true`
# ==============================================================================
PROBES="$SCRATCH/p23"; mkdir -p "$PROBES"
mk_leg 01-multiline.sh '#!/bin/sh' \
  "echo 'first" \
  "bar DELETE'" \
  'curl -sS "$O/api/health"'
mk_leg 02-xargs.sh '#!/bin/sh' \
  'echo DELETE | xargs -I {} curl -X {} "$O/u"' \
  'xargs -I{} curl {} "$O/api/health" </dev/null'
mk_leg 03-exec-env.sh '#!/bin/sh' \
  'kubectl exec "$POD" -- env true' \
  'kubectl exec "$POD" -- /usr/bin/true' \
  'kubectl exec "$POD" -- env FOO=1 true' \
  'kubectl exec "$POD" -- env rm -f /x'
out="$(run_scan)"; rc=$?
expect "fp-fix suite exit" "$rc" "1"
echo "$out" | grep -q '01-multiline' \
  && bad "multi-line quoted string FP — got: $out" \
  || ok "multi-line quoted DELETE prose stays clean"
echo "$out" | grep -q '02-xargs.sh:2.*non-literal' \
  && ok "xargs -I {} curl -X {} flags as non-literal method" \
  || bad "xargs -X {} not flagged non-literal — got: $out"
echo "$out" | grep -q '02-xargs.sh:3' \
  && bad "read-only xargs -I{} curl {} flagged — got: $out" \
  || ok "xargs -I{} curl {} stays clean"
echo "$out" | grep -q '03-exec-env.sh:[234]' \
  && bad "exec -- env true / -- /usr/bin/true flagged — got: $out" \
  || ok "exec -- env true / -- /usr/bin/true / env VAR=1 true exempt"
echo "$out" | grep -q '03-exec-env.sh:5' \
  && ok "exec -- env rm still flags" \
  || bad "exec -- env rm missed — got: $out"

# ==============================================================================
# 24. r3 CRITICAL-1: cluster-mutating CLIs — helm/oc/argocd/flux/tilt/
#     skaffold/terraform/kustomize mutating subcommands flag; reads clean
# ==============================================================================
PROBES="$SCRATCH/p24"; mkdir -p "$PROBES"
mk_leg 01-tools.sh '#!/bin/sh' \
  'helm delete myrelease' \
  'helm uninstall myrelease' \
  'oc delete pod foo' \
  'argocd app delete myapp' \
  'argocd app sync myapp' \
  'terraform apply -auto-approve' \
  'terraform destroy' \
  'kustomize edit set image x=y' \
  'flux reconcile kustomization apps' \
  'tilt up' \
  'skaffold dev' \
  'sudo helm install rel ./chart' \
  'oc exec "$POD" -- rm -f /x'
mk_leg 02-clean.sh '#!/bin/sh' \
  'helm list' \
  'helm status myrelease' \
  'helm template ./chart' \
  'oc get pods' \
  'oc whoami' \
  'argocd app list' \
  'argocd app diff myapp' \
  'terraform plan' \
  'terraform show' \
  'kustomize build .' \
  'flux get kustomizations' \
  'tilt doctor' \
  'skaffold diagnose' \
  'oc exec "$POD" -- true'
out="$(run_scan)"; rc=$?
expect "cluster-tools suite exit" "$rc" "1"
for want in '01-tools.sh:2' '01-tools.sh:3' '01-tools.sh:4' '01-tools.sh:5' \
            '01-tools.sh:6' '01-tools.sh:7' '01-tools.sh:8' '01-tools.sh:9' \
            '01-tools.sh:10' '01-tools.sh:11' '01-tools.sh:12' '01-tools.sh:13' \
            '01-tools.sh:14'; do
  echo "$out" | grep -q "$want" || bad "cluster tool evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - helm/oc/argocd/terraform/kustomize/flux/tilt/skaffold mutations flag"
echo "$out" | grep -q '02-clean' \
  && bad "read-only cluster tool use flagged — got: $out" \
  || ok "helm list / oc get / terraform plan / kustomize build / oc exec -- true stay clean"

# ==============================================================================
# 25. r3 CRITICAL-2: wrapper-prefix chain — sudo/env/command/builtin/nice/
#     time/nohup/setsid/stdbuf/xargs/exec and if/while/! guards resolve to
#     the effective callee for every first-word gate
# ==============================================================================
PROBES="$SCRATCH/p25"; mkdir -p "$PROBES"
printf '#!/bin/sh\necho helper\n' > "$PROBES/helper.sh"
mk_leg 01-wrapped.sh '#!/bin/sh' \
  'k() { kubectl "$@"; }' \
  'sudo make deploy' \
  'command make deploy' \
  'nice -n5 make deploy' \
  'time make deploy' \
  'xargs -n1 make' \
  'env -i make deploy' \
  'exec make deploy' \
  'if make deploy; then echo ran; fi' \
  'sudo ./mutate' \
  'env ./mutate' \
  'command ./mutate' \
  'nohup npx evil-pkg' \
  'sudo http delete "$O/x"' \
  'sudo $cmd delete pod foo' \
  'xargs -n1 k' \
  'sudo -u root -n env FOO=1 nice -n5 make deploy'
mk_leg 02-wrapped-clean.sh '#!/bin/sh' \
  'command -v make' \
  'command -v kubectl >/dev/null 2>&1' \
  'if ! command -v make >/dev/null 2>&1; then exit 2; fi' \
  'sudo kubectl get pods' \
  'sudo kubectl exec "$POD" -- true' \
  'nice curl -sS "$O/api/health"' \
  'for x in make bake; do echo "$x"; done' \
  'env -i PATH=/bin curl -sS "$O/api/health"' \
  'sudo ./helper.sh' \
  'env ./helper.sh' \
  'xargs -I{} curl {} "$O/api/health" </dev/null' \
  'exec 3>/dev/null'
out="$(run_scan)"; rc=$?
expect "wrapper suite exit" "$rc" "1"
for want in '01-wrapped.sh:3' '01-wrapped.sh:4' '01-wrapped.sh:5' \
            '01-wrapped.sh:6' '01-wrapped.sh:7' '01-wrapped.sh:8' \
            '01-wrapped.sh:9' '01-wrapped.sh:10' '01-wrapped.sh:11' \
            '01-wrapped.sh:12' '01-wrapped.sh:13' '01-wrapped.sh:14' \
            '01-wrapped.sh:15' '01-wrapped.sh:16' '01-wrapped.sh:17' \
            '01-wrapped.sh:18'; do
  echo "$out" | grep -q "$want" || bad "wrapper evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - sudo/env/command/nice/time/xargs/exec/if-wrapped gates all flag"
echo "$out" | grep -q '02-wrapped-clean' \
  && bad "benign wrapped command flagged — got: $out" \
  || ok "command -v / sudo kubectl get / nice curl / for-loop / xargs -I{} stay clean"

# ==============================================================================
# 26. r3 IMPORTANT-1: quote-pair concatenation — kubectl"" / dele''te /
#     k'u'bectl token splits collapse before matching
# ==============================================================================
PROBES="$SCRATCH/p26"; mkdir -p "$PROBES"
mk_leg 01-qcat.sh '#!/bin/sh' \
  'kubectl"" delete pod foo' \
  "ku''bectl delete pod foo" \
  "kubectl dele''te pod foo" \
  'curl"" -d @f "$O/x"' \
  'eval "kube""ctl delete pod foo"' \
  "ssh host 'kube''ctl delete pod foo'" \
  "ma''ke deploy" \
  'sudo kubectl"" delete pod foo' \
  "he''lm delete rel"
mk_leg 02-clean.sh '#!/bin/sh' \
  'curl -sS "$O/api/health"' \
  'kubectl get pods' \
  'echo "kubectl delete pod foo" > /dev/null' \
  "echo 'it'\"'\"'s prose"
out="$(run_scan)"; rc=$?
expect "quote-concat suite exit" "$rc" "1"
for want in '01-qcat.sh:2' '01-qcat.sh:3' '01-qcat.sh:4' '01-qcat.sh:5' \
            '01-qcat.sh:6' '01-qcat.sh:7' '01-qcat.sh:8' '01-qcat.sh:9' \
            '01-qcat.sh:10'; do
  echo "$out" | grep -q "$want" || bad "quote-concat evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - \"\" / '' / a'b'c token splits all flag"
# known-limit: a quoted full call-site pattern still flags (documented)
echo "$out" | grep -q '02-clean.sh:4' \
  && ok "quoted full-pattern prose flags per known-limit" \
  || bad "02-clean.sh:4 changed — got: $out"
echo "$out" | grep -q '02-clean.sh:5' \
  && bad "quote-concat prose flagged — got: $out" \
  || ok "quote-concat prose stays clean"

# ==============================================================================
# 27. r3 IMPORTANT-2: .mjs optional-call `?.` defeats callee[ \t]*\( gates
# ==============================================================================
PROBES="$SCRATCH/p27"; mkdir -p "$PROBES"
mk_leg 01-optcall.mjs '#!/usr/bin/env node' \
  'await fetch?.("http://x", { method: "DELETE" });' \
  'const ws = new WebSocket("ws://x/ws");' \
  'ws.send?.({ type: "exec-input" });'
mk_leg 02-clean.mjs '#!/usr/bin/env node' \
  'await fetch?.("http://x/api/health");' \
  'const ws = new WebSocket("ws://x/ws");' \
  'ws.send?.(JSON.stringify({ type: "subscribe" }));' \
  'deadline.unref?.();'
out="$(run_scan)"; rc=$?
expect "optional-call suite exit" "$rc" "1"
for want in '01-optcall.mjs:2' '01-optcall.mjs:4'; do
  echo "$out" | grep -q "$want" || bad "optional-call evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - fetch?.() and send?.() call sites audited"
echo "$out" | grep -q '02-clean' \
  && bad "optional-call GET/subscribe flagged — got: $out" \
  || ok "fetch?.(GET) / send?.(subscribe) / unref?.() stay clean"

# ==============================================================================
# 28. r3 IMPORTANT-3: .mjs template-literal module spec + dot-qualified
#     child_process call
# ==============================================================================
PROBES="$SCRATCH/p28"; mkdir -p "$PROBES"
mk_leg 01-tmpl.mjs '#!/usr/bin/env node' \
  'const cp = require(`child_process`);' \
  'const h = await import(`node:http`);' \
  'cp.execSync("kubectl delete pod foo");' \
  'cp.spawnSync("kubectl", ["delete"]);'
mk_leg 02-clean.mjs '#!/usr/bin/env node' \
  'const tag = `feature/x`;' \
  'const m = /([a-z]+)/.exec("abc");' \
  'await fetch("http://x/api/health");'
out="$(run_scan)"; rc=$?
expect "template-module suite exit" "$rc" "1"
for want in '01-tmpl.mjs:2' '01-tmpl.mjs:3' '01-tmpl.mjs:4' '01-tmpl.mjs:5'; do
  echo "$out" | grep -q "$want" || bad "template-module evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - backtick module spec + cp.execSync-style qualified calls flag"
echo "$out" | grep -q '02-clean' \
  && bad "clean mjs flagged — got: $out" \
  || ok "template strings / regex .exec() stay clean"

# ==============================================================================
# 29. r3 IMPORTANT-4: $(dirname …) source paths with `..` escape the audit
#     root
# ==============================================================================
PROBES="$SCRATCH/p29"; mkdir -p "$PROBES"
printf '#!/bin/sh\necho helper\n' > "$PROBES/helper.sh"
mk_leg 01-escape.sh '#!/bin/sh' \
  'source "$(dirname "$0")/../../outside.sh"' \
  'source "$(dirname "$0")/../lib/x.sh"'
mk_leg 02-clean.sh '#!/bin/sh' \
  'source "$(dirname)/helper.sh"' \
  'source "$(dirname "$0")/helper.sh"'
out="$(run_scan)"; rc=$?
expect "dirname-escape suite exit" "$rc" "1"
for want in '01-escape.sh:2' '01-escape.sh:3'; do
  echo "$out" | grep -q "$want" || bad "dirname-escape evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo 'ok   - $(dirname …)/../ sources flag'
echo "$out" | grep -q '02-clean' \
  && bad 'probe-relative $(dirname) source flagged — got: '"$out" \
  || ok 'source "$(dirname)/helper.sh" stays clean'

# ==============================================================================
# 30. r3 IMPORTANT-5: top-level `M=VERB; curl -X "$M"` is unaudited — the
#     call-site audit pass only covers function bodies
# ==============================================================================
PROBES="$SCRATCH/p30"; mkdir -p "$PROBES"
mk_leg 01-topvar.sh '#!/bin/sh' \
  'M=DELETE' \
  'curl -sS -X "$M" "$O/x"'
mk_leg 02-fnvar.sh '#!/bin/sh' \
  'req() {' \
  '  curl -sS -X "$1" "$O$2"' \
  '}' \
  'req -X GET "/api/health"' \
  'req -X DELETE "/api/x"'
mk_leg 03-clean.sh '#!/bin/sh' \
  'req() { curl -sS -X "$1" "$O$2"; }' \
  'req -X GET "/api/health"'
out="$(run_scan)"; rc=$?
expect "top-level-var suite exit" "$rc" "1"
echo "$out" | grep -q '01-topvar.sh:3' \
  && ok 'top-level -X "$M" flags as unaudited' \
  || bad 'top-level -X "$M" missed — got: '"$out"
echo "$out" | grep -q '02-fnvar.sh:6' \
  && ok "DELETE at a function call site still flags" \
  || bad "call-site DELETE missed — got: $out"
echo "$out" | grep -q '03-clean\|02-fnvar.sh:3' \
  && bad "in-function -X \"\$1\" pass-through flagged — got: $out" \
  || ok "in-function parameterized -X audited at call sites stays clean"

# ==============================================================================
# 31. r3 IMPORTANT-6: reflective/bracket dispatch seams —
#     ws["send"].call, Reflect.apply(fetch|ws.send, …)
# ==============================================================================
PROBES="$SCRATCH/p31"; mkdir -p "$PROBES"
mk_leg 01-reflect.mjs '#!/usr/bin/env node' \
  'ws["send"].call(ws, { type: "exec-input" });' \
  'Reflect.apply(fetch, null, ["u", { method: "DELETE" }]);' \
  'Reflect.apply(ws.send, ws, [{ type: "exec-input" }]);' \
  'Reflect.call(ws["send"], ws, [{ type: "exec-input" }]);'
mk_leg 02-clean.mjs '#!/usr/bin/env node' \
  'const m = Reflect.apply(Math.max, null, [1, 2]);' \
  'await fetch("http://x/api/health");'
out="$(run_scan)"; rc=$?
expect "reflect-dispatch suite exit" "$rc" "1"
for want in '01-reflect.mjs:2' '01-reflect.mjs:3' '01-reflect.mjs:4' \
            '01-reflect.mjs:5'; do
  echo "$out" | grep -q "$want" || bad "reflect-dispatch evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - bracket+reflective and Reflect.apply on fetch/send flag"
echo "$out" | grep -q '02-clean' \
  && bad "Reflect.apply on a non-gated callee flagged — got: $out" \
  || ok "Reflect.apply(Math.max) stays clean"

# ==============================================================================
# 32. r3 minors: unquoted sh -c, command-substitution command position,
#     Bun.* runtime API, bare $var dispatch
# ==============================================================================
PROBES="$SCRATCH/p32"; mkdir -p "$PROBES"
mk_leg 01-m.sh '#!/bin/sh' \
  'sh -c onewordprogram' \
  'echo x | xargs -I{} sh -c {}' \
  '`cat mutate`' \
  '$(cat mutate)' \
  'eval kubectl delete pod foo'
mk_leg 02-bun.mjs '#!/usr/bin/env node' \
  'Bun.spawn(["kubectl","delete","pod","x"]);' \
  'await Bun.serve({ port: 1 });'
mk_leg 03-newfn.mjs '#!/usr/bin/env node' \
  'const f = new Function("return fetch(u,{method:\"DELETE\"})");'
mk_leg 04-vardispatch.sh '#!/bin/sh' \
  "c='kube''ctl delete pod foo'" \
  '$c'
out="$(run_scan)"; rc=$?
expect "r3-minors suite exit" "$rc" "1"
for want in '01-m.sh:2' '01-m.sh:3' '01-m.sh:4' '01-m.sh:5' '01-m.sh:6' \
            '02-bun.mjs:2' '02-bun.mjs:3' '03-newfn.mjs:2' '04-vardispatch.sh:3'; do
  echo "$out" | grep -q "$want" || bad "r3-minor evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - unquoted -c / subst command position / Bun.* / new Function / bare \$c flag"
# the assembled assignment reproduces a full call-site pattern — it flags
# under the same documented limit as an unsplit 'kubectl delete …' literal
echo "$out" | grep -q '04-vardispatch.sh:2' \
  && ok "assembled-var assignment flags (known limit, same as unsplit)" \
  || bad "assembled-var assignment did not flag — got: $out"

# ==============================================================================
# 33. r4 IMPORTANT-1: second-tier wrapper prefixes — timeout (positional
#     duration), watch/flock (positional targets), doas/pkexec/runuser
#     (sudo-class), ionice/taskset/chrt (numeric positionals), strace/
#     ltrace/unshare/nsenter/chroot/setpriv — all resolve through to the
#     effective callee; su/sg/flock -c strings are audited as nested programs
# ==============================================================================
PROBES="$SCRATCH/p33"; mkdir -p "$PROBES"
printf '#!/bin/sh\necho helper\n' > "$PROBES/helper.sh"
mk_leg 01-wrap2.sh '#!/bin/sh' \
  'timeout 5 make deploy' \
  'timeout 5 ./mutate' \
  'timeout -k 2 5s make deploy' \
  'watch -n1 make deploy' \
  'watch -n 1 make deploy' \
  'flock /tmp/lock make deploy' \
  'flock -n /tmp/lock ./mutate' \
  'flock /tmp/lock -c "make deploy"' \
  'doas make deploy' \
  'doas -u root make deploy' \
  'pkexec make deploy' \
  'su root -c "make deploy"' \
  'sg grp -c "make deploy"' \
  'runuser -u root -- make deploy' \
  'runuser -u root -c "make deploy"' \
  'ionice -c 3 make deploy' \
  'taskset -c 0,1 make deploy' \
  'taskset 0xf make deploy' \
  'chrt -f 10 make deploy' \
  'strace -o /tmp/log make deploy' \
  'ltrace -o /tmp/log make deploy' \
  'unshare -n make deploy' \
  'nsenter -t 1 -n make deploy' \
  'chroot /jail make deploy' \
  'setpriv --reuid 1000 make deploy' \
  'sudo timeout 5 make deploy'
mk_leg 02-wrap2-clean.sh '#!/bin/sh' \
  'timeout 5 kubectl get pods' \
  'timeout 5 ./helper.sh' \
  'timeout 5 curl -sS "$O/api/health"' \
  'watch -n1 kubectl get pods' \
  'flock /tmp/lock kubectl get pods' \
  'su root -c "kubectl get pods"' \
  'doas kubectl get pods' \
  'unshare -n kubectl get pods'
out="$(run_scan)"; rc=$?
expect "wrapper-tier2 suite exit" "$rc" "1"
for want in '01-wrap2.sh:2' '01-wrap2.sh:3' '01-wrap2.sh:4' '01-wrap2.sh:5' \
            '01-wrap2.sh:6' '01-wrap2.sh:7' '01-wrap2.sh:8' '01-wrap2.sh:9' \
            '01-wrap2.sh:10' '01-wrap2.sh:11' '01-wrap2.sh:12' '01-wrap2.sh:13' \
            '01-wrap2.sh:14' '01-wrap2.sh:15' '01-wrap2.sh:16' '01-wrap2.sh:17' \
            '01-wrap2.sh:18' '01-wrap2.sh:19' '01-wrap2.sh:20' '01-wrap2.sh:21' \
            '01-wrap2.sh:22' '01-wrap2.sh:23' '01-wrap2.sh:24' '01-wrap2.sh:25' \
            '01-wrap2.sh:26' '01-wrap2.sh:27'; do
  echo "$out" | grep -q "$want" || bad "wrapper-tier2 evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - timeout/watch/flock/doas/pkexec/su/sg/runuser/ionice/taskset/chrt/strace/ltrace/unshare/nsenter/chroot/setpriv all flag"
echo "$out" | grep -q '02-wrap2-clean' \
  && bad "benign tier-2 wrapped command flagged — got: $out" \
  || ok "timeout watch flock su doas unshare around read-only commands stay clean"

# ==============================================================================
# 34. r4 IMPORTANT-2 + MINOR-6: .mjs eval(...) and bare Function(…), and the
#     worker_threads / new Worker channel — all unaudited code construction
# ==============================================================================
PROBES="$SCRATCH/p34"; mkdir -p "$PROBES"
mk_leg 01-eval.mjs '#!/usr/bin/env node' \
  'const code = getCode();' \
  'eval(code);' \
  'const f = Function("return 1");' \
  'const w = new Worker(new URL("./w.mjs", import.meta.url));' \
  'const wt = await import("node:worker_threads");'
mk_leg 02-clean.mjs '#!/usr/bin/env node' \
  'const evaluation = "prose";' \
  'const evalScore = 42;' \
  'await fetch("http://x/api/health");' \
  'ws.send(JSON.stringify({ type: "subscribe" }));'
out="$(run_scan)"; rc=$?
expect "eval/worker suite exit" "$rc" "1"
for want in '01-eval.mjs:3' '01-eval.mjs:4' '01-eval.mjs:5' '01-eval.mjs:6'; do
  echo "$out" | grep -q "$want" || bad "eval/worker evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - eval(code) / bare Function / new Worker / worker_threads import all flag"
echo "$out" | grep -q '02-clean' \
  && bad "eval-adjacent identifiers flagged — got: $out" \
  || ok "evalScore / evaluation idents stay clean"

# ==============================================================================
# 35. r4 IMPORTANT-3: decomment_js regex literals — `/*` preceded by `\` or
#     `[` is regex syntax, not a block comment; a `/*` that never closes is
#     flagged (fail closed) instead of silently unscanning the file tail
# ==============================================================================
PROBES="$SCRATCH/p35"; mkdir -p "$PROBES"
mk_leg 01-regex.mjs '#!/usr/bin/env node' \
  'const r = /\/*/;' \
  'await fetch("http://x", { method: "DELETE" });'
mk_leg 02-regex2.mjs '#!/usr/bin/env node' \
  'const r = /[/*]/;' \
  'const u = url.replace(/\/*$/, "");' \
  'await fetch("http://x", { method: "DELETE" });'
mk_leg 03-unterminated.mjs '#!/usr/bin/env node' \
  'const r = /[a/*]/;' \
  'await fetch("http://x/api/health");'
mk_leg 04-clean.mjs '#!/usr/bin/env node' \
  '/* a real block comment' \
  '   spanning lines */' \
  'const x = y/*c*/w;' \
  'await fetch("http://x/api/health");'
out="$(run_scan)"; rc=$?
expect "regex-literal suite exit" "$rc" "1"
echo "$out" | grep -q '01-regex.mjs:3.*DELETE' \
  && ok "fetch DELETE after /\/*/ flags at :3" \
  || bad "regex /\/*/ still silences the file tail — got: $out"
echo "$out" | grep -q '02-regex2.mjs:4.*DELETE' \
  && ok "fetch DELETE after /[/*]/ and /\/*$/ flags at :4" \
  || bad "char-class regex still silences the file tail — got: $out"
echo "$out" | grep -q '03-unterminated.mjs:2' \
  && ok "unterminated /* (regex char-class residual) flags closed" \
  || bad "unterminated /* not flagged — got: $out"
echo "$out" | grep -q '04-clean\|03-unterminated.mjs:3' \
  && bad "clean block comments / division comments flagged — got: $out" \
  || ok "real block comments and x = y/*c*/w stay clean"

# ==============================================================================
# 36. r4 IMPORTANT-4 + MINOR-8: velero/eksctl mutating subcommands; kubectl
#     config mutating subset, ctx/ns/krew; xargs gated-tool list in sync
# ==============================================================================
PROBES="$SCRATCH/p36"; mkdir -p "$PROBES"
mk_leg 01-clitools.sh '#!/bin/sh' \
  'velero restore create r1' \
  'velero backup delete b1' \
  'velero install --provider aws' \
  'eksctl delete cluster foo' \
  'eksctl create cluster foo' \
  'eksctl scale nodegroup ng --nodes=3' \
  'kubectl config use-context prod' \
  'kubectl config set-context --current --namespace=x' \
  'kubectl config set clusters.x.server y' \
  'kubectl config delete-context old' \
  'kubectl ctx prod' \
  'kubectl ns kube-system' \
  'kubectl krew install whoami' \
  'xargs -n1 velero <list' \
  'xargs -n1 eksctl <list' \
  'xargs -n1 scp <list' \
  'xargs -n1 rsync <list'
mk_leg 02-cli-clean.sh '#!/bin/sh' \
  'velero get backups' \
  'velero backup describe b1' \
  'eksctl get cluster' \
  'kubectl config get-contexts -o name' \
  'kubectl config current-context' \
  'kubectl config view' \
  'kubectl get ns' \
  'kubectl get namespaces' \
  'xargs -I{} curl {} "$O/api/health" </dev/null'
out="$(run_scan)"; rc=$?
expect "cli-tools suite exit" "$rc" "1"
for want in '01-clitools.sh:2' '01-clitools.sh:3' '01-clitools.sh:4' \
            '01-clitools.sh:5' '01-clitools.sh:6' '01-clitools.sh:7' \
            '01-clitools.sh:8' '01-clitools.sh:9' '01-clitools.sh:10' \
            '01-clitools.sh:11' '01-clitools.sh:12' '01-clitools.sh:13' \
            '01-clitools.sh:14' '01-clitools.sh:15' '01-clitools.sh:16' \
            '01-clitools.sh:17' '01-clitools.sh:18'; do
  echo "$out" | grep -q "$want" || bad "cli-tools evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - velero/eksctl/kubectl config-subset/ctx/ns/krew/xargs-scp-rsync all flag"
echo "$out" | grep -q '02-cli-clean' \
  && bad "read-only velero/eksctl/kubectl-config/ns use flagged — got: $out" \
  || ok "velero get / eksctl get / config get-contexts / kubectl get ns stay clean"

# ==============================================================================
# 37. r4 MINOR-5: heredoc bodies are stdin data, not commands — lines up to
#     the delimiter are skipped (verb-looking prose no longer false-flags);
#     a heredoc feeding an interpreter still flags on its own line
# ==============================================================================
PROBES="$SCRATCH/p37"; mkdir -p "$PROBES"
mk_leg 01-heredoc.sh '#!/bin/sh' \
  "cat <<'EOF'" \
  'usage notes:' \
  'kubectl delete pod foo' \
  'curl -X DELETE http://x' \
  'EOF' \
  'cat <<-EOS' \
  '	tab-indented body' \
  '	EOS' \
  'curl -sS "$O/api/health"'
mk_leg 02-heredoc-interp.sh '#!/bin/sh' \
  'sh <<"EOF"' \
  'echo inline body' \
  'EOF'
mk_leg 03-heredoc-tail.sh '#!/bin/sh' \
  'cat <<EOF' \
  'body line' \
  'EOF' \
  'kubectl delete pod foo'
out="$(run_scan)"; rc=$?
expect "heredoc suite exit" "$rc" "1"
echo "$out" | grep -q '01-heredoc' \
  && bad "heredoc body FP — got: $out" \
  || ok "heredoc bodies (kubectl delete / curl -X prose) stay clean"
echo "$out" | grep -q '02-heredoc-interp.sh:2' \
  && ok "sh <<EOF still flags on the interpreter line" \
  || bad "interpreter heredoc missed — got: $out"
echo "$out" | grep -q '03-heredoc-tail.sh:5' \
  && ok "commands after the closing delimiter still audit" \
  || bad "post-heredoc command missed — got: $out"

# ==============================================================================
# 38. r5 IMPORTANT-1: `kubectl auth` first-subcommand resolution — can-i's
#     verb ARGUMENT is a read (RBAC preflight — the natural check for a
#     zero-mutation leg) and must not trip the word-anywhere mutating
#     match; `auth reconcile` applies RBAC changes and must flag
# ==============================================================================
PROBES="$SCRATCH/p38"; mkdir -p "$PROBES"
mk_leg 01-auth-clean.sh '#!/bin/sh' \
  'kubectl auth can-i delete pods -n kube-system' \
  'kubectl auth can-i create deployments' \
  'kubectl auth whoami' \
  'kubectl auth' \
  'kubectl --context "$C" auth can-i delete nodes'
mk_leg 02-auth-bad.sh '#!/bin/sh' \
  'kubectl auth reconcile -f rbac.yaml' \
  'kubectl -n default auth reconcile -f rbac.yaml' \
  'kubectl auth mystery-subcommand'
out="$(run_scan)"; rc=$?
expect "kubectl-auth suite exit" "$rc" "1"
for want in '02-auth-bad.sh:2' '02-auth-bad.sh:3' '02-auth-bad.sh:4'; do
  echo "$out" | grep -q "$want" || bad "kubectl-auth evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - auth reconcile (and unenumerated auth subcommands) flag"
echo "$out" | grep -q '01-auth-clean' \
  && bad "auth can-i/whoami reads flagged — got: $out" \
  || ok "auth can-i <verb> / whoami / bare auth stay clean"

# ==============================================================================
# 39. r5 MINOR-2: .mjs eval-as-value — (0, eval)(…), eval.call/apply,
#     `const e = eval`, globalThis.eval — the canonical bypass of the
#     eval( gate; a whole-word eval gate closes the family
# ==============================================================================
PROBES="$SCRATCH/p39"; mkdir -p "$PROBES"
mk_leg 01-eval-value.mjs '#!/usr/bin/env node' \
  'const code = getCode();' \
  '(0, eval)(code);' \
  'eval.call(this, code);' \
  'const e = eval; e(code);' \
  'globalThis.eval(code);'
mk_leg 02-eval-clean.mjs '#!/usr/bin/env node' \
  'const evaluation = "prose";' \
  'const evalScore = 42;' \
  'const retrieved = retrieval(key);' \
  'await fetch("http://x/api/health");'
out="$(run_scan)"; rc=$?
expect "eval-value suite exit" "$rc" "1"
for want in '01-eval-value.mjs:3' '01-eval-value.mjs:4' \
            '01-eval-value.mjs:5' '01-eval-value.mjs:6'; do
  echo "$out" | grep -q "$want" || bad "eval-value evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - (0, eval)(…) / eval.call / const e = eval / globalThis.eval all flag"
echo "$out" | grep -q '02-eval-clean' \
  && bad "eval-adjacent identifiers flagged — got: $out" \
  || ok "evalScore / evaluation / retrieval idents stay clean"

# ==============================================================================
# 40. r5 MINOR-3: setTimeout/setInterval with a STRING-LITERAL first arg —
#     an unaudited code string; the function-arg form (and a nonliteral —
#     documented limit) stay clean
# ==============================================================================
PROBES="$SCRATCH/p40"; mkdir -p "$PROBES"
mk_leg 01-timer-string.mjs '#!/usr/bin/env node' \
  'setTimeout("steal()", 10);' \
  "setInterval('steal()', 100);" \
  'setTimeout(`steal${x}`, 10);'
mk_leg 02-timer-clean.mjs '#!/usr/bin/env node' \
  'const code = getCode();' \
  'setTimeout(code, 10);' \
  'setTimeout(conclude, waitMs);' \
  'setTimeout(() => { tick(); }, 10);' \
  'setInterval(tick, 100);' \
  'await fetch("http://x/api/health");'
out="$(run_scan)"; rc=$?
expect "timer-string suite exit" "$rc" "1"
for want in '01-timer-string.mjs:2' '01-timer-string.mjs:3' '01-timer-string.mjs:4'; do
  echo "$out" | grep -q "$want" || bad "timer-string evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - setTimeout/setInterval on string-literal first args flag"
echo "$out" | grep -q '02-timer-clean' \
  && bad "function-arg timer calls flagged — got: $out" \
  || ok "setTimeout(fn)/setInterval(fn)/nonliteral arg stay clean"

# ==============================================================================
# 41. r5 MINOR-4: stdin programs beyond the interpreters — ssh/at/batch/
#     crontab/mysql/mariadb/psql/sqlite3/mongo/redis-cli fed by heredoc OR
#     by pipe run the body as unaudited code (remote shell, queued job,
#     installed crontab, SQL batch); the tool is gated as the segment's
#     effective command so `| grep at` stays clean
# ==============================================================================
PROBES="$SCRATCH/p41"; mkdir -p "$PROBES"
mk_leg 01-stdin-prog.sh '#!/bin/sh' \
  'ssh host <<"EOF"' \
  'kubectl delete pod foo' \
  'EOF' \
  'at now <<EOF' \
  'kubectl delete pod bar' \
  'EOF' \
  'crontab - <<EOF' \
  '* * * * * run-me' \
  'EOF' \
  'mysql -u root <<EOF' \
  'DELETE FROM t;' \
  'EOF' \
  'printf "runme" | ssh host' \
  'printf "runme" | at now' \
  'printf "cronline" | crontab -' \
  'echo "DELETE FROM t" | psql db' \
  'sudo mysql -u root <<EOF' \
  'DELETE FROM t;' \
  'EOF'
mk_leg 02-stdin-clean.sh '#!/bin/sh' \
  'cat <<EOF' \
  'kubectl delete pod foo' \
  'EOF' \
  'ssh host "kubectl get pods"' \
  'printf "hello" | cat' \
  'mysql --version' \
  'grep -F at /var/log/x.log | sort | uniq'
out="$(run_scan)"; rc=$?
expect "stdin-program suite exit" "$rc" "1"
for want in '01-stdin-prog.sh:2' '01-stdin-prog.sh:5' '01-stdin-prog.sh:8' \
            '01-stdin-prog.sh:11' '01-stdin-prog.sh:14' '01-stdin-prog.sh:15' \
            '01-stdin-prog.sh:16' '01-stdin-prog.sh:17' '01-stdin-prog.sh:18'; do
  echo "$out" | grep -q "$want" || bad "stdin-program evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - ssh/at/crontab/mysql heredocs + pipe-fed stdin programs flag"
echo "$out" | grep -q '02-stdin-clean' \
  && bad "benign heredoc/pipe/at-word use flagged — got: $out" \
  || ok "cat-heredoc / ssh remote-string / | grep -F at stay clean"

# ==============================================================================
# 42. r6 IMPORTANT-1: `cmd < file` — a single-< redirect feeds the gated tool's
#     stdin from a file, the same unaudited-program channel as <<EOF or a pipe
#     (`mysql db < dump.sql` is the idiomatic SQL feed). `<<`/`<<<` (sibling
#     arm), `<(` process substitution, `<=`, and `<` inside [ ]/[[ ]]/(( ))/$()
#     are not stdin file feeds
# ==============================================================================
PROBES="$SCRATCH/p42"; mkdir -p "$PROBES"
mk_leg 01-lt.sh '#!/bin/sh' \
  'mysql -u root < dump.sql' \
  'psql db < dump.sql' \
  'ssh host < script.sh' \
  'sqlite3 db < schema.sql' \
  'mongo < script.js' \
  'redis-cli < cmds.txt' \
  'sudo mysql db < dump.sql'
mk_leg 02-lt-clean.sh '#!/bin/sh' \
  'cat <<< "here string"' \
  '[ a \< b ] && echo ok' \
  '[[ a < b ]] && echo ok' \
  'x=$((a < b)); echo "$x"' \
  'comm <(sort f1) <(sort f2)' \
  'mysql db <(gen_sql)' \
  'mysql --version' \
  'ssh host "cat < remote"' \
  'echo "mysql < dump.sql is prose"'
out="$(run_scan)"; rc=$?
expect "lt-redirect suite exit" "$rc" "1"
for want in '01-lt.sh:2' '01-lt.sh:3' '01-lt.sh:4' '01-lt.sh:5' \
            '01-lt.sh:6' '01-lt.sh:7' '01-lt.sh:8'; do
  echo "$out" | grep -q "$want" || bad "lt-redirect evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - mysql/psql/ssh/sqlite3/mongo/redis-cli < file feeds flag"
echo "$out" | grep -q '02-lt-clean' \
  && bad "benign < use flagged — got: $out" \
  || ok "<<< / [ a \\< b ] / [[ a < b ]] / \$((a<b)) / <(…) / masked prose stay clean"

# ==============================================================================
# 43. r6 IMPORTANT-2: glued `cmd<<EOF` / `cmd<file` — the command word ends at
#     shell metacharacters. mysql<<EOF / crontab<<EOF / mysql<f feed the stdin
#     gate; sh<<EOF / bash<<EOF / python<<EOF hit the interpreter gates (a
#     total evasion before — body unscanned AND unflagged)
# ==============================================================================
PROBES="$SCRATCH/p43"; mkdir -p "$PROBES"
mk_leg 01-glued.sh '#!/bin/sh' \
  'mysql<<EOF' \
  'DELETE FROM t;' \
  'EOF' \
  'crontab<<EOF' \
  '* * * * * job' \
  'EOF' \
  'mysql<f.sql' \
  'sh<<EOS' \
  'kubectl delete pod x' \
  'EOS' \
  'bash<<EOS' \
  'kubectl delete pod y' \
  'EOS' \
  'python<<EOS' \
  'x = 1' \
  'EOS'
mk_leg 02-glued-clean.sh '#!/bin/sh' \
  'foo=<<' \
  'x=$((a<b))' \
  'cat<<EOF' \
  'kubectl delete pod prose' \
  'EOF' \
  'printf "a < b\n"'
# pre-existing adjacent hole: a `<<< "WORD"` herestring was mis-registered
# as a `<<` heredoc and swallowed the following lines as a "body" —
# mutations under it went unaudited (identical @707ed1f). `<<<` is not a
# heredoc opener; the tail must still be scanned.
mk_leg 03-herestring.sh '#!/bin/sh' \
  'x <<< "DELIM"' \
  'kubectl delete pod foo' \
  'DELIM' \
  'kubectl delete pod bar'
out="$(run_scan)"; rc=$?
expect "glued-token suite exit" "$rc" "1"
for want in '01-glued.sh:2' '01-glued.sh:5' '01-glued.sh:8' '01-glued.sh:9' \
            '01-glued.sh:12' '01-glued.sh:15' '03-herestring.sh:3' \
            '03-herestring.sh:5'; do
  echo "$out" | grep -q "$want" || bad "glued evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - mysql<<EOF / crontab<<EOF / mysql<f / sh|bash|python<<EOF / <<<"'"'" tail flag"
echo "$out" | grep -q '02-glued-clean' \
  && bad "benign glued token flagged — got: $out" \
  || ok "foo=<< / \$((a<b)) / cat<<EOF body-skip stay clean"

# ==============================================================================
# 44. r6 MINOR-3: .mjs whole-word eval ignores string/template interiors —
#     "eval complete" / 'eval' / `eval ${x}` are prose, not call sites;
#     eval(…) and eval-as-value still flag
# ==============================================================================
PROBES="$SCRATCH/p44"; mkdir -p "$PROBES"
mk_leg 01-eval-prose.mjs '#!/usr/bin/env node' \
  'console.log("eval complete");' \
  'const msg = "the eval failed";' \
  "log('eval');" \
  'const t = `eval result: ${x}`;' \
  'const path = "/eval/health";' \
  'await fetch("http://x/api/health");'
mk_leg 02-eval-real.mjs '#!/usr/bin/env node' \
  'eval(code);' \
  'const e = eval;' \
  'eval("literal code string");'
out="$(run_scan)"; rc=$?
expect "eval-literal suite exit" "$rc" "1"
for want in '02-eval-real.mjs:2' '02-eval-real.mjs:3' '02-eval-real.mjs:4'; do
  echo "$out" | grep -q "$want" || bad "eval gate missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - eval(…) / const e = eval / eval(\"lit\") still flag"
echo "$out" | grep -q '01-eval-prose' \
  && bad "eval-in-string-literal FP — got: $out" \
  || ok 'eval inside dq/sq/backtick literals stays clean'

# ==============================================================================
# 45. r7 IMPORTANT-1: `VAR=multi-char cmd` env prefixes — the value class was
#     a single unquoted char or a quoted string; multi-char unquoted values
#     (PGPASSWORD=secret, KUBECONFIG=/path — the idiomatic forms) failed the
#     strip and left the assignment as E_CMD, evading every effective-callee
#     gate. `VAR= cmd` (empty value) is legal shell too.
# ==============================================================================
PROBES="$SCRATCH/p45"; mkdir -p "$PROBES"
mk_leg 01-envmulti.sh '#!/bin/sh' \
  'X=YY mysql db < dump.sql' \
  'PGPASSWORD=secret psql db < dump.sql' \
  'KUBECONFIG=/tmp/k make deploy' \
  'V=LONG make deploy' \
  'sudo ENV=prod make deploy' \
  'env CONFIG=/etc/app.conf make deploy' \
  'EMPTY= make deploy' \
  'A=one B=two make deploy'
mk_leg 02-env-clean.sh '#!/bin/sh' \
  'X=YY echo hi' \
  'PGPASSWORD=secret echo hi' \
  'X=YY mysql --version' \
  'V=1 kubectl get pods'
out="$(run_scan)"; rc=$?
expect "env-multi suite exit" "$rc" "1"
for want in '01-envmulti.sh:2' '01-envmulti.sh:3' '01-envmulti.sh:4' \
            '01-envmulti.sh:5' '01-envmulti.sh:6' '01-envmulti.sh:7' \
            '01-envmulti.sh:8' '01-envmulti.sh:9'; do
  echo "$out" | grep -q "$want" || bad "env-multi evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - VAR=multi-char / sudo+env prefix / empty-value prefixes resolve through"
echo "$out" | grep -q '02-env-clean' \
  && bad "benign env-prefix command flagged — got: $out" \
  || ok "VAR=x echo / VAR=x mysql --version / single-char reads stay clean"

# ==============================================================================
# 46. r7 IMPORTANT-2: `word)` mid-segment — one-line case arms
#     `pat) cmd ;;` and one-line function defs `f() { cmd; }` left the
#     pattern/name as E_CMD, hiding the gated command behind it
# ==============================================================================
PROBES="$SCRATCH/p46"; mkdir -p "$PROBES"
mk_leg 01-wordparen.sh '#!/bin/sh' \
  'case "$1" in' \
  '  load) mysql db < dump.sql ;;' \
  '  save) make deploy ;;' \
  'esac' \
  'loader() { mysql db < dump.sql; }' \
  'deployer() { make deploy; }' \
  'a|b) kubectl delete pod x ;;' \
  '(mysql) < dump.sql'
mk_leg 02-wordparen-clean.sh '#!/bin/sh' \
  'case "$1" in' \
  '  load) kubectl get pods ;;' \
  'esac' \
  'greeter() { echo hello; }' \
  'reader() { kubectl get pods; }' \
  'foo() {' \
  '  kubectl get pods' \
  '}'
out="$(run_scan)"; rc=$?
expect "word-paren suite exit" "$rc" "1"
for want in '01-wordparen.sh:3' '01-wordparen.sh:4' '01-wordparen.sh:6' \
            '01-wordparen.sh:7' '01-wordparen.sh:8' '01-wordparen.sh:9'; do
  echo "$out" | grep -q "$want" || bad "word-paren evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - pat) cmd ;; / f() { cmd; } / a|b) cmd / (cmd) < f all resolve to the gated command"
echo "$out" | grep -q '02-wordparen-clean' \
  && bad "benign case-arm/function-def flagged — got: $out" \
  || ok "read-only one-line case arms and function bodies stay clean"

# ==============================================================================
# 47. r7 IMPORTANT-3: `cmd < <(gen)` / `cmd < $(gen)` — a `<` whose target is
#     a process-substitution or command-substitution still feeds stdin (the
#     textbook `mysql < <(zcat dump.gz)` restore idiom); the `(` exclusion
#     only belongs to the glued `<(x)` argv form
# ==============================================================================
PROBES="$SCRATCH/p47"; mkdir -p "$PROBES"
mk_leg 01-procsub.sh '#!/bin/sh' \
  'mysql db < <(zcat dump.sql.gz)' \
  'psql < <(zcat dump.sql.gz)' \
  'mysql < $(cat path)'
mk_leg 02-procsub-clean.sh '#!/bin/sh' \
  'mysql db <(gen_sql)' \
  'comm <(sort f1) <(sort f2)' \
  'x <(y)' \
  'while read l; do echo "$l"; done < <(gen)' \
  'cat <<< "here"'
out="$(run_scan)"; rc=$?
expect "procsub-feed suite exit" "$rc" "1"
for want in '01-procsub.sh:2' '01-procsub.sh:3' '01-procsub.sh:4'; do
  echo "$out" | grep -q "$want" || bad "procsub-feed evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - mysql < <(gen) / psql < <(zcat) / mysql < \$(…) feeds flag"
echo "$out" | grep -q '02-procsub-clean' \
  && bad "argv <(…) / ungated < <( flagged — got: $out" \
  || ok "glued <(x) argv-form / ungated-tool < <( / herestring stay clean"

# ==============================================================================
# 48. r7 IMPORTANT-4: glued `tool<<EOF` for the segment-matched tool gates —
#     the r6 boundary widening stopped at the interpreters/ecq; kubectl,
#     the helm siblings, curl and wget still demanded [ \t] after the name
# ==============================================================================
PROBES="$SCRATCH/p48"; mkdir -p "$PROBES"
mk_leg 01-gluedseg.sh '#!/bin/sh' \
  'kubectl<<EOS delete pod x' \
  'a' \
  'EOS' \
  'helm<<EOS install rel chart' \
  'b' \
  'EOS' \
  'curl<<EOZ -d @f "$O/x"' \
  'c' \
  'EOZ' \
  'wget<<EOY --post-data=x "$O/y"' \
  'd' \
  'EOY'
mk_leg 02-gluedseg-clean.sh '#!/bin/sh' \
  'kubectl<<EOS get pods' \
  'a' \
  'EOS' \
  'helm<<EOS list' \
  'b' \
  'EOS' \
  'curl<<EOZ "$O/api/health"' \
  'c' \
  'EOZ' \
  'wget<<EOY -q "$O/api/health"' \
  'd' \
  'EOY'
out="$(run_scan)"; rc=$?
expect "glued-segment suite exit" "$rc" "1"
for want in '01-gluedseg.sh:2' '01-gluedseg.sh:5' '01-gluedseg.sh:8' \
            '01-gluedseg.sh:11'; do
  echo "$out" | grep -q "$want" || bad "glued-segment evasion missed $want — got: $out"
done
PASS=$((PASS+1)); echo "ok   - kubectl<<EOS delete / helm<<EOS install / curl<<EOF -d / wget<<EOF --post-data flag"
echo "$out" | grep -q '02-gluedseg-clean' \
  && bad "read-only glued tool<<EOF flagged — got: $out" \
  || ok "kubectl<<EOS get / helm<<EOS list / flag-free curl|wget<<EOF stay clean"

echo
echo "verb-inventory regression suite: $PASS pass, $FAIL fail"
[[ $FAIL -eq 0 ]]
