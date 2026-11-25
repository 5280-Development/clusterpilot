#!/usr/bin/env bash
# REQ-602.2 — per-kind TableModel probe leg (ConOps §3.1, D2).
#
# Seam under test: the normalized table DTO — the largest fixture-vs-real
# drift surface. One assertion cell per kind:
#   GET /api/clusters/{context}/kinds/{kind}/table -> TableModel
#     pods, services, deployments  (PASS expected)
#     one discovered CRD kind      (PASS when the cluster has a CRD,
#                                   SKIP otherwise — never FAIL for "none")
#   GET /api/clusters/{context}/kinds             -> KindInfo[] for the CRD
#     discovery step (registry keys are `<plural>.<group>` for CRDs)
#
# The context's session must already exist — run contexts-connect.sh first,
# or let the harness's sorted leg order do it (contexts-connect.sh < this
# file). A context with no connection is a 404 -> FAIL + raw dump.
#
# Leg contract (see scripts/real-cluster-check.sh header):
#   env  CLUSTERPILOT_PROBE_ORIGIN   base URL of the booted local-mode server
#   env  CLUSTERPILOT_CHECK_CONTEXT  kubeconfig context under test
#   exit 0 PASS · 2 SKIP (cannot run on this host) · 1 FAIL — every FAIL cell
#   dumps the raw request/response for triage (ConOps §6). GETs only.
#
# Standalone:
#   CLUSTERPILOT_PROBE_ORIGIN=http://127.0.0.1:<port> \
#   CLUSTERPILOT_CHECK_CONTEXT=docker-desktop ./scripts/probes/table-dtos.sh
set -uo pipefail

ORIGIN="${CLUSTERPILOT_PROBE_ORIGIN:-}"
CONTEXT="${CLUSTERPILOT_CHECK_CONTEXT:-docker-desktop}"
REQ_TIMEOUT="${CLUSTERPILOT_PROBE_REQ_TIMEOUT:-60}"

if [[ -z "$ORIGIN" ]]; then
  echo "table-dtos: CLUSTERPILOT_PROBE_ORIGIN unset — leg cannot run" >&2
  exit 2
fi
for tool in curl jq; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "table-dtos: $tool not on PATH — leg cannot run" >&2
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

# check_table <kind> [cell-name] — GET the kind's TableModel and assert:
#   .kind echoes the requested registry key; .context is a string;
#   .columns is a non-empty array of {key,label,type,mandatory} with type in
#   the TableModel.CellType wire set; .rows is an array whose elements each
#   carry non-empty name+uid and a cells object (namespace may be null for
#   cluster-scoped kinds — asserted as allowed-absent, not required).
check_table() {
  local kind="$1" name="${2:-table:$1}" enc ncols nrows
  enc="$(jq -rn --arg v "$kind" '$v | @uri')"
  request GET "/api/clusters/$ENC_CTX/kinds/$enc/table"
  if [[ "$CODE" != "200" ]]; then
    fail_cell "$name" "table -> HTTP $CODE (want 200)"
    return
  fi
  if ! echo "$BODY" | jq -e --arg k "$kind" '
      .kind == $k and
      (.context | type == "string" and length > 0) and
      (.columns | type == "array" and length > 0 and
        all(.[];
            (.key | type == "string" and length > 0) and
            (.label | type == "string" and length > 0) and
            (.type as $t | ["text","number","age","status"] | index($t) != null) and
            (.mandatory | type == "boolean"))) and
      (.rows | type == "array" and
        all(.[];
            (.name | type == "string" and length > 0) and
            (.uid | type == "string" and length > 0) and
            (.cells | type == "object")))
    ' >/dev/null 2>&1; then
    fail_cell "$name" "TableModel malformed (want .kind=$kind + well-formed columns/rows)"
    return
  fi
  ncols="$(echo "$BODY" | jq '.columns | length')"
  nrows="$(echo "$BODY" | jq '.rows | length')"
  cell "$name" "PASS" "$ncols cols, $nrows rows"
}

# --- one PASS-expected cell per core kind ------------------------------------
for kind in pods services deployments; do
  check_table "$kind"
done

# --- CRD cell: discover via /kinds, PASS if found, SKIP if none ---------------
request GET "/api/clusters/$ENC_CTX/kinds"
if [[ "$CODE" != "200" ]]; then
  fail_cell "kinds" "kind discovery -> HTTP $CODE (want 200)"
elif ! echo "$BODY" | jq -e '
    type == "array" and
    all(.[];
        (.kind | type == "string" and length > 0) and
        (.kindName | type == "string" and length > 0) and
        (.namespaced | type == "boolean") and
        (.columns | type == "array"))
  ' >/dev/null 2>&1; then
  fail_cell "kinds" "KindInfo[] malformed"
else
  CRD="$(echo "$BODY" | jq -r \
    '[.[].kind | select(contains("."))] | .[0] // empty')"
  if [[ -z "$CRD" ]]; then
    cell "table:crd" "SKIP" "no CRD kinds discovered on $CONTEXT"
  else
    check_table "$CRD" "table:$CRD"
  fi
fi

if [[ "$FAILS" -gt 0 ]]; then
  exit 1
fi
exit 0
