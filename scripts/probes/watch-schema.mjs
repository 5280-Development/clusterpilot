#!/usr/bin/env node
// REQ-602.3 — watch frame-schema probe leg (ConOps §3.1, D2).
//
// Seam under test: the `/ws` endpoint's REQ-003.1 wire protocol — plain JSON
// frames `{type, channel, context, namespace, kind, payload}` — and the
// informer → InformerDeltaBridge → WatchHub fan-out path, all invisible to
// the REST legs.
//
//   WS   ws(s)://<CLUSTERPILOT_PROBE_ORIGIN host:port>/ws
//   send {"type":"subscribe","channel":"resources","context":<ctx>,"kind":"pods"}
//   recv {"type":"subscribed", ...}                    subscription ack
//   recv {"type":"resource-delta", "channel":"resources", "context":<ctx>,
//         "namespace":<ns>, "kind":"pods", "payload":{action,name,uid,...}}
//
// Two assertion cells:
//   ws-subscribe   the `subscribed` ack echoes the registered filter with the
//                  full six-key frame shape
//   ws-delta:pods  the first `resource-delta` frame on the subscription is
//                  schema-valid per REQ-003 (non-empty namespace — pods are
//                  namespaced — and a DeltaPayload carrying action/name/uid)
//
// Session dependency (decided per IMPL-watch-schema-leg): the context's
// ClusterSession must already exist — InformerDeltaBridge attaches the delta
// listener to it, and this leg deliberately issues NO HTTP traffic so the
// REQ-602.5 verb scan sees subscribe/unsubscribe only. In the harness pass
// sorted leg order guarantees contexts-connect.sh has already connected the
// context; standalone, run contexts-connect.sh against the same origin first
// (a missing session is not an error for the hub — the subscribe is acked and
// the listener attaches on the next CONNECTED event — but with no connect
// ever arriving the delta cell times out -> FAIL).
//
// Client→server traffic: subscribe + unsubscribe only (REQ-602.5 audit).
//
// Leg contract (see scripts/real-cluster-check.sh header):
//   env  CLUSTERPILOT_PROBE_ORIGIN   base URL of the booted local-mode server
//   env  CLUSTERPILOT_CHECK_CONTEXT  kubeconfig context under test
//   exit 0 PASS · 2 SKIP (cannot run on this host) · 1 FAIL — every FAIL cell
//   dumps the connection error + every raw frame received for triage.
//
// Self-bound: the wait is capped at CLUSTERPILOT_PROBE_WS_WAIT_MS (default 60s),
// further clamped ~10s under CLUSTERPILOT_CHECK_LEG_TIMEOUT when that is set —
// the harness bound is a backstop, this leg never relies on it.
//
// Standalone:
//   CLUSTERPILOT_PROBE_ORIGIN=http://127.0.0.1:<port> \
//   CLUSTERPILOT_CHECK_CONTEXT=docker-desktop ./scripts/probes/watch-schema.mjs
//   (after contexts-connect.sh has connected the context on that origin)

const ORIGIN = process.env.CLUSTERPILOT_PROBE_ORIGIN ?? "";
const CONTEXT = process.env.CLUSTERPILOT_CHECK_CONTEXT ?? "docker-desktop";
const KIND = process.env.CLUSTERPILOT_PROBE_WS_KIND ?? "pods";
const CHANNEL = "resources";

const DEFAULT_WAIT_MS = 60_000;
const MARGIN_MS = 10_000; // stay this far under the harness leg bound
const FLOOR_MS = 5_000; // never wait less than this even under a tight bound

if (ORIGIN === "") {
  console.error("watch-schema: CLUSTERPILOT_PROBE_ORIGIN unset — leg cannot run");
  process.exit(2);
}
if (typeof WebSocket !== "function") {
  console.error("watch-schema: native WebSocket unavailable (need Node >=22) — leg cannot run");
  process.exit(2);
}

let waitMs = Number(process.env.CLUSTERPILOT_PROBE_WS_WAIT_MS) || DEFAULT_WAIT_MS;
const legTimeoutS = Number(process.env.CLUSTERPILOT_CHECK_LEG_TIMEOUT);
if (Number.isFinite(legTimeoutS) && legTimeoutS > 0) {
  waitMs = Math.min(waitMs, Math.max(FLOOR_MS, legTimeoutS * 1000 - MARGIN_MS));
}

const wsUrl = `${ORIGIN.replace(/^http/, "ws").replace(/\/+$/, "")}/ws`;
const subscription = { type: "subscribe", channel: CHANNEL, context: CONTEXT, kind: KIND };

const cell = (name, status, detail) =>
  console.log(`${name.padEnd(30)} ${status.padEnd(5)} ${detail}`);

// Every raw frame text, capped so a chatty socket can't grow the dump forever.
const rawFrames = [];
let connError = null;
let fails = 0;
let finished = false;

const dump = () => {
  if (connError !== null) {
    console.log("----- connection error -----");
    console.log(connError);
  }
  console.log(`----- frames received (${rawFrames.length}) -----`);
  for (const f of rawFrames) console.log(f);
  console.log("----- end frames -----");
};

const failCell = (name, detail) => {
  cell(name, "FAIL", detail);
  fails += 1;
};

// REQ-003.1 frame shape: all six keys present (null fields serialize as JSON
// null per WsFrames.Frame). Returns the list of absent keys.
const missingKeys = (f) =>
  ["type", "channel", "context", "namespace", "kind", "payload"].filter(
    (k) => !(k in f),
  );

const isPlainObject = (v) => typeof v === "object" && v !== null && !Array.isArray(v);
const nonEmptyString = (v) => typeof v === "string" && v.length > 0;

