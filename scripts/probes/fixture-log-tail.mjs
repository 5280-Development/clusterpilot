#!/usr/bin/env node
// REQ-603.4 — log-tail fixture leg (ConOps §3.2, D4).
//
// Seam under test: real container log retrieval through the `logs` WS
// channel — LogService resolving the named pod, opening a follow
// LogWatch against the apiserver, and draining lines into
// WatchHub fan-out. Mock-server fakes never cross the container runtime.
//
//   1. discover a Ready fixture pod via kubectl (clusterpilot.dev/e2e objects
//      in clusterpilot-e2e only — a bounded poll so a still-starting fixture
//      fails bounded, not instantly)
//   2. subscribe the `logs` channel: params {source:"pods", name:<pod>,
//      tail:100} — a pod-source subscription is the ungated plain read
//      (LogChannelPolicy); the nginx startup banner replays as `log`
//      frames from the bounded tail
//   3. assert >=1 `log` frame carrying a non-empty payload.line with
//      correct channel/context/namespace/kind scope fields
//
// Session dependency (same as watch-schema.mjs): the context's
// ClusterSession must already exist — in the harness pass sorted leg
// order guarantees contexts-connect.sh has connected the context.
// Standalone: run contexts-connect.sh and apply the fixture first.
//
// Client→server traffic: subscribe + unsubscribe only.
//
// Leg contract (see scripts/real-cluster-check.sh header):
//   env  CLUSTERPILOT_PROBE_ORIGIN   base URL of the booted local-mode server
//   env  CLUSTERPILOT_CHECK_CONTEXT  kubeconfig context under test
//   exit 0 PASS · 2 SKIP (cannot run on this host) · 1 FAIL — every FAIL
//   cell dumps kubectl diagnostics + every raw frame received for triage.
//
// Self-bound: the wait is capped at CLUSTERPILOT_PROBE_WS_WAIT_MS (default
// 60s), further clamped ~10s under CLUSTERPILOT_CHECK_LEG_TIMEOUT when that is
// set — the harness bound is a backstop, this leg never relies on it.
//
// Standalone:
//   CLUSTERPILOT_PROBE_ORIGIN=http://127.0.0.1:<port> \
//   CLUSTERPILOT_CHECK_CONTEXT=docker-desktop ./scripts/probes/fixture-log-tail.mjs
//   (after contexts-connect.sh + fixture_apply on that origin/context)

import { execFileSync } from "node:child_process";

const ORIGIN = process.env.CLUSTERPILOT_PROBE_ORIGIN ?? "";
const CONTEXT = process.env.CLUSTERPILOT_CHECK_CONTEXT ?? "docker-desktop";
const NAMESPACE = "clusterpilot-e2e";
const SELECTOR = "clusterpilot.dev/e2e=true";
const CHANNEL = "logs";

const DEFAULT_WAIT_MS = 60_000;
const MARGIN_MS = 10_000; // stay this far under the harness leg bound
const FLOOR_MS = 5_000; // never wait less than this even under a tight bound
const KUBECTL_TIMEOUT_MS = 15_000;
const DISCOVERY_BUDGET_MS = 30_000; // bounded poll for a Ready fixture pod
const DISCOVERY_POLL_MS = 1_000;

if (ORIGIN === "") {
  console.error("fixture-log-tail: CLUSTERPILOT_PROBE_ORIGIN unset — leg cannot run");
  process.exit(2);
}
if (typeof WebSocket !== "function") {
  console.error("fixture-log-tail: native WebSocket unavailable (need Node >=22) — leg cannot run");
  process.exit(2);
}

let waitMs = Number(process.env.CLUSTERPILOT_PROBE_WS_WAIT_MS) || DEFAULT_WAIT_MS;
const legTimeoutS = Number(process.env.CLUSTERPILOT_CHECK_LEG_TIMEOUT);
if (Number.isFinite(legTimeoutS) && legTimeoutS > 0) {
  waitMs = Math.min(waitMs, Math.max(FLOOR_MS, legTimeoutS * 1000 - MARGIN_MS));
}

const wsUrl = `${ORIGIN.replace(/^http/, "ws").replace(/\/+$/, "")}/ws`;

const cell = (name, status, detail) =>
  console.log(`${name.padEnd(30)} ${status.padEnd(5)} ${detail}`);

// Every raw frame text, capped so a chatty socket can't grow the dump
// forever; kubectl diagnostics ride alongside for triage.
const rawFrames = [];
const diagnostics = [];
let connError = null;
let fails = 0;
let finished = false;

const dump = () => {
  if (connError !== null) {
    console.log("----- connection error -----");
    console.log(connError);
  }
  if (diagnostics.length > 0) {
    console.log("----- kubectl diagnostics -----");
    for (const d of diagnostics) console.log(d);
  }
  console.log(`----- frames received (${rawFrames.length}) -----`);
  for (const f of rawFrames) console.log(f);
  console.log("----- end frames -----");
};

const failCell = (name, detail) => {
  cell(name, "FAIL", detail);
  fails += 1;
};

const isPlainObject = (v) => typeof v === "object" && v !== null && !Array.isArray(v);
const nonEmptyString = (v) => typeof v === "string" && v.length > 0;

const kubectlDiag = (label, e) => {
  const stderr = e?.stderr != null ? String(e.stderr).trim() : "";
  const code = e?.status ?? e?.code ?? "?";
  return `${label} -> exit ${code}${stderr ? `: ${stderr}` : ` (${e?.message ?? e})`}`;
};

