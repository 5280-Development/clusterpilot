# shellcheck shell=bash
# REQ-603.2 — fixture workload lifecycle for `real-cluster-check.sh
# --with-fixture` (ConOps §3.2, §4, D4).
#
# SOURCED LIBRARY — the harness sources this file, calls fixture_apply after
# the probe server is healthy and before any fixture-* leg runs, and calls
# fixture_teardown from its EXIT trap (fires on success, failure, and
# interrupt). Contract rules for this file:
#   * functions + constants only — sourcing must run no workflow
#   * failure is a non-zero return, never terminating the caller
#   * shell options and traps belong to the harness — touch none of them
#   * fixture_teardown is idempotent and only reports PASS once it has
#     verified the namespace is absent
#
# Env consumed:
#   CLUSTERPILOT_CHECK_CONTEXT            kubeconfig context (docker-desktop)
#   CLUSTERPILOT_FIXTURE_READY_TIMEOUT    seconds for the deployment's ready
#                                     replica (60)
#   CLUSTERPILOT_FIXTURE_DELETE_TIMEOUT   seconds for namespace delete --wait (60)

readonly FIXTURE_NAMESPACE="clusterpilot-e2e"
readonly FIXTURE_DEPLOYMENT="clusterpilot-e2e-nginx"
readonly FIXTURE_READY_TIMEOUT="${CLUSTERPILOT_FIXTURE_READY_TIMEOUT:-60}"
readonly FIXTURE_DELETE_TIMEOUT="${CLUSTERPILOT_FIXTURE_DELETE_TIMEOUT:-60}"
# The manifest always sits beside this file, so the module still works when
# the harness runs with an overridden CLUSTERPILOT_PROBE_DIR.
readonly FIXTURE_MANIFEST="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/fixture.yaml"

fixture_apply() {
  local ctx="${CLUSTERPILOT_CHECK_CONTEXT:-docker-desktop}"
  kubectl --context "$ctx" apply -f "$FIXTURE_MANIFEST" || {
    echo "fixture_apply: FAIL — kubectl apply rejected $FIXTURE_MANIFEST" >&2
    return 1
  }
  # Bounded wait: the run must not start fixture-* legs before the 1-replica
  # deployment reports Available, and must not hang forever when it can't.
  kubectl --context "$ctx" -n "$FIXTURE_NAMESPACE" wait \
    --for=condition=Available "deployment/$FIXTURE_DEPLOYMENT" \
    --timeout="${FIXTURE_READY_TIMEOUT}s" || {
    echo "fixture_apply: FAIL — deployment/$FIXTURE_DEPLOYMENT not Available within ${FIXTURE_READY_TIMEOUT}s" >&2
    return 1
  }
  echo "fixture_apply: PASS — $FIXTURE_MANIFEST applied, deployment/$FIXTURE_DEPLOYMENT Available"
  return 0
}

fixture_teardown() {
  local ctx="${CLUSTERPILOT_CHECK_CONTEXT:-docker-desktop}"
  # Delete is best-effort --ignore-not-found; the decision below rests on a
  # verified get, never on this command's own exit code.
  kubectl --context "$ctx" delete namespace "$FIXTURE_NAMESPACE" \
    --ignore-not-found --wait --timeout="${FIXTURE_DELETE_TIMEOUT}s"

  local get_out get_rc
  get_out="$(kubectl --context "$ctx" get namespace "$FIXTURE_NAMESPACE" 2>&1)"
  get_rc=$?
  if [[ "$get_rc" -eq 0 ]]; then
    echo "fixture_teardown: FAIL — namespace $FIXTURE_NAMESPACE still present after delete" >&2
    return 1
  fi
  # Verified absence means the apiserver answered with the Status reason
  # (NotFound) — anything else non-zero ('context was not found' config
  # errors, 'command not found', connection refused) is *unverified*, never
  # a PASS: those messages contain the words "not found" while the
  # namespace may still be Active on the cluster.
  if [[ "$get_out" != *"(NotFound)"* ]]; then
    echo "fixture_teardown: FAIL — could not verify $FIXTURE_NAMESPACE absence: $get_out" >&2
    return 1
  fi
  echo "fixture_teardown: PASS — namespace $FIXTURE_NAMESPACE absent"
  return 0
}