const problems = [];
let ackOk = false;
let deltaOk = false;

const finish = (code) => {
  if (finished) return;
  finished = true;
  try {
    if (ws.readyState === WebSocket.OPEN) {
      // Tidy withdraw — allowed control traffic; also exercises the
      // unsubscribe path the REQ-602.5 audit whitelists.
      ws.send(JSON.stringify({ ...subscription, type: "unsubscribe" }));
    }
    ws.close();
  } catch {
    /* closing is best-effort */
  }
  process.exit(code);
};

const conclude = () => {
  if (!ackOk) {
    failCell(
      "ws-subscribe",
      connError !== null
        ? `connection failed before subscribed ack (${connError.split("\n")[0]})`
        : "no schema-valid subscribed ack within wait",
    );
  }
  if (ackOk && !deltaOk) {
    failCell(
      `ws-delta:${KIND}`,
      `no schema-valid resource-delta within ${Math.round(waitMs / 1000)}s` +
        (problems.length > 0 ? ` — malformed: ${problems.join("; ")}` : ""),
    );
  }
  if (fails > 0) {
    dump();
    finish(1);
  }
  finish(0);
};

const deadline = setTimeout(conclude, waitMs);
deadline.unref?.();

const ws = new WebSocket(wsUrl);

ws.addEventListener("open", () => {
  ws.send(JSON.stringify(subscription));
});

ws.addEventListener("error", (ev) => {
  // Undici's ErrorEvent carries an .error whose message is often empty — the
  // class name (e.g. TypeError on a refused/dead endpoint) plus the close
  // code the 'close' event appends are the triage signal.
  const err = ev?.error ?? ev;
  const what =
    err instanceof Error
      ? `${err.name}${err.message ? `: ${err.message}` : ""}`
      : String(err);
  connError = `WebSocket error (${what})`;
});

ws.addEventListener("close", (ev) => {
  if (finished) return;
  const tail = `; socket closed code=${ev?.code ?? "?"}${ev?.reason ? ` reason=${ev.reason}` : ""}`;
  if (connError !== null) {
    connError += tail;
  } else if (!ackOk) {
    connError = `socket closed before subscribed ack${tail}`;
  } else if (!deltaOk) {
    connError = `socket closed before a resource-delta arrived${tail}`;
  }
  conclude();
});

ws.addEventListener("message", (ev) => {
  const text =
    typeof ev.data === "string"
      ? ev.data
      : Buffer.from(ev.data).toString("utf8");
  if (rawFrames.length < 200) rawFrames.push(text);

  let frame;
  try {
    frame = JSON.parse(text);
  } catch {
    problems.push("unparseable frame (non-JSON)");
    return;
  }
  if (!isPlainObject(frame)) {
    problems.push("frame is not a JSON object");
    return;
  }
  const missing = missingKeys(frame);
  if (missing.length > 0) {
    problems.push(`frame type=${String(frame.type)} missing keys: ${missing.join(",")}`);
    if (frame.type === "error") {
      failCell("ws-subscribe", `server error frame missing keys (${missing.join(",")})`);
      dump();
      finish(1);
    }
    return;
  }

  if (frame.type === "error") {
    failCell(
      "ws-subscribe",
      `server rejected the subscription: ${frame.payload?.message ?? "(no message)"}`,
    );
    dump();
    finish(1);
    return;
  }

  if (!ackOk) {
    if (frame.type !== "subscribed") {
      problems.push(`pre-ack frame type=${frame.type} (want subscribed)`);
      return;
    }
    const bad = [];
    if (frame.channel !== CHANNEL) bad.push(`channel=${frame.channel}`);
    if (frame.context !== CONTEXT) bad.push(`context=${frame.context}`);
    if (frame.kind !== KIND) bad.push(`kind=${frame.kind}`);
    if (bad.length > 0) {
      failCell("ws-subscribe", `ack echoes wrong filter: ${bad.join(" ")}`);
      dump();
      finish(1);
      return;
    }
    ackOk = true;
    cell(
      "ws-subscribe",
      "PASS",
      `subscribed ack on ${CHANNEL} ctx=${CONTEXT} kind=${KIND} (6-key frame)`,
    );
    return;
  }

  // Post-ack: wait for a resource-delta on our subscription scope.
  if (frame.type !== "resource-delta") return;
  if (
    frame.channel !== CHANNEL ||
    frame.context !== CONTEXT ||
    frame.kind !== KIND
  ) {
    problems.push(
      `out-of-scope delta channel=${frame.channel} context=${frame.context} kind=${frame.kind}`,
    );
    return;
  }
  const bad = [];
  if (!nonEmptyString(frame.namespace)) bad.push("namespace empty/non-string");
  const p = frame.payload;
  if (!isPlainObject(p)) {
    bad.push("payload not an object");
  } else {
    if (!["add", "update", "delete"].includes(p.action)) {
      bad.push(`payload.action=${String(p.action)}`);
    }
    if (!nonEmptyString(p.name)) bad.push("payload.name empty");
    if (!nonEmptyString(p.uid)) bad.push("payload.uid empty");
  }
  if (bad.length > 0) {
    failCell(`ws-delta:${KIND}`, `resource-delta malformed: ${bad.join("; ")}`);
    dump();
    finish(1);
    return;
  }
  deltaOk = true;
  cell(
    `ws-delta:${KIND}`,
    "PASS",
    `resource-delta ${p.action} ${frame.namespace}/${p.name} — type/context/ns/kind/payload per REQ-003`,
  );
  finish(0);
});
