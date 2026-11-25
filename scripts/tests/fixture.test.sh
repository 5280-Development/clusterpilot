#!/usr/bin/env bash
# Regression suite for scripts/probes/fixture.sh + scripts/probes/fixture.yaml
# (REQ-603.1/.2).
#
# Hermetic: a stubbed kubectl records every invocation and simulates
# clusterpilot-e2e namespace presence via a marker file, so apply/wait/delete/
# get behavior is asserted without a cluster. The live-cluster gate (server
# dry-run + a real --with-fixture apply/teardown, incl. SIGINT) is the
# REQ-603 verification run, not this suite.
#
#   scripts/tests/fixture.test.sh
#
# Exit 0 when every check passes, 1 otherwise.

set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
FIXTURE_SH="$ROOT/scripts/probes/fixture.sh"
FIXTURE_YAML="$ROOT/scripts/probes/fixture.yaml"

PASS=0; FAIL=0
ok()  { PASS=$((PASS+1)); echo "ok   - $1"; }
bad() { FAIL=$((FAIL+1)); echo "FAIL - $1" >&2; }

# expect <desc> <actual> <expected>
expect() {
  if [[ "$2" == "$3" ]]; then ok "$1"
  else bad "$1 — expected [$3], got [$2]"; fi
}

SCRATCH="$(mktemp -d "${TMPDIR:-/tmp}/clusterpilot-fixture-test.XXXXXX")"
KUBECTL_LOG="$SCRATCH/kubectl.log"
NS_PRESENT="$SCRATCH/ns-present"
cleanup_test() { rm -rf "$SCRATCH"; }
trap cleanup_test EXIT

export KUBECTL_LOG NS_PRESENT

# --- stub toolchain ------------------------------------------------------------
STUBBIN="$SCRATCH/bin"; mkdir -p "$STUBBIN"
cat > "$STUBBIN/kubectl" <<'EOF'
#!/usr/bin/env bash
# Records the invocation, then simulates:
#   apply   -> KUBECTL_APPLY_RC (default 0)
#   wait/rollout -> KUBECTL_WAIT_RC (default 0)
#   delete  -> NotFound rc 1 when $NS_PRESENT absent; otherwise removes the
#              marker unless KUBECTL_DELETE_LEAVES_NS=1; rc KUBECTL_DELETE_RC
#   get     -> KUBECTL_GET_ERROR text on stderr + rc 1 when set; else an
#              Active namespace when $NS_PRESENT exists, else NotFound rc 1
echo "$*" >> "$KUBECTL_LOG"
case " $* " in
  *" apply "*)
    exit "${KUBECTL_APPLY_RC:-0}" ;;
  *" wait "*|*" rollout "*)
    exit "${KUBECTL_WAIT_RC:-0}" ;;
  *" delete "*)
    if [[ ! -f "$NS_PRESENT" ]]; then
      echo 'Error from server (NotFound): namespaces "clusterpilot-e2e" not found' >&2
      exit 1
    fi
    if [[ "${KUBECTL_DELETE_LEAVES_NS:-0}" != "1" ]]; then
      rm -f "$NS_PRESENT"
    fi
    exit "${KUBECTL_DELETE_RC:-0}" ;;
  *" get "*)
    if [[ -n "${KUBECTL_GET_ERROR:-}" ]]; then
      echo "$KUBECTL_GET_ERROR" >&2
      exit 1
    fi
    if [[ -f "$NS_PRESENT" ]]; then
      echo 'NAME           STATUS   AGE'
      echo 'clusterpilot-e2e   Active   30s'
      exit 0
    fi
    echo 'Error from server (NotFound): namespaces "clusterpilot-e2e" not found' >&2
    exit 1 ;;
esac
exit 0
EOF
chmod +x "$STUBBIN/kubectl"

# run_sourced <cmd...> -- sources fixture.sh in a fresh bash (stub kubectl on
# PATH, CLUSTERPILOT_CHECK_CONTEXT set) then runs <cmd...>. Caller env vars such as
# KUBECTL_APPLY_RC pass through ambient env to the stub.
run_sourced() {
  env PATH="$STUBBIN:$PATH" \
      CLUSTERPILOT_CHECK_CONTEXT="${CLUSTERPILOT_CHECK_CONTEXT:-stub-context}" \
      bash -c '. "$1"; shift; "$@"' _ "$FIXTURE_SH" "$@"
}

echo "== fixture module regression suite =="

# ==============================================================================
# 1. files exist
# ==============================================================================
[[ -f "$FIXTURE_SH" ]]   && ok "scripts/probes/fixture.sh exists" \
  || bad "scripts/probes/fixture.sh missing"
[[ -f "$FIXTURE_YAML" ]] && ok "scripts/probes/fixture.yaml exists" \
  || bad "scripts/probes/fixture.yaml missing"

if [[ ! -f "$FIXTURE_SH" || ! -f "$FIXTURE_YAML" ]]; then
  echo
  echo "fixture regression suite: $PASS pass, $FAIL fail"
  exit 1
fi

