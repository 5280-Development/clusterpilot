#!/usr/bin/env bash
# REQ-603.6 — fixture port-forward HTTP leg (ConOps §3.2, D4).
#
# Seam under test: the full PF chain end to end — POST opens a Fabric8
# LocalPortForward listener on 127.0.0.1, the resolved local port then
# carries real HTTP bytes to the fixture nginx Service. Mocks simulate the
# opener but never carry traffic; only this leg proves the tunnel moves
# bytes:
#   POST   /api/clusters/{ctx}/portforwards        -> 201 TunnelDescriptor
#          {kind:"services", namespace:"clusterpilot-e2e",
#           name:"clusterpilot-e2e-nginx", remotePort:80}  (ephemeral localPort)
#   GET    http://127.0.0.1:<descriptor.localPort>/ -> 200 + nginx body
#   DELETE /api/clusters/{ctx}/portforwards/{id}   -> 204
#   GET    /api/clusters/{ctx}/portforwards        -> id absent
#
# The context's session must already exist — POST .../portforwards answers
# 409 without one; sorted leg order guarantees contexts-connect.sh ran
# first (fixture-* legs only execute under --with-fixture, which also gates
# the fixture Service this targets).
#
# Leak contract: once a tunnel id exists the leg owes the server a close —
# an EXIT trap issues the DELETE and re-checks the list; a forward that is
# still present afterward (or whose absence cannot be verified) is itself a
# FAIL, even when a cell already failed. TERM/INT also route through the
# trap so a killed leg does not leak its tunnel.
#
# Leg contract (see scripts/real-cluster-check.sh header):
#   env  CLUSTERPILOT_PROBE_ORIGIN   base URL of the booted local-mode server
#   env  CLUSTERPILOT_CHECK_CONTEXT  kubeconfig context under test
#   exit 0 PASS · 2 SKIP (cannot run on this host) · 1 FAIL — every FAIL cell
#   dumps the raw request/response for triage (ConOps §6).
#
# Env overrides:
#   CLUSTERPILOT_PROBE_REQ_TIMEOUT   per-request curl bound, seconds (60)
#   CLUSTERPILOT_PF_HTTP_WAIT        seconds the HTTP cell may retry while the
#                                tunnel's upstream dial lands (20)
#   CLUSTERPILOT_PF_HTTP_PORT        counterfactual-failure seam: curl this port
#                                instead of the descriptor's localPort — a
#                                port the tunnel never opened must produce
#                                the FAIL cell + raw dump
#
# Standalone:
#   CLUSTERPILOT_PROBE_ORIGIN=http://127.0.0.1:<port> \
#   CLUSTERPILOT_CHECK_CONTEXT=docker-desktop \
#     ./scripts/probes/fixture-port-forward.sh
#   (after contexts-connect.sh connected the context and fixture_apply ran)
set -uo pipefail

ORIGIN="${CLUSTERPILOT_PROBE_ORIGIN:-}"
CONTEXT="${CLUSTERPILOT_CHECK_CONTEXT:-docker-desktop}"
REQ_TIMEOUT="${CLUSTERPILOT_PROBE_REQ_TIMEOUT:-60}"
HTTP_WAIT="${CLUSTERPILOT_PF_HTTP_WAIT:-20}"
HTTP_PORT_OVERRIDE="${CLUSTERPILOT_PF_HTTP_PORT:-}"
FIXTURE_NS="clusterpilot-e2e"
FIXTURE_SVC="clusterpilot-e2e-nginx"
FIXTURE_SVC_PORT=80

if [[ -z "$ORIGIN" ]]; then
  echo "fixture-port-forward: CLUSTERPILOT_PROBE_ORIGIN unset — leg cannot run" >&2
  exit 2
fi
for tool in curl jq; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "fixture-port-forward: $tool not on PATH — leg cannot run" >&2
    exit 2
  fi
done

