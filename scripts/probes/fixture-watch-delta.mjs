#!/usr/bin/env node
// REQ-603.3 — live watch-delta fixture leg (ConOps §3.2, D4).
//
// Seam under test: real informer → InformerDeltaBridge → WatchHub delta
// fan-out — not just frame shape (watch-schema.mjs), but a delta caused by
// a real mutation the leg performs itself:
//
//   1. snapshot the fixture pod set via kubectl (clusterpilot.dev/e2e objects
//      in clusterpilot-e2e only)
//   2. subscribe the `resources` channel for pods in clusterpilot-e2e
//   3. on the `subscribed` ack, `kubectl scale` the fixture deployment
//      up by one replica (1→2 on a fresh fixture)
//   4. assert a `resource-delta` frame arrives with action `add` for a pod
//      name that was not in the baseline — with correct kind/context/ns
//
// Replay safety: an informer may replay its synced store as `add` deltas
// right after the listener attaches, so the baseline set (captured before
// subscribing) is subtracted — only a genuinely new pod's `add` satisfies
// the cell.
//
// The scale is the fixture run's own mutation: the leg only runs under
// --with-fixture, the target is the fixture deployment in clusterpilot-e2e,
// and fixture_teardown deletes the namespace afterward (no scale-down
// bookkeeping needed).
//
// Session dependency (same as watch-schema.mjs): the context's
// ClusterSession must already exist — in the harness pass sorted leg
// order guarantees contexts-connect.sh has connected the context.
// Standalone: run contexts-connect.sh and apply the fixture first.
//
// Client→server traffic: subscribe + unsubscribe only. The mutation is a
// kubectl call scoped to fixture objects (fixture-* legs are exempt from
// the REQ-602.5 verb scan, and this leg still adds no other WS verbs).
//
// Leg contract (see scripts/real-cluster-check.sh header):
//   env  CLUSTERPILOT_PROBE_ORIGIN   base URL of the booted local-mode server
//   env  CLUSTERPILOT_CHECK_CONTEXT  kubeconfig context under test
//   exit 0 PASS · 2 SKIP (cannot run on this host) · 1 FAIL — every FAIL
//   cell dumps kubectl stderr and every raw frame received for triage.
//
// Self-bound: the wait is capped at CLUSTERPILOT_PROBE_WS_WAIT_MS (default
// 60s), further clamped ~10s under CLUSTERPILOT_CHECK_LEG_TIMEOUT when that is
// set — the harness bound is a backstop, this leg never relies on it.
//
// Standalone:
//   CLUSTERPILOT_PROBE_ORIGIN=http://127.0.0.1:<port> \
//   CLUSTERPILOT_CHECK_CONTEXT=docker-desktop ./scripts/probes/fixture-watch-delta.mjs
//   (after contexts-connect.sh + fixture_apply on that origin/context)

import { execFile, execFileSync } from "node:child_process";

const ORIGIN = process.env.CLUSTERPILOT_PROBE_ORIGIN ?? "";
const CONTEXT = process.env.CLUSTERPILOT_CHECK_CONTEXT ?? "docker-desktop";
const NAMESPACE = "clusterpilot-e2e";
const DEPLOYMENT = "clusterpilot-e2e-nginx";
const POD_PREFIX = `${DEPLOYMENT}-`;
const SELECTOR = "clusterpilot.dev/e2e=true";
const KIND = "pods";
const CHANNEL = "resources";

const DEFAULT_WAIT_MS = 60_000;
const MARGIN_MS = 10_000; // stay this far under the harness leg bound
const FLOOR_MS = 5_000; // never wait less than this even under a tight bound
const KUBECTL_TIMEOUT_MS = 15_000;

if (ORIGIN === "") {
  console.error("fixture-watch-delta: CLUSTERPILOT_PROBE_ORIGIN unset — leg cannot run");
  process.exit(2);
}
if (typeof WebSocket !== "function") {
  console.error("fixture-watch-delta: native WebSocket unavailable (need Node >=22) — leg cannot run");
  process.exit(2);
}

let waitMs = Number(process.env.CLUSTERPILOT_PROBE_WS_WAIT_MS) || DEFAULT_WAIT_MS;
const legTimeoutS = Number(process.env.CLUSTERPILOT_CHECK_LEG_TIMEOUT);
if (Number.isFinite(legTimeoutS) && legTimeoutS > 0) {
  waitMs = Math.min(waitMs, Math.max(FLOOR_MS, legTimeoutS * 1000 - MARGIN_MS));
}

const wsUrl = `${ORIGIN.replace(/^http/, "ws").replace(/\/+$/, "")}/ws`;
const subscription = {
  type: "subscribe",
  channel: CHANNEL,
  context: CONTEXT,
  namespace: NAMESPACE,
  kind: KIND,
};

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

// kubectl exists on PATH — otherwise this host cannot run the leg.
try {
  execFileSync("kubectl", ["version", "--client"], {
    stdio: "ignore",
    timeout: KUBECTL_TIMEOUT_MS,
  });
} catch (e) {
  if (e?.code === "ENOENT") {
    console.error("fixture-watch-delta: kubectl not on PATH — leg cannot run");
    process.exit(2);
  }
  // A non-zero exit from `version --client` still proves the binary runs.
}

