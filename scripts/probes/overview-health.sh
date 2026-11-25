#!/usr/bin/env bash
# REQ-602.4 — namespace overview + health probe leg (ConOps §3.1).
#
# Seam under test: the aggregate namespace-overview DTO (crosses several
# informer caches at once) and the liveness endpoint:
#   GET /api/clusters/{context}/namespaces/overview?namespaces=default
#       -> List<NamespaceOverview> — SRS overview fields present and
#          non-empty for a real namespace
#   GET /api/health -> 200 {"status":"UP"}
#
# The overview route needs the context's session — run contexts-connect.sh
# first, or let the harness's sorted leg order do it. A context with no
# connection is a 404 -> FAIL + raw dump.
#
# Leg contract (see scripts/real-cluster-check.sh header):
#   env  CLUSTERPILOT_PROBE_ORIGIN   base URL of the booted local-mode server
#   env  CLUSTERPILOT_CHECK_CONTEXT  kubeconfig context under test
#   exit 0 PASS · 2 SKIP (cannot run on this host) · 1 FAIL — every FAIL cell
#   dumps the raw request/response for triage (ConOps §6). GETs only.
#
# Standalone:
#   CLUSTERPILOT_PROBE_ORIGIN=http://127.0.0.1:<port> \
#   CLUSTERPILOT_CHECK_CONTEXT=docker-desktop ./scripts/probes/overview-health.sh
set -uo pipefail

ORIGIN="${CLUSTERPILOT_PROBE_ORIGIN:-}"
CONTEXT="${CLUSTERPILOT_CHECK_CONTEXT:-docker-desktop}"
REQ_TIMEOUT="${CLUSTERPILOT_PROBE_REQ_TIMEOUT:-30}"
NS="${CLUSTERPILOT_PROBE_NAMESPACE:-default}"

if [[ -z "$ORIGIN" ]]; then
  echo "overview-health: CLUSTERPILOT_PROBE_ORIGIN unset — leg cannot run" >&2
  exit 2
fi
for tool in curl jq; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "overview-health: $tool not on PATH — leg cannot run" >&2
    exit 2
  fi
done

FAILS=0
cell() { printf '%-30s %-5s %s\n' "$1" "$2" "$3"; }

CODE=""; BODY=""; REQ_METHOD=""; REQ_PATH=""
request() { # request <METHOD> <path> -> CODE, BODY, REQ_METHOD, REQ_PATH
  REQ_METHOD="$1"; REQ_PATH="$2"
  local out
  out="$(curl -sS --max-time "$REQ_TIMEOUT" -X "$1" "$ORIGIN$2" \
        -w $'\n%{http_code}' 2>&1)"
  CODE="${out##*$'\n'}"
  BODY="${out%$'\n'*}"
}

fail_cell() { # fail_cell <name> <detail> — FAIL cell + raw response dump
  cell "$1" "FAIL" "$2"
  echo "----- raw request/response ($REQ_METHOD $REQ_PATH) -----"
  echo "HTTP $CODE"
  printf '%s\n' "$BODY"
  echo "----- end raw -----"
  FAILS=$((FAILS + 1))
}

ENC_CTX="$(jq -rn --arg v "$CONTEXT" '$v | @uri')"
ENC_NS="$(jq -rn --arg v "$NS" '$v | @uri')"

# --- cell 1: namespace overview DTO for the target namespace ------------------
# NamespaceOverview fields (SRS §3.1.4.2): context/name/status/createdAt
# non-empty strings (createdAt is null only for a missing namespace — so a
# real namespace must have it), labels/annotations objects, quotas/limitRanges
# arrays, and the pvcCounts/health/counts sub-DTOs with all numeric counters.
request GET "/api/clusters/$ENC_CTX/namespaces/overview?namespaces=$ENC_NS"
if [[ "$CODE" != "200" ]]; then
  fail_cell "ns-overview:$NS" "overview -> HTTP $CODE (want 200)"
elif echo "$BODY" | jq -e --arg ns "$NS" --arg ctx "$CONTEXT" '
    type == "array" and length >= 1 and
    (.[0] |
      .name == $ns and .context == $ctx and
      (.status | type == "string" and length > 0 and . != "NotFound") and
      (.createdAt | type == "string" and length > 0) and
      (.labels | type == "object") and
      (.annotations | type == "object") and
      (.quotas | type == "array") and
      (.limitRanges | type == "array") and
      (.pvcCounts | type == "object" and
        ([.bound, .pending, .lost, .other, .total] | all(type == "number"))) and
      (.health | type == "object" and
        ([.failingPods, .warningEvents, .recentRestarts] | all(type == "number"))) and
      (.counts | type == "object" and
        ([.services, .ingresses, .configMaps, .secrets] | all(type == "number"))))
  ' >/dev/null 2>&1; then
  cell "ns-overview:$NS" "PASS" \
    "overview DTO for '$NS' complete (status $(echo "$BODY" | jq -r '.[0].status'))"
else
  fail_cell "ns-overview:$NS" \
    "NamespaceOverview missing/empty fields for '$NS'"
fi

# --- cell 2: liveness endpoint -------------------------------------------------
request GET "/api/health"
if [[ "$CODE" != "200" ]]; then
  fail_cell "health" "GET /api/health -> HTTP $CODE (want 200)"
elif echo "$BODY" | jq -e '.status == "UP"' >/dev/null 2>&1; then
  cell "health" "PASS" "GET /api/health -> 200 UP"
else
  fail_cell "health" "health body not {\"status\":\"UP\"}"
fi

if [[ "$FAILS" -gt 0 ]]; then
  exit 1
fi
exit 0
