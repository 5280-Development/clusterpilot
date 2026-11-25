#!/usr/bin/env bash
# REQ-601 (ConOps §3.1, §4, §6; phase gate REQ-601.1/.2/.3) — real-cluster
# probe harness.
#
# Builds/locates the assembled jar, launches it in local mode on a resolved
# free loopback port, health-waits on GET /api/health, runs every registered
# probe leg in sorted order, prints a per-leg PASS/FAIL/SKIP cell table, and
# tears the jar down on exit. Skip-gate (ConOps §4): when the target
# kubeconfig context does not answer a bounded /readyz probe, every leg
# reports SKIP and the script exits 0 — the jar is never launched.
#
# Usage:
#   scripts/real-cluster-check.sh [--with-fixture]
#
# Exit codes: 0 all legs PASS/SKIP (or skip-gate) · 1 any leg FAIL or the
# jar lifecycle failed · 2 usage error (bad args, --with-fixture without
# scripts/probes/fixture.sh, CLUSTERPILOT_CHECK_JAR not found).
#
# ============================================================================
# LEG CONTRACT — every probe leg under scripts/probes/ builds against this.
# ============================================================================
#
# Registration:
#   Legs are executable *.sh / *.mjs files directly under the probe dir
#   (default scripts/probes/, overridable via CLUSTERPILOT_PROBE_DIR for
#   stub-suite testing). They run in sorted filename order. The library file
#   fixture.sh is never run as a leg.
#
# Environment exported to each leg:
#   CLUSTERPILOT_PROBE_ORIGIN   http://127.0.0.1:<resolved-port> — base URL of
#                           the freshly launched local-mode server
#   CLUSTERPILOT_CHECK_CONTEXT  kubeconfig context under test
#                           (default docker-desktop)
#   (plus the ambient env — KUBECONFIG, PATH — so legs may kubectl/curl)
#
# Leg exit codes:
#   0  PASS
#   2  SKIP  — leg cannot run on this host/cluster; not a failure
#   1 (or any other non-zero)  FAIL — leg stdout/stderr is captured to a
#              per-leg log and dumped under its table cell
#
# Fixture hook (--with-fixture):
#   When passed, the harness sources scripts/probes/fixture.sh (absent →
#   usage error, exit 2), calls fixture_apply after the server is healthy
#   and before any leg runs, and calls fixture_teardown on the EXIT trap.
#   Only with --with-fixture do legs named fixture-* execute; a default run
#   never executes fixture-* legs.
#
# Leg runtime bound:
#   Each leg runs under CLUSTERPILOT_CHECK_LEG_TIMEOUT (default 300s; 0
#   disables). On expiry the leg's process tree is SIGTERMed then SIGKILLed
#   and the leg reports FAIL (timed out) — a hung leg cannot hang the run.
#   Legs should still bound their own waits where cheap; the harness bound
#   is a backstop, not a triage aid.
#
# ============================================================================
#
# Host prerequisites: bash, node (free-port probe + .mjs legs), kubectl,
# curl, java — all on PATH.
#
# Env overrides:
#   CLUSTERPILOT_PROBE_DIR             probe leg directory (scripts/probes)
#   CLUSTERPILOT_CHECK_CONTEXT         kubeconfig context (docker-desktop)
#   CLUSTERPILOT_CHECK_JAR             explicit jar path (newest
#                                  server/build/libs/*.jar, else gradlew bootJar)
#   CLUSTERPILOT_CHECK_HEALTH_TIMEOUT  seconds to wait for health 200 (60)
#   CLUSTERPILOT_CHECK_EXIT_TIMEOUT    seconds to wait for exit after SIGTERM (30)
#   CLUSTERPILOT_CHECK_CONTEXT_TIMEOUT seconds for the kubectl /readyz probe (5)
#   CLUSTERPILOT_CHECK_LEG_TIMEOUT     seconds a leg may run before its process
#                                  tree is killed and it reports FAIL (300;
#                                  0 disables the bound)
#   CLUSTERPILOT_CHECK_KEEP            keep the temp work dir + leg logs (false)