# ==============================================================================
# 2. sourced-module safety: defines functions, no workflow, no exits/options
# ==============================================================================
run_sourced declare -f fixture_apply >/dev/null 2>&1
expect "sourcing defines fixture_apply" "$?" "0"
run_sourced declare -f fixture_teardown >/dev/null 2>&1
expect "sourcing defines fixture_teardown" "$?" "0"

: > "$KUBECTL_LOG"
run_sourced true >/dev/null 2>&1
[[ ! -s "$KUBECTL_LOG" ]] \
  && ok "sourcing runs no kubectl workflow" \
  || bad "sourcing fixture.sh invoked kubectl: $(cat "$KUBECTL_LOG")"

grep -v '^[[:space:]]*#' "$FIXTURE_SH" | \
  grep -nE '(^|[;&|[:space:]])(exit|set[[:space:]]+-|set[[:space:]]+-o|trap)[[:space:];]' \
  && bad "fixture.sh contains exit/set -/trap — sourced module must only return" \
  || ok "no exit/set-options/trap in fixture.sh"

[[ ! -x "$FIXTURE_SH" ]] \
  && ok "fixture.sh not executable (library, never a leg)" \
  || bad "fixture.sh is executable — should be a sourced library"

# ==============================================================================
# 3. fixture_apply: manifest apply on the right context + bounded ready wait
# ==============================================================================
: > "$KUBECTL_LOG"
out="$(run_sourced fixture_apply 2>&1)"
expect "fixture_apply rc" "$?" "0"
grep -Eq -- "--context stub-context +apply +-f +.*/fixture\.yaml( |$)" "$KUBECTL_LOG" \
  && ok "apply hits fixture.yaml beside fixture.sh on \$CLUSTERPILOT_CHECK_CONTEXT" \
  || bad "apply invocation wrong: $(cat "$KUBECTL_LOG")"
grep -Eq -- "(-n +clusterpilot-e2e|--namespace[ =]clusterpilot-e2e)" "$KUBECTL_LOG" \
  && ok "wait is scoped to namespace clusterpilot-e2e" \
  || bad "no namespaced wait invocation: $(cat "$KUBECTL_LOG")"
grep -Eq -- "(wait|rollout).*timeout" "$KUBECTL_LOG" \
  && ok "ready wait is bounded (--timeout present)" \
  || bad "ready wait unbounded or missing: $(cat "$KUBECTL_LOG")"
grep -Eq -- "(wait|rollout).*(deployment|deploy)" "$KUBECTL_LOG" \
  && ok "ready wait targets the deployment" \
  || bad "ready wait does not target a deployment: $(cat "$KUBECTL_LOG")"
echo "$out" | grep -q "fixture_apply: PASS" \
  && ok "fixture_apply prints a PASS line" \
  || bad "no fixture_apply PASS line: $out"

: > "$KUBECTL_LOG"
KUBECTL_APPLY_RC=1 run_sourced fixture_apply >/dev/null 2>&1
[[ $? -ne 0 ]] \
  && ok "fixture_apply returns non-zero when apply fails" \
  || bad "fixture_apply swallowed an apply failure"

: > "$KUBECTL_LOG"
KUBECTL_WAIT_RC=1 run_sourced fixture_apply >/dev/null 2>&1
[[ $? -ne 0 ]] \
  && ok "fixture_apply returns non-zero when the ready wait fails" \
  || bad "fixture_apply swallowed a wait timeout"

# ==============================================================================
# 4. fixture_teardown: delete --wait, tolerate NotFound, verify, PASS/FAIL line
# ==============================================================================
touch "$NS_PRESENT"; : > "$KUBECTL_LOG"
out="$(run_sourced fixture_teardown 2>&1)"
expect "teardown rc (ns present)" "$?" "0"
grep -Eq -- "--context stub-context +delete +(ns|namespace) +clusterpilot-e2e" "$KUBECTL_LOG" \
  && ok "teardown deletes namespace clusterpilot-e2e on the context" \
  || bad "delete invocation wrong: $(cat "$KUBECTL_LOG")"
grep -Eq -- "delete.*--wait" "$KUBECTL_LOG" \
  && ok "delete uses --wait" || bad "delete missing --wait"
grep -Eq -- "delete.*--timeout=" "$KUBECTL_LOG" \
  && ok "delete is bounded (--timeout)" || bad "delete missing --timeout"
grep -Eq -- "delete.*--ignore-not-found" "$KUBECTL_LOG" \
  && ok "delete tolerates NotFound (--ignore-not-found)" \
  || bad "delete missing --ignore-not-found"
[[ ! -f "$NS_PRESENT" ]] \
  && ok "teardown removed the namespace" \
  || bad "namespace still present after teardown"
echo "$out" | grep -q "fixture_teardown: PASS" \
  && ok "teardown prints a PASS line" || bad "no teardown PASS line: $out"

# idempotent on an already-absent namespace (delete -> NotFound rc 1)
rm -f "$NS_PRESENT"; : > "$KUBECTL_LOG"
out="$(run_sourced fixture_teardown 2>&1)"
expect "teardown rc (ns already absent)" "$?" "0"
echo "$out" | grep -q "fixture_teardown: PASS" \
  && ok "idempotent teardown still prints PASS" \
  || bad "idempotent teardown did not report PASS: $out"