const kubectlJson = (args) => {
  const out = execFileSync("kubectl", ["--context", CONTEXT, ...args], {
    encoding: "utf8",
    timeout: KUBECTL_TIMEOUT_MS,
    stdio: ["ignore", "pipe", "pipe"],
    maxBuffer: 8 * 1024 * 1024,
  });
  return JSON.parse(out);
};

const sleepSync = (ms) => {
  Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms);
};

// kubectl exists on PATH — otherwise this host cannot run the leg.
try {
  execFileSync("kubectl", ["version", "--client"], {
    stdio: "ignore",
    timeout: KUBECTL_TIMEOUT_MS,
  });
} catch (e) {
  if (e?.code === "ENOENT") {
    console.error("fixture-log-tail: kubectl not on PATH — leg cannot run");
    process.exit(2);
  }
  // A non-zero exit from `version --client` still proves the binary runs.
}

// ---- discover a Ready fixture pod -------------------------------------------
// Bounded poll: the fixture deployment's pod must be Running with a ready
// container — a pod-source logs subscription on a Pending/unready pod
// resolves to nothing (LogService emits no-ready-pods). Pointed at a
// fixture before it is ready this exhausts the budget -> bounded FAIL.
const discoveryDeadline = Date.now() + Math.min(DISCOVERY_BUDGET_MS, waitMs);
let pod = null;
let discoveryDiag = "no fixture pods listed";
while (pod === null && Date.now() < discoveryDeadline) {
  try {
    const list = kubectlJson([
      "-n", NAMESPACE,
      "get", "pods", "-l", SELECTOR,
      "-o", "json",
    ]);
    const items = Array.isArray(list?.items) ? list.items : [];
    const ready = items.find(
      (p) =>
        p?.status?.phase === "Running" &&
        Array.isArray(p?.status?.containerStatuses) &&
        p.status.containerStatuses.some((c) => c?.ready === true),
    );
    if (ready && nonEmptyString(ready?.metadata?.name)) {
      pod = ready.metadata.name;
      break;
    }
    discoveryDiag = `${items.length} fixture pod(s), none Ready`;
  } catch (e) {
    discoveryDiag = kubectlDiag(`kubectl -n ${NAMESPACE} get pods -l ${SELECTOR} -o json`, e);
  }
  sleepSync(DISCOVERY_POLL_MS);
}
if (pod === null) {
  cell("fixture-pod", "FAIL", `no Ready fixture pod in ${NAMESPACE} (fixture applied + Available?)`);
  diagnostics.push(discoveryDiag);
  dump();
  process.exit(1);
}
cell("fixture-pod", "PASS", `fixture pod ${NAMESPACE}/${pod} Ready`);

const subscription = {
  type: "subscribe",
  channel: CHANNEL,
  context: CONTEXT,
  namespace: NAMESPACE,
  params: { source: "pods", name: pod, tail: 100 },
};

const problems = [];
let ackOk = false;
let lineOk = false;

const finish = (code) => {
  if (finished) return;
  finished = true;
  try {
    if (ws.readyState === WebSocket.OPEN) {
      // Tidy withdraw — allowed control traffic.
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
        : "no subscribed ack within wait",
    );
  }
  if (ackOk && !lineOk) {
    failCell(
      "ws-logs",
      `no log line from ${NAMESPACE}/${pod} within ${Math.round(waitMs / 1000)}s` +
        (problems.length > 0 ? ` — malformed/notices: ${problems.join("; ")}` : ""),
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
  // Undici's ErrorEvent carries an .error whose message is often empty —
  // the class name plus the close code appended by 'close' are the triage
  // signal.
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
  } else if (!lineOk) {
    connError = `socket closed before a log line arrived${tail}`;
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
    if (frame.namespace !== NAMESPACE) bad.push(`namespace=${frame.namespace}`);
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
      `subscribed ack on ${CHANNEL} ctx=${CONTEXT} ns=${NAMESPACE} source=pods/${pod}`,
    );
    return;
  }

  // Post-ack: wait for a `log` frame on our scope carrying a line.
  if (frame.type !== "log") return;
  if (
    frame.channel !== CHANNEL ||
    frame.context !== CONTEXT ||
    frame.namespace !== NAMESPACE
  ) {
    problems.push(
      `out-of-scope log channel=${frame.channel} context=${frame.context} ns=${frame.namespace}`,
    );
    return;
  }
  const p = frame.payload;
  if (!isPlainObject(p)) {
    problems.push("log payload not an object");
    return;
  }
  if (nonEmptyString(p.notice)) {
    problems.push(`notice=${p.notice}${nonEmptyString(p.line) ? ` line=${p.line}` : ""}`);
    // Terminal advisories for a pod-source subscription — the stream is
    // never coming, so fail now rather than burning the whole wait.
    if (["invalid-request", "stream-failed", "no-ready-pods"].includes(p.notice)) {
      failCell("ws-logs", `log stream notice ${p.notice} for ${NAMESPACE}/${pod}`);
      dump();
      finish(1);
    }
    return;
  }
  if (!nonEmptyString(p.line)) {
    problems.push("log frame with neither line nor notice");
    return;
  }
  lineOk = true;
  const shown = p.line.length > 80 ? `${p.line.slice(0, 77)}...` : p.line;
  cell(
    "ws-logs",
    "PASS",
    `log line from ${frame.namespace}/${frame.kind} container=${p.container} seq=${p.seq}: ${JSON.stringify(shown)}`,
  );
  finish(0);
});