FAILS=0
cell() { printf '%-34s %-5s %s\n' "$1" "$2" "$3"; }

CODE=""; BODY=""; REQ_METHOD=""; REQ_PATH=""
request() { # request <METHOD> <path> [json-body] -> CODE, BODY, REQ_METHOD, REQ_PATH
  REQ_METHOD="$1"; REQ_PATH="$2"
  local out args
  args=(-sS --max-time "$REQ_TIMEOUT" -X "$1")
  if [[ $# -ge 3 ]]; then
    args+=(-H "Content-Type: application/json" -d "$3")
  fi
  out="$(curl "${args[@]}" "$ORIGIN$2" -w $'\n%{http_code}' 2>&1)"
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
PF_BASE="/api/clusters/$ENC_CTX/portforwards"
TUNNEL_ID=""

# --- leak guard ---------------------------------------------------------------
# While TUNNEL_ID is set the leg owes the server a close. The DELETE result
# is never trusted on its own: the tunnel counts as closed only once the PF
# list verifiably lacks the id. Unverifiable (list request failed) counts as
# a leak — a PASS we cannot prove is a FAIL.
close_tunnel() { # returns 0 when the list verifiably lacks TUNNEL_ID
  [[ -z "$TUNNEL_ID" ]] && return 0
  request DELETE "$PF_BASE/$TUNNEL_ID"
  request GET "$PF_BASE"
  [[ "$CODE" == "200" ]] || return 1
  ! echo "$BODY" | jq -e --arg id "$TUNNEL_ID" \
    'type == "array" and any(.[]; .id == $id)' >/dev/null 2>&1
}

on_exit() {
  local rc=$?
  if [[ -n "$TUNNEL_ID" ]]; then
    if close_tunnel; then
      echo "fixture-port-forward: trap closed tunnel $TUNNEL_ID (leg rc=$rc)"
      TUNNEL_ID=""
    else
      echo "fixture-port-forward: FAIL — tunnel $TUNNEL_ID leaked" >&2
      echo "----- raw request/response ($REQ_METHOD $REQ_PATH) -----" >&2
      echo "HTTP $CODE" >&2
      printf '%s\n' "$BODY" >&2
      echo "----- end raw -----" >&2
      # Only `exit` rewrites the pending status inside an EXIT trap —
      # `return 1` would preserve a passing rc and mask the leak.
      exit 1
    fi
  fi
  return "$rc"
}
trap on_exit EXIT
# A killed leg still owes the close: route TERM/INT through the EXIT trap.
# (INT may have been SIG_IGN on entry for an async leg — untrappable then,
# and the harness's tree-kill still lands TERM first.)
trap 'exit 1' TERM INT

# --- cell 1: open the forward to the fixture Service ---------------------------
OPEN_PAYLOAD="$(jq -nc \
  --arg ns "$FIXTURE_NS" --arg n "$FIXTURE_SVC" --argjson rp "$FIXTURE_SVC_PORT" \
  '{kind:"services", namespace:$ns, name:$n, remotePort:$rp}')"

LOCAL_PORT=""
request POST "$PF_BASE" "$OPEN_PAYLOAD"
if [[ "$CODE" != "201" ]]; then
  fail_cell "pf-open:$FIXTURE_NS/$FIXTURE_SVC" \
    "POST portforwards -> HTTP $CODE (want 201)"
elif ! echo "$BODY" | jq -e \
    --arg ctx "$CONTEXT" --arg ns "$FIXTURE_NS" --arg n "$FIXTURE_SVC" '
    (.id | type == "string" and length > 0) and
    .context == $ctx and
    .targetKind == "services" and
    .namespace == $ns and .name == $n and
    (.localPort | type == "number" and . > 0) and
    (.remotePort | type == "number" and . > 0) and
    .state == "OPEN"
  ' >/dev/null 2>&1; then
  fail_cell "pf-open:$FIXTURE_NS/$FIXTURE_SVC" \
    "TunnelDescriptor malformed or not OPEN"
else
  TUNNEL_ID="$(echo "$BODY" | jq -r '.id')"
  LOCAL_PORT="$(echo "$BODY" | jq -r '.localPort')"
  cell "pf-open:$FIXTURE_NS/$FIXTURE_SVC" "PASS" \
    "tunnel $TUNNEL_ID on 127.0.0.1:$LOCAL_PORT -> :$(echo "$BODY" | jq -r '.remotePort') (backing $(echo "$BODY" | jq -r '.backingPod'))"
fi

# --- cell 2: real HTTP bytes through the tunnel --------------------------------
# The listener is bound before POST answers, but the upstream SPDY/WebSocket
# dial to the apiserver can lag it — a bounded retry is legitimate, a single
# shot is a flake source. CLUSTERPILOT_PF_HTTP_PORT swaps the dialed port (a port
# the tunnel never opened must FAIL + dump the raw curl error).
if [[ -n "$TUNNEL_ID" ]]; then
  HTTP_PORT="${HTTP_PORT_OVERRIDE:-$LOCAL_PORT}"
  TUN_CODE=""; TUN_BODY=""
  deadline=$(( $(date +%s) + HTTP_WAIT ))
  while :; do
    REQ_METHOD="GET"; REQ_PATH="http://127.0.0.1:$HTTP_PORT/ (via tunnel $TUNNEL_ID)"
    tun_out="$(curl -sS --max-time 5 "http://127.0.0.1:$HTTP_PORT/" \
      -w $'\n%{http_code}' 2>&1)"
    TUN_CODE="${tun_out##*$'\n'}"
    TUN_BODY="${tun_out%$'\n'*}"
    [[ "$TUN_CODE" == "200" ]] && break
    [[ $(date +%s) -ge $deadline ]] && break
    sleep 1
  done
  CODE="$TUN_CODE"; BODY="$TUN_BODY"
  if [[ "$TUN_CODE" != "200" ]]; then
    fail_cell "pf-http:$HTTP_PORT" \
      "GET through tunnel -> HTTP $TUN_CODE within ${HTTP_WAIT}s (want 200)"
  elif ! printf '%s' "$TUN_BODY" | grep -qi "nginx"; then
    fail_cell "pf-http:$HTTP_PORT" \
      "200 through tunnel but body is not the fixture nginx page"
  else
    cell "pf-http:$HTTP_PORT" "PASS" \
      "GET http://127.0.0.1:$HTTP_PORT/ -> 200, nginx welcome body"
  fi
fi

# --- cell 3: close and verify absence -------------------------------------------
if [[ -n "$TUNNEL_ID" ]]; then
  request DELETE "$PF_BASE/$TUNNEL_ID"
  if [[ "$CODE" != "204" ]]; then
    fail_cell "pf-close:$TUNNEL_ID" "DELETE -> HTTP $CODE (want 204)"
    # TUNNEL_ID stays set — the EXIT trap retries the close and, failing
    # that, reports the leak.
  else
    DEL_CODE="$CODE"
    request GET "$PF_BASE"
    if [[ "$CODE" != "200" ]]; then
      fail_cell "pf-close:$TUNNEL_ID" \
        "DELETE -> 204 but list unverifiable (GET -> HTTP $CODE)"
    elif echo "$BODY" | jq -e --arg id "$TUNNEL_ID" \
        'type == "array" and any(.[]; .id == $id)' >/dev/null 2>&1; then
      fail_cell "pf-close:$TUNNEL_ID" \
        "DELETE -> $DEL_CODE but tunnel still in PF list"
    else
      cell "pf-close:$TUNNEL_ID" "PASS" \
        "DELETE -> 204, tunnel absent from PF list"
      TUNNEL_ID=""   # closed + verified — the trap has nothing left to do
    fi
  fi
fi

if [[ "$FAILS" -gt 0 ]]; then
  exit 1
fi
exit 0
