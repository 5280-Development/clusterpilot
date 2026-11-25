#!/usr/bin/env bash
# REQ-604.2 (ConOps §3.3, §4; phase gate REQ-604.2) — browser e2e wrapper.
#
# Owns the jar lifecycle for the Playwright suite so specs under ui/e2e/
# stay pure UI assertions: builds/locates the assembled jar, launches it in
# local mode on a resolved free loopback port, health-waits on
# GET /api/health, runs `npm run test:e2e` in ui/ with the resolved origin
# exported as CLUSTERPILOT_E2E_BASE_URL, propagates the suite's exit code, and
# tears the jar down on exit. On suite failure the runner's output stays in
# place under ui/e2e-artifacts/ for triage.
#
# Skip-gate (same as REQ-601.3 / real-cluster-check.sh): when the target
# kubeconfig context is absent or does not answer a bounded /readyz probe —
# e.g. KUBECONFIG=/dev/null — the suite reports SKIP, the jar is never
# launched, and the script exits 0.
#
# Usage:
#   scripts/e2e-check.sh
#
# Exit codes: 0 suite passed (or skip-gate) · 1 suite failed or the jar
# lifecycle failed · 2 usage error (bad args, CLUSTERPILOT_CHECK_JAR not found).
#
# Host prerequisites: bash, node + npm, kubectl, curl, java — plus a one-time
# `cd ui && npm install && npx playwright install chromium`.
#
# Env overrides (mirrors real-cluster-check.sh):
#   CLUSTERPILOT_CHECK_CONTEXT         kubeconfig context (docker-desktop)
#   CLUSTERPILOT_CHECK_JAR             explicit jar path (newest
#                                  server/build/libs/*.jar, else gradlew bootJar)
#   CLUSTERPILOT_CHECK_HEALTH_TIMEOUT  seconds to wait for health 200 (60)
#   CLUSTERPILOT_CHECK_EXIT_TIMEOUT    seconds to wait for exit after SIGTERM (30)
#   CLUSTERPILOT_CHECK_CONTEXT_TIMEOUT seconds for the kubectl /readyz probe (5)
#   CLUSTERPILOT_CHECK_KEEP            keep the temp work dir + jar log (false)
#   CLUSTERPILOT_E2E_UI_DIR            ui directory to run npm in (ui/) — used by
#                                  the stub-suite test so it stays hermetic
#                                  on a checkout without node_modules

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=lib/harness-lib.sh
. "$ROOT_DIR/scripts/lib/harness-lib.sh"

UI_DIR="${CLUSTERPILOT_E2E_UI_DIR:-$ROOT_DIR/ui}"
CONTEXT="${CLUSTERPILOT_CHECK_CONTEXT:-docker-desktop}"
HEALTH_TIMEOUT="${CLUSTERPILOT_CHECK_HEALTH_TIMEOUT:-60}"
EXIT_TIMEOUT="${CLUSTERPILOT_CHECK_EXIT_TIMEOUT:-30}"
CONTEXT_TIMEOUT="${CLUSTERPILOT_CHECK_CONTEXT_TIMEOUT:-5}"
KEEP_WORK="${CLUSTERPILOT_CHECK_KEEP:-false}"

log()   { echo "e2e-check: $*"; }
fail()  { echo "e2e-check: FAIL — $*" >&2; exit 1; }
usage() { echo "usage: $0" >&2; exit 2; }

[[ $# -eq 0 ]] || usage

if [[ -n "${CLUSTERPILOT_CHECK_JAR:-}" && ! -f "$CLUSTERPILOT_CHECK_JAR" ]]; then
  echo "e2e-check: CLUSTERPILOT_CHECK_JAR not found: $CLUSTERPILOT_CHECK_JAR" >&2
  usage
fi

WORK="$(mktemp -d "${TMPDIR:-/tmp}/clusterpilot-e2e.XXXXXX")"
JAR_LOG="$WORK/server.log"
HARNESS_PID=""

cleanup() {
  local rc=$?
  harness_stop_jar "$EXIT_TIMEOUT"
  if [[ "$KEEP_WORK" == "true" ]]; then
    echo "e2e-check: work dir kept: $WORK" >&2
  else
    rm -rf "$WORK"
  fi
  exit "$rc"
}
trap cleanup EXIT

# --- skip-gate preflight ---------------------------------------------------------
# Same gate as real-cluster-check.sh: the suite drives the real UI against a
# real kubeconfig, so an unreachable context means SKIP, not FAIL — and the
# jar is never launched.
log "enumerating kubeconfig contexts for preflight"
contexts="$(harness_list_contexts)"
if [[ -n "$contexts" ]]; then
  echo "$contexts" | sed 's/^/e2e-check:   context: /'
else
  log "  (no contexts in kubeconfig)"
fi

if ! echo "$contexts" | grep -Fxq "$CONTEXT" \
   || ! harness_context_ready "$CONTEXT" "$CONTEXT_TIMEOUT"; then
  log "skip-gate: context '$CONTEXT' not reachable — suite SKIP, jar not launched"
  exit 0
fi
log "preflight: context '$CONTEXT' answers /readyz"

# --- toolchain preflight ----------------------------------------------------------
[[ -d "$UI_DIR/node_modules/@playwright/test" ]] \
  || fail "@playwright/test not installed — run: cd ui && npm install && npx playwright install chromium"

# --- jar lifecycle -----------------------------------------------------------------
PORT="$(harness_resolve_port)" || fail "could not resolve a free loopback port"
ORIGIN="http://127.0.0.1:$PORT"
export CLUSTERPILOT_E2E_BASE_URL="$ORIGIN"
log "e2e origin: $ORIGIN (CLUSTERPILOT_E2E_BASE_URL)"

JAR="$(harness_find_jar)" || fail "could not locate or build the clusterpilot jar"
log "jar: $JAR"

harness_launch_jar "$JAR" "$PORT" "$JAR_LOG"
log "launched java -jar (pid $HARNESS_PID), PORT=$PORT"

if ! harness_health_wait "$PORT" "$HEALTH_TIMEOUT"; then
  harness_tail_log "$JAR_LOG" "e2e-check:   "
  fail "GET $ORIGIN/api/health never answered 200 within ${HEALTH_TIMEOUT}s"
fi
log "GET $ORIGIN/api/health -> 200 (pid $HARNESS_PID healthy)"

# --- run the suite ------------------------------------------------------------------
log "running Playwright suite (npm run test:e2e in ui/)"
suite_rc=0
( cd "$UI_DIR" && npm run test:e2e ) || suite_rc=$?

if [[ "$suite_rc" -ne 0 ]]; then
  log "suite failed (exit $suite_rc) — artifacts left in place under ui/e2e-artifacts/"
else
  log "suite passed (exit 0)"
fi
exit "$suite_rc"
