#!/usr/bin/env bash
# REQ-602.1 — contexts + connect probe leg (ConOps §3.1, D2).
#
# Seam under test: kubeconfig context enumeration + session connect.
#   GET  /api/contexts                   -> ContextInfo[]   (non-empty; every
#                                        kubeconfig context enumerated with
#                                        its clusterServer)
#   POST /api/clusters/{context}/connect -> ClusterConnection (status CONNECTED)
#
# Leg contract (see scripts/real-cluster-check.sh header):
#   env  CLUSTERPILOT_PROBE_ORIGIN   base URL of the booted local-mode server
#   env  CLUSTERPILOT_CHECK_CONTEXT  kubeconfig context under test
#   exit 0 PASS · 2 SKIP (cannot run on this host) · 1 FAIL — every FAIL cell
#   dumps the raw request/response for triage (ConOps §6).
#
# The connect call above is the single non-GET request in the probe suite;
# REQ-602.5's verb scan audits this file.
#
# Standalone:
#   CLUSTERPILOT_PROBE_ORIGIN=http://127.0.0.1:<port> \
#   CLUSTERPILOT_CHECK_CONTEXT=docker-desktop ./scripts/probes/contexts-connect.sh
set -uo pipefail

ORIGIN="${CLUSTERPILOT_PROBE_ORIGIN:-}"
CONTEXT="${CLUSTERPILOT_CHECK_CONTEXT:-docker-desktop}"
REQ_TIMEOUT="${CLUSTERPILOT_PROBE_REQ_TIMEOUT:-60}"

if [[ -z "$ORIGIN" ]]; then
  echo "contexts-connect: CLUSTERPILOT_PROBE_ORIGIN unset — leg cannot run" >&2
  exit 2
fi
for tool in curl jq; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "contexts-connect: $tool not on PATH — leg cannot run" >&2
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

# --- cell 1: GET /api/contexts enumerates ContextInfo[] ----------------------
CONTEXTS_BODY=""
request GET "/api/contexts"
if [[ "$CODE" != "200" ]]; then
  fail_cell "contexts" "GET /api/contexts -> HTTP $CODE (want 200)"
elif echo "$BODY" | jq -e '
    type == "array" and length > 0 and
    all(.[];
        (.name | type == "string" and length > 0) and
        (.clusterServer | type == "string" and length > 0))
  ' >/dev/null 2>&1; then
  CONTEXTS_BODY="$BODY"
  cell "contexts" "PASS" \
    "$(echo "$BODY" | jq 'length') contexts, each with name + clusterServer"
else
  fail_cell "contexts" "ContextInfo[] empty or missing name/clusterServer"
fi

# --- cell 2: parity with the ambient kubeconfig ------------------------------
# Every `kubectl config get-contexts` entry must appear in the API list —
# REQ-602.1's "every kubeconfig context enumerated" is a set check, not just
# a non-empty check. kubectl absent or a kubeconfig listing nothing makes the
# parity claim unverifiable here -> SKIP cell, never FAIL.
if [[ -n "$CONTEXTS_BODY" ]]; then
  if ! command -v kubectl >/dev/null 2>&1; then
    cell "kubeconfig-parity" "SKIP" "kubectl not on PATH"
  else
    KC_NAMES="$(kubectl config get-contexts -o name 2>/dev/null)"
    if [[ -z "$KC_NAMES" ]]; then
      cell "kubeconfig-parity" "SKIP" "kubectl listed no contexts"
    else
      MISSING="$(LC_ALL=C comm -23 \
        <(printf '%s\n' "$KC_NAMES" | LC_ALL=C sort) \
        <(printf '%s\n' "$CONTEXTS_BODY" | jq -r '.[].name' | LC_ALL=C sort))"
      if [[ -n "$MISSING" ]]; then
        cell "kubeconfig-parity" "FAIL" "contexts missing from /api/contexts"
        echo "----- kubeconfig contexts absent from API response -----"
        printf '%s\n' "$MISSING"
        echo "----- raw GET /api/contexts response -----"
        printf '%s\n' "$CONTEXTS_BODY"
        echo "----- end raw -----"
        FAILS=$((FAILS + 1))
      else
        cell "kubeconfig-parity" "PASS" \
          "$(printf '%s\n' "$KC_NAMES" | grep -c .) kubeconfig context(s) enumerated"
      fi
    fi
  fi
fi

# --- cell 3: connect the target context -> CONNECTED --------------------------
request POST "/api/clusters/$ENC_CTX/connect"
if [[ "$CODE" != "200" ]]; then
  fail_cell "connect:$CONTEXT" "connect -> HTTP $CODE (want 200 CONNECTED)"
elif echo "$BODY" | jq -e --arg c "$CONTEXT" \
    '.status == "CONNECTED" and .context == $c' >/dev/null 2>&1; then
  cell "connect:$CONTEXT" "PASS" "session CONNECTED"
else
  fail_cell "connect:$CONTEXT" \
    "ClusterConnection not CONNECTED for $CONTEXT"
fi

if [[ "$FAILS" -gt 0 ]]; then
  exit 1
fi
exit 0
