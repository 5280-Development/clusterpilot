#!/usr/bin/env bash
# Regression suite for scripts/e2e-check.sh (REQ-604.2).
#
# Hermetic: stubs kubectl / java (a node health-server) / npm on PATH and a
# fake ui dir (CLUSTERPILOT_E2E_UI_DIR) so the full wrapper lifecycle runs
# without a cluster, a real jar, Playwright, or a real node_modules. Bash
# 3.2-safe. Mirrors scripts/tests/real-cluster-check.test.sh conventions.
#
#   scripts/tests/e2e-check.test.sh
#
# Exit 0 when every check passes, 1 otherwise.

set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WRAPPER="$ROOT/scripts/e2e-check.sh"

PASS=0; FAIL=0
ok()  { PASS=$((PASS+1)); echo "ok   - $1"; }
bad() { FAIL=$((FAIL+1)); echo "FAIL - $1" >&2; }

# expect <desc> <actual> <expected>
expect() {
  if [[ "$2" == "$3" ]]; then ok "$1"
  else bad "$1 — expected [$3], got [$2]"; fi
}

SCRATCH="$(mktemp -d "${TMPDIR:-/tmp}/clusterpilot-e2e-test.XXXXXX")"
cleanup_test() {
  pkill -f "$SCRATCH" 2>/dev/null || true
  rm -rf "$SCRATCH"
}
trap cleanup_test EXIT

# --- stub toolchain ------------------------------------------------------------
STUBBIN="$SCRATCH/bin"; mkdir -p "$STUBBIN"
cat > "$STUBBIN/kubectl" <<'EOF'
#!/bin/sh
for a in "$@"; do
  case "$a" in
    --raw=/readyz) echo ok; exit 0 ;;
  esac
done
case " $* " in
  *" get-contexts "*) echo docker-desktop; exit 0 ;;
esac
exit 0
EOF
cat > "$STUBBIN/server.cjs" <<'EOF'
require("http").createServer((req, res) => {
  res.writeHead(req.url === "/api/health" ? 200 : 404); res.end();
}).listen(Number(process.env.PORT), "127.0.0.1");
EOF
cat > "$STUBBIN/java" <<EOF
#!/bin/sh
exec node "$STUBBIN/server.cjs"
EOF
# Stub npm: records cwd + the exported base URL, then exits $NPM_RC so the
# suite exit-code propagation is directly observable.
cat > "$STUBBIN/npm" <<EOF
#!/bin/sh
printf '%s|%s\n' "\$PWD" "\${CLUSTERPILOT_E2E_BASE_URL:-unset}" > "$SCRATCH/npm-marker"
exit "\${NPM_RC:-0}"
EOF
chmod +x "$STUBBIN/kubectl" "$STUBBIN/java" "$STUBBIN/npm"
touch "$STUBBIN/fake.jar"

# Fake ui dir satisfying the @playwright/test toolchain guard. Logical path
# ($PWD in the npm stub is logical too; TMPDIR may carry a trailing /).
FAKEUI="$SCRATCH/ui"
mkdir -p "$FAKEUI/node_modules/@playwright/test"
FAKEUI_LOGICAL="$(cd "$FAKEUI" && pwd)"

run_stubbed() { # run_stubbed [extra env VAR=val ...]
  env PATH="$STUBBIN:$PATH" CLUSTERPILOT_E2E_UI_DIR="$FAKEUI" \
      CLUSTERPILOT_CHECK_JAR="$STUBBIN/fake.jar" "$@" "$WRAPPER" 2>&1
}

echo "== e2e-check regression suite =="

# ==============================================================================
# 1. skip-gate: empty kubeconfig -> SKIP, jar never launched, npm never run,
#    exit 0 (runs WITHOUT the stubbed kubectl so KUBECONFIG=/dev/null yields
#    no contexts — same behaviour on hosts with no kubectl at all)
# ==============================================================================
rm -f "$SCRATCH/npm-marker"
out="$(KUBECONFIG=/dev/null CLUSTERPILOT_E2E_UI_DIR="$FAKEUI" "$WRAPPER" 2>&1)"
rc=$?
expect "skip-gate exit code" "$rc" "0"
echo "$out" | grep -q "SKIP" \
  && ok "skip-gate output reports SKIP" \
  || bad "skip-gate output missing SKIP"