// ---- baseline: fixture deployment + its current pods ------------------------
// Both reads are bounded single calls; either failing means the fixture is
// absent/broken — a bounded FAIL with the kubectl stderr in the dump.
let currentReplicas;
const baseline = new Set();
try {
  const out = execFileSync(
    "kubectl",
    [
      "--context", CONTEXT,
      "-n", NAMESPACE,
      "get", `deployment/${DEPLOYMENT}`,
      "-o", "jsonpath={.spec.replicas}",
    ],
    { encoding: "utf8", timeout: KUBECTL_TIMEOUT_MS, stdio: ["ignore", "pipe", "pipe"] },
  );
  currentReplicas = Number(out.trim());
  if (!Number.isInteger(currentReplicas) || currentReplicas < 0) {
    cell("fixture-scale", "FAIL", `deployment/${DEPLOYMENT} .spec.replicas unparsable: ${out.trim()}`);
    diagnostics.push(`jsonpath .spec.replicas -> ${JSON.stringify(out)}`);
    dump();
    process.exit(1);
  }
} catch (e) {
  cell("fixture-scale", "FAIL", `deployment/${DEPLOYMENT} not readable in ${NAMESPACE} (fixture applied?)`);
  diagnostics.push(kubectlDiag(`kubectl -n ${NAMESPACE} get deployment/${DEPLOYMENT}`, e));
  dump();
  process.exit(1);
}
try {
  const out = execFileSync(
    "kubectl",
    [
      "--context", CONTEXT,
      "-n", NAMESPACE,
      "get", "pods", "-l", SELECTOR,
      "-o", "jsonpath={.items[*].metadata.name}",
    ],
    { encoding: "utf8", timeout: KUBECTL_TIMEOUT_MS, stdio: ["ignore", "pipe", "pipe"] },
  );
  for (const name of out.trim().split(/\s+/)) {
    if (name !== "") baseline.add(name);
  }
} catch (e) {
  diagnostics.push(kubectlDiag(`kubectl -n ${NAMESPACE} get pods -l ${SELECTOR}`, e));
  // A failed baseline read is not fatal on its own — but then any `add`
  // could masquerade as "new", so the delta cell below cannot run.
  cell("fixture-scale", "FAIL", "could not snapshot fixture pod set");
  dump();
  process.exit(1);
}

const problems = [];
let ackOk = false;
let scaleFailed = false;
let deltaOk = false;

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
  if (ackOk && scaleFailed) {
    failCell("fixture-scale", `kubectl scale ${DEPLOYMENT} -> ${currentReplicas + 1} failed`);
  }
  if (ackOk && !scaleFailed && !deltaOk) {
    failCell(
      "ws-delta:add",
      `no add resource-delta for a new ${POD_PREFIX}* pod within ${Math.round(waitMs / 1000)}s` +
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
  } else if (!deltaOk) {
    connError = `socket closed before the add delta arrived${tail}`;
  }
  conclude();
});

// Scale only once the subscription is registered: the delta listener
// attaches before the ack is emitted, so a scale issued on the ack cannot
// slip a pod add past an unattached informer.
const scaleFixture = () => {
  execFile(
    "kubectl",
    [
      "--context", CONTEXT,
      "-n", NAMESPACE,
      "scale", `deployment/${DEPLOYMENT}`,
      `--replicas=${currentReplicas + 1}`,
    ],
    { timeout: KUBECTL_TIMEOUT_MS },
    (err, stdout, stderr) => {
      if (finished) return;
      if (err) {
        scaleFailed = true;
        diagnostics.push(
          kubectlDiag(`kubectl -n ${NAMESPACE} scale deployment/${DEPLOYMENT} --replicas=${currentReplicas + 1}`, err),
        );
        if (stderr) diagnostics.push(String(stderr).trim());
        conclude();
        return;
      }
      cell(
        "fixture-scale",
        "PASS",
        `deployment/${DEPLOYMENT} scaled ${currentReplicas} -> ${currentReplicas + 1} in ${NAMESPACE}`,
      );
      if (stdout && String(stdout).trim() !== "") diagnostics.push(String(stdout).trim());
    },
  );
};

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
      `subscribed ack on ${CHANNEL} ctx=${CONTEXT} ns=${NAMESPACE} kind=${KIND}`,
    );
    scaleFixture();
    return;
  }

  // Post-ack: wait for the new pod's `add` resource-delta on our scope.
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
  if (frame.namespace !== NAMESPACE) {
    problems.push(`delta outside fixture namespace: ns=${frame.namespace}`);
    return;
  }
  const p = frame.payload;
  if (!isPlainObject(p) || p.action !== "add") return;
  if (!nonEmptyString(p.name) || !p.name.startsWith(POD_PREFIX)) {
    problems.push(`add delta for non-fixture pod name=${String(p?.name)}`);
    return;
  }
  if (baseline.has(p.name)) return; // informer replay of the pre-scale pod
  const bad = [];
  if (!nonEmptyString(p.uid)) bad.push("payload.uid empty");
  if (bad.length > 0) {
    failCell("ws-delta:add", `resource-delta malformed: ${bad.join("; ")}`);
    dump();
    finish(1);
    return;
  }
  deltaOk = true;
  cell(
    "ws-delta:add",
    "PASS",
    `resource-delta add ${frame.namespace}/${p.name} — new fixture pod delta on subscribed scope`,
  );
  finish(0);
});