set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=lib/harness-lib.sh
. "$ROOT_DIR/scripts/lib/harness-lib.sh"

PROBE_DIR="${CLUSTERPILOT_PROBE_DIR:-$ROOT_DIR/scripts/probes}"
CONTEXT="${CLUSTERPILOT_CHECK_CONTEXT:-docker-desktop}"
HEALTH_TIMEOUT="${CLUSTERPILOT_CHECK_HEALTH_TIMEOUT:-60}"
EXIT_TIMEOUT="${CLUSTERPILOT_CHECK_EXIT_TIMEOUT:-30}"
CONTEXT_TIMEOUT="${CLUSTERPILOT_CHECK_CONTEXT_TIMEOUT:-5}"
LEG_TIMEOUT="${CLUSTERPILOT_CHECK_LEG_TIMEOUT:-300}"
case "$LEG_TIMEOUT" in
  ''|*[!0-9]*) LEG_TIMEOUT=300 ;;
esac
KEEP_WORK="${CLUSTERPILOT_CHECK_KEEP:-false}"

log()  { echo "real-cluster-check: $*"; }
fail() { echo "real-cluster-check: FAIL — $*" >&2; exit 1; }
usage() { echo "usage: $0 [--with-fixture]" >&2; exit 2; }

WITH_FIXTURE=false
for arg in "$@"; do
  case "$arg" in
    --with-fixture) WITH_FIXTURE=true ;;
    *) usage ;;
  esac
done

if [[ -n "${CLUSTERPILOT_CHECK_JAR:-}" && ! -f "$CLUSTERPILOT_CHECK_JAR" ]]; then
  echo "real-cluster-check: CLUSTERPILOT_CHECK_JAR not found: $CLUSTERPILOT_CHECK_JAR" >&2
  usage
fi

FIXTURE_FILE="$PROBE_DIR/fixture.sh"
FIXTURE_SOURCED=false
if $WITH_FIXTURE && [[ ! -f "$FIXTURE_FILE" ]]; then
  echo "real-cluster-check: --with-fixture requires $FIXTURE_FILE (absent)" >&2
  usage
fi

WORK="$(mktemp -d "${TMPDIR:-/tmp}/clusterpilot-real-cluster.XXXXXX")"
LEG_LOG_DIR="$WORK/legs"
JAR_LOG="$WORK/server.log"
mkdir -p "$LEG_LOG_DIR"
HARNESS_PID=""
ACTIVE_LEG_PID=""

cleanup() {
  local rc=$?
  # A leg launched with '&' inherits SIG_IGN for SIGINT (no job control), so
  # Ctrl-C alone leaves it running — kill the active leg's process tree
  # before fixture_teardown so it cannot keep issuing kubectl calls while
  # the fixture namespace is being deleted.
  if [[ -n "$ACTIVE_LEG_PID" ]] && _leg_running "$ACTIVE_LEG_PID"; then
    _leg_kill_tree "$ACTIVE_LEG_PID" TERM
    sleep 1
    _leg_running "$ACTIVE_LEG_PID" && _leg_kill_tree "$ACTIVE_LEG_PID" KILL
    wait "$ACTIVE_LEG_PID" 2>/dev/null || true
  fi
  ACTIVE_LEG_PID=""
  # REQ-603.2 — the teardown verdict belongs on the console, and a teardown
  # FAIL must fail an otherwise-clean run (never masking a pre-existing rc).
  if $FIXTURE_SOURCED && ! fixture_teardown && [[ $rc -eq 0 ]]; then
    rc=1
  fi
  harness_stop_jar "$EXIT_TIMEOUT"
  if [[ "$KEEP_WORK" == "true" ]]; then
    echo "real-cluster-check: work dir kept: $WORK" >&2
  else
    rm -rf "$WORK"
  fi
  exit "$rc"
}
trap cleanup EXIT