echo "$out" | grep -q "jar not launched" \
  && ok "skip-gate: jar not launched" \
  || bad "skip-gate: missing 'jar not launched' log line"
[[ ! -f "$SCRATCH/npm-marker" ]] \
  && ok "skip-gate: npm never ran" \
  || bad "skip-gate: npm ran despite skip-gate"

# ==============================================================================
# 2. green run: stub cluster + stub jar + npm exit 0 -> wrapper exit 0, suite
#    invoked inside the ui dir with CLUSTERPILOT_E2E_BASE_URL exported
# ==============================================================================
rm -f "$SCRATCH/npm-marker"
out="$(run_stubbed NPM_RC=0)"
rc=$?
expect "green run exit code" "$rc" "0"
[[ -f "$SCRATCH/npm-marker" ]] \
  && ok "npm ran" || bad "npm never ran"
marker="$(cat "$SCRATCH/npm-marker" 2>/dev/null)"
marker_dir="${marker%%|*}"; marker_url="${marker##*|}"
if [[ "$(cd "$marker_dir" 2>/dev/null && pwd)" == "$FAKEUI_LOGICAL" \
      && "$marker_url" == http://127.0.0.1:* ]]; then
  ok "npm ran in ui dir with CLUSTERPILOT_E2E_BASE_URL exported: $marker"
else
  bad "npm marker wrong: [$marker] (expected <ui dir>|http://127.0.0.1:<port>)"
fi
echo "$out" | grep -q "e2e origin: http://127.0.0.1:" \
  && ok "resolved origin logged" \
  || bad "resolved origin not logged"

# ==============================================================================
# 3. exit-code propagation: npm exit N -> wrapper exit N, failure logged,
#    artifacts note printed
# ==============================================================================
out="$(run_stubbed NPM_RC=3)"
rc=$?
expect "suite failure propagates exit code" "$rc" "3"
echo "$out" | grep -q "suite failed (exit 3)" \
  && ok "suite failure logged" \
  || bad "suite failure not logged"
echo "$out" | grep -q "e2e-artifacts" \
  && ok "artifacts-left-in-place note printed" \
  || bad "artifacts note missing"

# ==============================================================================
# 4. toolchain guard: ui dir without @playwright/test -> exit 1, jar not
#    launched (fails before the lifecycle starts)
# ==============================================================================
EMPTYUI="$SCRATCH/empty-ui"; mkdir -p "$EMPTYUI"
out="$(env PATH="$STUBBIN:$PATH" CLUSTERPILOT_E2E_UI_DIR="$EMPTYUI" \
      CLUSTERPILOT_CHECK_JAR="$STUBBIN/fake.jar" "$WRAPPER" 2>&1)"
rc=$?
expect "missing @playwright/test exit code" "$rc" "1"
echo "$out" | grep -q "npx playwright install chromium" \
  && ok "toolchain guard prints install hint" \
  || bad "toolchain guard missing install hint"

# ==============================================================================
# 5. usage: args are rejected with exit 2
# ==============================================================================
out="$("$WRAPPER" --bogus 2>&1)"
rc=$?
expect "bogus arg exit code" "$rc" "2"

# ==============================================================================
# 6. no leaks: stub java server reaped, wrapper work dirs cleaned up
# ==============================================================================
sleep 0.5
pgrep -f "$STUBBIN/server.cjs" >/dev/null 2>&1 \
  && bad "stub java server still running after teardown" \
  || ok "stub java server reaped after teardown"
leftover_work="$(find "${TMPDIR:-/tmp}" -maxdepth 1 -name 'clusterpilot-e2e.*' -newer "$STUBBIN/fake.jar" 2>/dev/null | wc -l | tr -d ' ')"
expect "wrapper work dirs cleaned up" "$leftover_work" "0"

echo
echo "e2e-check regression suite: $PASS pass, $FAIL fail"
[[ $FAIL -eq 0 ]]
