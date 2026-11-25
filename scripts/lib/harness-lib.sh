#!/usr/bin/env bash
# REQ-601.1/.3 — shared real-cluster harness lifecycle library.
#
# Sourced by scripts/real-cluster-check.sh (and reusable by the REQ-604.2 e2e
# wrapper so it does not duplicate the jar lifecycle). This file defines
# functions only — it never executes a workflow itself and never sets shell
# options; callers keep their own `set -uo pipefail` / trap policy.
#
# Provided functions:
#   harness_resolve_port                     echoes a free 127.0.0.1 port
#   harness_list_contexts                    echoes kubeconfig contexts (1/line)
#   harness_context_ready <ctx> [secs]       bounded `kubectl get --raw=/readyz`
#   harness_find_jar                         echoes the jar path, building it
#                                            via Gradle when server/build/libs
#                                            is empty (CLUSTERPILOT_CHECK_JAR wins)
#   harness_launch_jar <jar> <port> <log>    `java -jar` local mode, PORT=<port>;
#                                            pid lands in $HARNESS_PID
#   harness_jar_running                      zombie-aware liveness of HARNESS_PID
#   harness_health_status <port>             curl status of GET /api/health
#   harness_health_wait <port> [secs]        bounded poll until health 200
#   harness_stop_jar [secs]                  SIGTERM -> bounded wait -> SIGKILL
#                                            -> reap (wait only ever runs on a
#                                            provably dead child)
#   harness_tail_log <file> [prefix] [lines] indented log tail to stderr
#
# Env consumed:
#   CLUSTERPILOT_CHECK_JAR   explicit jar path (skips glob + Gradle fallback)
#   GRADLEW              gradle executable for the build fallback
#                        (default $HARNESS_ROOT/gradlew)

# Self-locating repo root (scripts/lib -> repo root).
HARNESS_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

harness_log() { echo "harness-lib: $*" >&2; }

# --- free loopback port ---------------------------------------------------------
# Node 24 is a dev-host prerequisite; binding 127.0.0.1:0 and reporting the
# chosen port is the least-racy free-port probe available without a
# long-lived listener.
harness_resolve_port() {
  node -e '
    const s = require("net").createServer()
      .listen(0, "127.0.0.1", () => { console.log(s.address().port); s.close(); });
  '
}

# --- kubeconfig preflight ---------------------------------------------------------

harness_list_contexts() {
  kubectl config get-contexts -o name 2>/dev/null || true
}

# The target context must exist AND the apiserver must answer /readyz inside
# the bound — either failure is a skip-gate, never a hard error.
harness_context_ready() {
  local ctx="$1" secs="${2:-5}"
  kubectl --context "$ctx" get --raw=/readyz \
    --request-timeout="${secs}s" >/dev/null 2>&1
}

# --- jar location / build ---------------------------------------------------------

_harness_newest_jar() {
  find "$HARNESS_ROOT/server/build/libs" -maxdepth 1 -type f -name '*.jar' \
    ! -name '*-plain.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' \
    -exec ls -t {} + 2>/dev/null | head -1 || true
}

harness_find_jar() {
  if [[ -n "${CLUSTERPILOT_CHECK_JAR:-}" ]]; then
    [[ -f "$CLUSTERPILOT_CHECK_JAR" ]] || {
      harness_log "CLUSTERPILOT_CHECK_JAR not found: $CLUSTERPILOT_CHECK_JAR"
      return 1
    }
    echo "$CLUSTERPILOT_CHECK_JAR"
    return 0
  fi
  local jar
  jar="$(_harness_newest_jar)"
  if [[ -z "$jar" ]]; then
    harness_log "no server/build/libs/*.jar — building (gradlew :server:bootJar -x test)"
    (cd "$HARNESS_ROOT" && "${GRADLEW:-./gradlew}" -q :server:bootJar -x test) >&2 \
      || { harness_log "gradle build failed"; return 1; }
    jar="$(_harness_newest_jar)"
  fi
  [[ -n "$jar" ]] || { harness_log "gradle build produced no server/build/libs/*.jar"; return 1; }
  echo "$jar"
}

# --- jar lifecycle -----------------------------------------------------------------

# Launches `java -jar` in local mode (plain java -jar is local mode per
# application.yml — loopback bind, no login, filesystem kubeconfig). PORT is
# the resolved loopback port the caller announced as CLUSTERPILOT_PROBE_ORIGIN.
harness_launch_jar() {
  local jar="$1" port="$2" log="$3"
  env -u SPRING_PROFILES_ACTIVE \
      PORT="$port" \
      JAVA_TOOL_OPTIONS="-Djava.awt.headless=true" \
      java -jar "$jar" </dev/null >>"$log" 2>&1 &
  HARNESS_PID=$!
}

harness_jar_running() {
  [[ -n "${HARNESS_PID:-}" ]] && kill -0 "$HARNESS_PID" 2>/dev/null || return 1
  local state
  state="$(ps -o stat= -p "$HARNESS_PID" 2>/dev/null || true)"
  [[ "$state" != Z* ]]
}

harness_health_status() {
  curl -s -o /dev/null -w '%{http_code}' --max-time 2 \
    "http://127.0.0.1:$1/api/health" 2>/dev/null || true
}

# Bounded poll for GET /api/health -> 200. Returns 1 on timeout or early exit.
harness_health_wait() {
  local port="$1" secs="${2:-60}" deadline code="000"
  deadline=$(( $(date +%s) + secs ))
  while [[ $(date +%s) -lt $deadline ]]; do
    code="$(harness_health_status "$port")"
    [[ "$code" == "200" ]] && return 0
    harness_jar_running || return 1
    sleep 0.5
  done
  return 1
}

# SIGTERM -> bounded graceful window -> SIGKILL -> reap. `wait` must only run
# once the child is provably dead: waiting on a live child blocks for as long
# as the child lives, which would make the "bounded" teardown unbounded for a
# SIGTERM-ignoring jar and hang the caller's EXIT trap forever.
harness_stop_jar() {
  local secs="${1:-30}" deadline
  [[ -n "${HARNESS_PID:-}" ]] || return 0
  if harness_jar_running; then
    kill -TERM "$HARNESS_PID" 2>/dev/null || true
    deadline=$(( $(date +%s) + secs ))
    while harness_jar_running && [[ $(date +%s) -lt $deadline ]]; do
      sleep 0.5
    done
  fi
  if harness_jar_running; then
    kill -9 "$HARNESS_PID" 2>/dev/null || true
  fi
  wait "$HARNESS_PID" 2>/dev/null || true
  HARNESS_PID=""
}

harness_tail_log() {
  local file="$1" prefix="${2:-harness-lib:   }" lines="${3:-30}"
  tail -"$lines" "$file" 2>/dev/null | sed "s/^/$prefix/" >&2
}
