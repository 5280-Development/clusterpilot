#!/usr/bin/env node
// REQ-603.5 — exec round-trip fixture leg (ConOps §3.2, D4).
//
// Seam under test: the WebSocket↔apiserver exec stream — the least-covered
// protocol path in the suite. ExecService opens a real pods/exec upgrade
// against the fixture pod, pumps remote stdout/stderr into base64 `exec`
// frames, and forwards the process exit code.
//
//   1. discover a Ready fixture pod via kubectl (clusterpilot.dev/e2e objects
//      in clusterpilot-e2e only — a bounded poll so a still-starting fixture
//      fails bounded, not instantly)
//   2. subscribe the `exec` channel: params {pod:<pod>,
//      command:["echo","clusterpilot-probe"]} — argv form, so no shell path is
//      needed (REQ-603.5's "true" fallback applies when even argv exec
//      fails: a bare `["true"]` proves the channel round-trips via its
//      exit-code:0 frame)
//   3. assert the decoded stdout stream carries `clusterpilot-probe`
//
// Subscription routing: the exec channel names the pod in params.pod;
// WatchHub normalizes it into `kind`, so the ack echoes kind=<pod> and
// every exec frame arrives with kind=<pod>, namespace=clusterpilot-e2e.
//
// Policy: an exec subscribe is gated by ExecChannelPolicy — a live
// connection must exist (contexts-connect.sh, sorted earlier in the
// harness pass) and a READ_ONLY/locked-PROTECTED context gets a denial
// error frame -> FAIL + dump (the fixture legs never unlock).
//
// Client→server traffic: subscribe + unsubscribe only (the command rides
// the subscribe params — no exec-input needed).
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
//   CLUSTERPILOT_CHECK_CONTEXT=docker-desktop ./scripts/probes/fixture-exec-roundtrip.mjs
//   (after contexts-connect.sh + fixture_apply on that origin/context)

import { execFileSync } from "node:child_process";

const ORIGIN = process.env.CLUSTERPILOT_PROBE_ORIGIN ?? "";
const CONTEXT = process.env.CLUSTERPILOT_CHECK_CONTEXT ?? "docker-desktop";
const NAMESPACE = "clusterpilot-e2e";
const SELECTOR = "clusterpilot.dev/e2e=true";
const CHANNEL = "exec";
const TOKEN = "clusterpilot-probe";
const ECHO_COMMAND = ["echo", TOKEN];
const FALLBACK_COMMAND = ["true"];

const DEFAULT_WAIT_MS = 60_000;
const MARGIN_MS = 10_000; // stay this far under the harness leg bound
const FLOOR_MS = 5_000; // never wait less than this even under a tight bound
const KUBECTL_TIMEOUT_MS = 15_000;
const DISCOVERY_BUDGET_MS = 30_000; // bounded poll for a Ready fixture pod
const DISCOVERY_POLL_MS = 1_000;
const EXIT_GRACE_MS = 2_000; // stdout may trail the exit frame briefly

if (ORIGIN === "") {
  console.error("fixture-exec-roundtrip: CLUSTERPILOT_PROBE_ORIGIN unset — leg cannot run");
  process.exit(2);
}
if (typeof WebSocket !== "function") {
  console.error("fixture-exec-roundtrip: native WebSocket unavailable (need Node >=22) — leg cannot run");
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
    console.error("fixture-exec-roundtrip: kubectl not on PATH — leg cannot run");
    process.exit(2);
  }
  // A non-zero exit from `version --client` still proves the binary runs.
}

// ---- discover a Ready fixture pod -------------------------------------------
// Bounded poll: exec requires a running container — pointed at a fixture
// before it is ready this exhausts the budget -> bounded FAIL.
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

// 0 = primary `echo clusterpilot-probe`, 1 = argv fallback `true`.
let attempt = 0;
const subscriptionFor = (command) => ({
  type: "subscribe",
  channel: CHANNEL,
  context: CONTEXT,
  namespace: NAMESPACE,
  params: { pod, command },
});
let subscription = subscriptionFor(ECHO_COMMAND);

const problems = [];
let ackOk = false;
let fallbackAck = false;
let stdoutBuf = "";
let exitCode = null;
let tokenFound = false;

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
  const currentAcked = attempt === 0 ? ackOk : fallbackAck;
  if (!currentAcked) {
    failCell(
      "ws-subscribe",
      connError !== null
        ? `connection failed before subscribed ack (${connError.split("\n")[0]})`
        : `no subscribed ack within wait${attempt === 1 ? " (fallback resubscribe)" : ""}`,
    );
  }
  if (currentAcked && !tokenFound) {
    failCell(
      "exec-roundtrip",
      attempt === 0
        ? `no '${TOKEN}' on exec stdout within ${Math.round(waitMs / 1000)}s` +
            (exitCode !== null ? ` (remote exit ${exitCode})` : "")
        : `argv fallback 'true' did not round-trip (exit=${exitCode ?? "none"})` +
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
  } else if (!tokenFound) {
    connError = `socket closed before exec output arrived${tail}`;
  }
  conclude();
});