# --- leg enumeration -----------------------------------------------------------
# Executable *.sh/*.mjs in $PROBE_DIR in one sorted pass across both
# extensions — the contract's "sorted filename order" must hold for mixed
# suites too, so the two globs are collected first and sorted once.
# fixture.sh is a sourced library, never a leg; fixture-* legs only run
# under --with-fixture.
LEGS=()
collect_legs() {
  LEGS=()
  local f base cand=() sorted=()
  [[ -d "$PROBE_DIR" ]] || return 0
  for f in "$PROBE_DIR"/*.sh "$PROBE_DIR"/*.mjs; do
    [[ -f "$f" && -x "$f" ]] || continue
    cand+=("$f")
  done
  [[ ${#cand[@]} -gt 0 ]] || return 0
  # IFS=\n makes the read-back word-split on newlines only; leg names cannot
  # contain newlines, so spaces and glob characters survive intact.
  local IFS=$'\n'
  sorted=($(printf '%s\n' "${cand[@]}" | sort))
  unset IFS
  for f in "${sorted[@]}"; do
    base="$(basename "$f")"
    [[ "$base" == "fixture.sh" ]] && continue
    if [[ "$base" == fixture-* && "$WITH_FIXTURE" != "true" ]]; then
      continue
    fi
    LEGS+=("$f")
  done
}

# --- report ----------------------------------------------------------------------
PASSES=0; SKIPS=0; FAILURES=0

print_header() {
  echo
  echo "== ClusterPilot real-cluster check (context: $CONTEXT, origin: $ORIGIN) =="
  printf '%-36s %-5s %s\n' "leg" "status" "detail"
  printf '%-36s %-5s %s\n' "------------------------------------" "-----" "------------------------------"
}

print_footer() {
  echo
  echo "legs: $PASSES pass, $SKIPS skip, $FAILURES fail"
}

cell() {
  case "$2" in
    PASS) PASSES=$((PASSES+1)) ;;
    SKIP) SKIPS=$((SKIPS+1)) ;;
    FAIL) FAILURES=$((FAILURES+1)) ;;
  esac
  printf '%-36s %-5s %s\n' "$1" "$2" "$3"
}

# Zombie-aware liveness for a leg child: our own child stays kill -0-able as
# a zombie until we reap it, so STAT must be checked too — same discipline
# as harness_jar_running.
_leg_running() {
  kill -0 "$1" 2>/dev/null || return 1
  [[ "$(ps -o stat= -p "$1" 2>/dev/null || true)" != Z* ]]
}

# Best-effort kill of a leg's whole process tree, descendants first so they
# are not re-parented out from under us when the leg process dies.
_leg_kill_tree() {
  local pid="$1" sig="$2" child
  for child in $(pgrep -P "$pid" 2>/dev/null); do
    _leg_kill_tree "$child" "$sig"
  done
  kill -"$sig" "$pid" 2>/dev/null || true
}

# Runs one leg under CLUSTERPILOT_CHECK_LEG_TIMEOUT (ConOps §6 "generous per-leg
# timeouts"): the leg is launched async and watched; on expiry its process
# tree is TERMed then KILLed and the leg reports FAIL. A timeout of 0
# disables the bound and the leg runs to completion inline.
run_leg() {
  local leg="$1" name llog rc leg_pid deadline
  name="$(basename "$leg")"
  llog="$LEG_LOG_DIR/$name.log"
  if [[ "$LEG_TIMEOUT" -gt 0 ]]; then
    CLUSTERPILOT_PROBE_ORIGIN="$ORIGIN" CLUSTERPILOT_CHECK_CONTEXT="$CONTEXT" \
      "$leg" >"$llog" 2>&1 &
    leg_pid=$!
    ACTIVE_LEG_PID=$leg_pid
    deadline=$(( $(date +%s) + LEG_TIMEOUT ))
    while _leg_running "$leg_pid" && [[ $(date +%s) -lt $deadline ]]; do
      sleep 0.2
    done
    if _leg_running "$leg_pid"; then
      _leg_kill_tree "$leg_pid" TERM
      sleep 1
      _leg_running "$leg_pid" && _leg_kill_tree "$leg_pid" KILL
      wait "$leg_pid" 2>/dev/null || true
      ACTIVE_LEG_PID=""
      cell "$name" "FAIL" "timed out after ${LEG_TIMEOUT}s"
      harness_tail_log "$llog" "real-cluster-check:   | "
      return
    fi
    wait "$leg_pid" 2>/dev/null
    rc=$?
    ACTIVE_LEG_PID=""
  else
    CLUSTERPILOT_PROBE_ORIGIN="$ORIGIN" CLUSTERPILOT_CHECK_CONTEXT="$CONTEXT" \
      "$leg" >"$llog" 2>&1
    rc=$?
  fi
  case "$rc" in
    0) cell "$name" "PASS" "(exit 0)" ;;
    2) cell "$name" "SKIP" "(exit 2)" ;;
    *) cell "$name" "FAIL" "exit $rc"
       harness_tail_log "$llog" "real-cluster-check:   | " ;;
  esac
}

# --- skip-gate preflight ---------------------------------------------------------
collect_legs
log "probe dir: $PROBE_DIR — ${#LEGS[@]} leg(s) registered"
log "enumerating kubeconfig contexts for preflight"
contexts="$(harness_list_contexts)"
if [[ -n "$contexts" ]]; then
  echo "$contexts" | sed 's/^/real-cluster-check:   context: /'
else
  log "  (no contexts in kubeconfig)"
fi

if ! echo "$contexts" | grep -Fxq "$CONTEXT" \
   || ! harness_context_ready "$CONTEXT" "$CONTEXT_TIMEOUT"; then
  log "skip-gate: context '$CONTEXT' not reachable — all legs SKIP, jar not launched"
  ORIGIN="(skip-gate)"
  print_header
  for leg in ${LEGS[@]+"${LEGS[@]}"}; do
    cell "$(basename "$leg")" "SKIP" "cluster unreachable: $CONTEXT"
  done
  print_footer
  exit 0
fi
log "preflight: context '$CONTEXT' answers /readyz"

# --- jar lifecycle -----------------------------------------------------------------
PORT="$(harness_resolve_port)" || fail "could not resolve a free loopback port"
ORIGIN="http://127.0.0.1:$PORT"
export CLUSTERPILOT_PROBE_ORIGIN="$ORIGIN" CLUSTERPILOT_CHECK_CONTEXT="$CONTEXT"
log "probe origin: $ORIGIN (CLUSTERPILOT_PROBE_ORIGIN)"

JAR="$(harness_find_jar)" || fail "could not locate or build the clusterpilot jar"
log "jar: $JAR"

harness_launch_jar "$JAR" "$PORT" "$JAR_LOG"
log "launched java -jar (pid $HARNESS_PID), PORT=$PORT"

if ! harness_health_wait "$PORT" "$HEALTH_TIMEOUT"; then
  harness_tail_log "$JAR_LOG" "real-cluster-check:   "
  fail "GET $ORIGIN/api/health never answered 200 within ${HEALTH_TIMEOUT}s"
fi
log "GET $ORIGIN/api/health -> 200 (pid $HARNESS_PID healthy)"

# --- fixture ----------------------------------------------------------------------
if $WITH_FIXTURE; then
  log "fixture: sourcing $FIXTURE_FILE"
  # shellcheck source=probes/fixture.sh
  . "$FIXTURE_FILE"
  FIXTURE_SOURCED=true
  log "fixture: fixture_apply"
  if ! fixture_apply; then
    fail "fixture_apply failed"
  fi
fi

# --- run the legs --------------------------------------------------------------------
print_header
for leg in ${LEGS[@]+"${LEGS[@]}"}; do
  run_leg "$leg"
done

print_footer

if [[ "$FAILURES" -gt 0 ]]; then
  exit 1
fi
exit 0