# namespace survives the delete -> FAIL
touch "$NS_PRESENT"; : > "$KUBECTL_LOG"
out="$(KUBECTL_DELETE_LEAVES_NS=1 run_sourced fixture_teardown 2>&1)"
[[ $? -ne 0 ]] \
  && ok "teardown rc non-zero when ns survives delete" \
  || bad "teardown reported success with ns still present"
echo "$out" | grep -q "fixture_teardown: FAIL" \
  && ok "teardown prints a FAIL line when ns survives" \
  || bad "no teardown FAIL line: $out"

# verification impossible (get errors non-NotFound) -> FAIL, not silent PASS
rm -f "$NS_PRESENT"; : > "$KUBECTL_LOG"
out="$(KUBECTL_GET_ERROR='Unable to connect to the server: connection refused' \
       run_sourced fixture_teardown 2>&1)"
[[ $? -ne 0 ]] \
  && ok "teardown rc non-zero when absence cannot be verified" \
  || bad "teardown claimed PASS without verifying absence"
echo "$out" | grep -q "fixture_teardown: FAIL" \
  && ok "unverifiable absence prints FAIL" \
  || bad "unverifiable absence not reported FAIL: $out"

# kubeconfig/context error contains "not found" but is NOT the API NotFound
# reason — this produced a certified-clean false PASS live (review repro).
rm -f "$NS_PRESENT"; : > "$KUBECTL_LOG"
out="$(KUBECTL_GET_ERROR='Error in configuration: context was not found for specified context: bogus' \
       run_sourced fixture_teardown 2>&1)"
[[ $? -ne 0 ]] \
  && ok "teardown rc non-zero on context config error" \
  || bad "teardown false-PASSed on 'context was not found' config error"
echo "$out" | grep -q "fixture_teardown: FAIL" \
  && ok "context config error prints FAIL" \
  || bad "context config error not reported FAIL: $out"

# kubectl absent from PATH -> 'command not found' also contains "not found";
# absence is unverified, never a PASS.
rm -f "$NS_PRESENT"; : > "$KUBECTL_LOG"
NO_KUBECTL_BIN="$SCRATCH/no-kubectl"; mkdir -p "$NO_KUBECTL_BIN"
# dirname is the only external the module needs at source time; keep it so the
# only missing tool is kubectl.
ln -sf "$(command -v dirname)" "$NO_KUBECTL_BIN/dirname"
out="$(env PATH="$NO_KUBECTL_BIN" CLUSTERPILOT_CHECK_CONTEXT=stub-context \
       "$(command -v bash)" -c '. "$1"; shift; "$@"' _ "$FIXTURE_SH" \
       fixture_teardown 2>&1)"
[[ $? -ne 0 ]] \
  && ok "teardown rc non-zero when kubectl is missing" \
  || bad "teardown false-PASSed with kubectl absent from PATH"
echo "$out" | grep -q "fixture_teardown: FAIL" \
  && ok "missing kubectl prints FAIL" \
  || bad "missing kubectl not reported FAIL: $out"

# ==============================================================================
# 5. manifest statics: 3 docs, kinds = Namespace/Deployment/Service only,
#    every doc labeled clusterpilot.dev/e2e, deployment replicas 1, selector label
# ==============================================================================
report="$(awk '
  function flush() { if (kind != "") printf "%s %d %d\n", kind, labeled, hasapp }
  /^---[[:space:]]*$/ { flush(); kind=""; labeled=0; hasapp=0; next }
  /^kind:[[:space:]]*/ { kind=$2 }
  /clusterpilot\.dev\/e2e:[[:space:]]*"?true"?/ { labeled=1 }
  /app:[[:space:]]*clusterpilot-e2e-nginx/ { hasapp=1 }
  END { flush() }
' "$FIXTURE_YAML")"

expect "manifest document count" "$(echo "$report" | wc -l | tr -d ' ')" "3"
kinds="$(echo "$report" | awk '{print $1}' | sort | tr '\n' ' ' | sed 's/ $//')"
expect "manifest kinds (no extras)" "$kinds" "Deployment Namespace Service"
unlabeled="$(echo "$report" | awk '$2==0 {c++} END{print c+0}')"
expect "every manifest object carries clusterpilot.dev/e2e" "$unlabeled" "0"
depl_app="$(echo "$report" | awk '$1=="Deployment" {print $3}')"
svc_app="$(echo "$report" | awk '$1=="Service" {print $3}')"
expect "deployment pod-template selects app: clusterpilot-e2e-nginx" "$depl_app" "1"
expect "service selects app: clusterpilot-e2e-nginx" "$svc_app" "1"
grep -Eq '^[[:space:]]+replicas:[[:space:]]*1[[:space:]]*$' "$FIXTURE_YAML" \
  && ok "deployment is replicas: 1" \
  || bad "deployment replicas is not 1"

echo
echo "fixture regression suite: $PASS pass, $FAIL fail"
[[ $FAIL -eq 0 ]]