// REQ-603.5 fallback: when the argv echo cannot run at all (exec open
// failed or the remote exited non-zero), resubscribe with `["true"]` —
// the channel is proven by its exit-code:0 frame.
const startFallback = (why) => {
  attempt = 1;
  ackOk = false;
  exitCode = null;
  diagnostics.push(`primary exec attempt failed (${why}) — retrying with argv 'true'`);
  try {
    ws.send(JSON.stringify({ ...subscription, type: "unsubscribe" }));
    subscription = subscriptionFor(FALLBACK_COMMAND);
    ws.send(JSON.stringify(subscription));
  } catch (e) {
    failCell("exec-roundtrip", `could not send fallback resubscribe (${e?.message ?? e})`);
    dump();
    finish(1);
  }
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
    // A rejected control message (e.g. a policy denial) is not the
    // image's fault — the `true` fallback cannot help a denied channel.
    failCell(
      "ws-subscribe",
      `server rejected the subscription: ${frame.payload?.message ?? "(no message)"}`,
    );
    dump();
    finish(1);
    return;
  }

  if (frame.type === "subscribed") {
    const bad = [];
    if (frame.channel !== CHANNEL) bad.push(`channel=${frame.channel}`);
    if (frame.context !== CONTEXT) bad.push(`context=${frame.context}`);
    if (frame.namespace !== NAMESPACE) bad.push(`namespace=${frame.namespace}`);
    // normalizeExec copies params.pod into kind — the ack must echo it.
    if (frame.kind !== pod) bad.push(`kind=${frame.kind} (want ${pod})`);
    if (bad.length > 0) {
      failCell("ws-subscribe", `ack echoes wrong filter: ${bad.join(" ")}`);
      dump();
      finish(1);
      return;
    }
    if (attempt === 0) {
      ackOk = true;
      cell(
        "ws-subscribe",
        "PASS",
        `subscribed ack on ${CHANNEL} ctx=${CONTEXT} ns=${NAMESPACE} pod=${pod}`,
      );
    } else {
      fallbackAck = true;
      cell("ws-subscribe", "PASS", `fallback subscribed ack (argv 'true') on ${NAMESPACE}/${pod}`);
    }
    return;
  }

  // Post-ack: `exec` frames on our scope carry the terminal stream.
  if (frame.type !== "exec") {
    problems.push(`pre-ack/other frame type=${frame.type}`);
    return;
  }
  if (
    frame.channel !== CHANNEL ||
    frame.context !== CONTEXT ||
    frame.namespace !== NAMESPACE ||
    frame.kind !== pod
  ) {
    problems.push(
      `out-of-scope exec frame channel=${frame.channel} context=${frame.context} ns=${frame.namespace} kind=${frame.kind}`,
    );
    return;
  }
  const p = frame.payload;
  if (!isPlainObject(p)) {
    problems.push("exec payload not an object");
    return;
  }

  if (p.stream === "stdout" && nonEmptyString(p.data)) {
    stdoutBuf += Buffer.from(p.data, "base64").toString("utf8");
    if (!tokenFound && stdoutBuf.includes(TOKEN)) {
      tokenFound = true;
      cell(
        "exec-roundtrip",
        "PASS",
        `exec stdout on ${NAMESPACE}/${pod} carries '${TOKEN}'`,
      );
      finish(0);
    }
    return;
  }
  if (p.stream === "stderr" && nonEmptyString(p.data)) {
    diagnostics.push(`stderr: ${Buffer.from(p.data, "base64").toString("utf8").trim()}`);
    return;
  }
  if (p.stream === "exit") {
    const m = /^exit-code:(-?\d+)$/.exec(p.notice ?? "");
    exitCode = m ? Number(m[1]) : null;
    if (attempt === 1) {
      if (!fallbackAck) {
        // A stale exit frame from the primary exec, still draining while
        // the fallback subscribes — not the fallback's verdict.
        return;
      }
      if (exitCode === 0) {
        tokenFound = true; // channel round-trip proven without echo output
        cell(
          "exec-roundtrip",
          "PASS",
          `argv fallback 'true' on ${NAMESPACE}/${pod} exit-code:0 (echo unavailable)`,
        );
        finish(0);
      } else {
        failCell("exec-roundtrip", `fallback 'true' exited ${p.notice}`);
        dump();
        finish(1);
      }
      return;
    }
    // Primary: a non-zero exit means the echo could not run — try `true`.
    if (exitCode !== null && exitCode !== 0) {
      startFallback(`remote exit ${exitCode}`);
      return;
    }
    // exit-code:0 with the token still missing: the stream may trail the
    // exit frame by a few ms — grant a short grace before failing.
    if (!tokenFound) {
      setTimeout(() => {
        if (!finished && !tokenFound) {
          failCell("exec-roundtrip", `exec exited 0 but stdout never carried '${TOKEN}'`);
          dump();
          finish(1);
        }
      }, EXIT_GRACE_MS).unref?.();
    }
    return;
  }
  if (nonEmptyString(p.notice)) {
    problems.push(`notice=${p.notice}`);
    // Service advisories: the remote side could not start — retryable via
    // the `true` fallback on the primary attempt only.
    if (p.notice === "exec-failed" || p.notice === "invalid-request") {
      if (attempt === 0) {
        startFallback(`notice ${p.notice}`);
      } else {
        failCell("exec-roundtrip", `fallback 'true' also failed (${p.notice})`);
        dump();
        finish(1);
      }
    }
    return;
  }
  problems.push(`exec frame stream=${p.stream} with no data/notice`);
});
