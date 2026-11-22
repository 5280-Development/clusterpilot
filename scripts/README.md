# scripts/ — KubeView verification + release harness

Harness contract documentation (REQ-605; ConOps §3, §4, §6; D4/D5). This
file documents what the harness on `feature/phase-7` actually ships —
and `scripts/check-docs.sh` machine-checks that claim: every shipped
script, flag, and `KUBEVIEW_*`/`PLAYWRIGHT_*` env var must be named here,
and every name used here must still exist in the sources. A stale name or
an undocumented read fails the check.

`packaging/README.md` covers release artifacts and signing hooks; this
file owns the check/probe harness.

## Quick reference

```sh
scripts/real-cluster-check.sh                  # probe suite vs a real cluster
scripts/real-cluster-check.sh --with-fixture   # + opt-in mutation legs
scripts/e2e-check.sh                           # Playwright browser suite
bash scripts/check-docs.sh                     # doc-vs-source cross-check

# hermetic regression suites (no cluster, no jar, no network):
bash scripts/tests/real-cluster-check.test.sh
bash scripts/tests/fixture.test.sh
bash scripts/tests/verb-inventory.test.sh
bash scripts/tests/e2e-check.test.sh
```

No reachable cluster? Both live checks hit the **skip-gate**: every leg
reports SKIP, the jar is never launched, and the script exits 0 — an
absent cluster is never red. Set `KUBECONFIG=/dev/null` to force it.

Host prerequisites: `bash` (3.2-safe throughout), `node` (free-port probe
+ `*.mjs` legs), `kubectl`, `curl`, `jq`, `java`; `npm` + one-time
`npx playwright install chromium` inside `ui/` for the e2e suite.

## Layout

| Path | Role |
|---|---|
| `scripts/real-cluster-check.sh` | REQ-601 probe harness: boots the jar, runs every leg in `scripts/probes/`, prints a PASS/SKIP/FAIL cell table |
| `scripts/e2e-check.sh` | REQ-604.2 wrapper: owns the jar lifecycle for the Playwright suite under `ui/` |
| `scripts/check-docs.sh` | REQ-605 doc-vs-source cross-check for this README (below) |
| `scripts/release-build.sh` | REQ-403.1 one-command release build (`gradlew -Prelease :server:releasePackage` + jpackage) |
| `scripts/release-matrix.sh` | REQ-403.3 full platform matrix: build + smoke per reachable target |
| `scripts/smoke-check.sh` | REQ-403.3 smoke check for ONE release artifact |
| `scripts/lib/harness-lib.sh` | Shared jar/kubectl lifecycle library sourced by both check wrappers — functions only, never runs a workflow |
| `scripts/probes/` | Probe-leg directory (contract + per-leg table below) |
| `scripts/tests/` | Hermetic regression suites (below) |
| `ui/playwright.config.ts` | Playwright config: baseURL resolution, `ui/e2e-artifacts/` output |
| `ui/e2e/app-boot.spec.ts` | REQ-604.1 spec: app boots, shell renders |
| `ui/e2e/connect-navigate.spec.ts` | REQ-604.1 spec: context connect + navigation (reads `KUBEVIEW_CHECK_CONTEXT`) |
| `ui/e2e/detail-tooling.spec.ts` | REQ-604.1 spec: detail tooling (reads `KUBEVIEW_CHECK_CONTEXT`) |

## scripts/real-cluster-check.sh

```sh
scripts/real-cluster-check.sh [--with-fixture]
```

Builds/locates the assembled jar, launches it in local mode on a resolved
free loopback port (`PORT` set on the jar's env, `SPRING_PROFILES_ACTIVE`
stripped via `env -u` so packaged/IDE profiles cannot leak in),
health-waits on `GET /api/health`, runs every registered probe leg in
sorted filename order, prints a per-leg PASS/FAIL/SKIP cell table, and
tears the jar down on exit (SIGTERM → bounded wait → SIGKILL → reap).

Exit codes:

| Code | Meaning |
|---|---|
| 0 | all legs PASS/SKIP, or the skip-gate fired |
| 1 | any leg FAIL, or the jar lifecycle failed |
| 2 | usage error: bad args, `--with-fixture` without `scripts/probes/fixture.sh`, `KUBEVIEW_CHECK_JAR` not found |

### Skip-gate (ConOps §4)

Preflight enumerates `kubectl config get-contexts -o name` and probes the
target context with a bounded `kubectl get --raw=/readyz`. If the context
(`KUBEVIEW_CHECK_CONTEXT`, default `docker-desktop`) is absent from the
kubeconfig or does not answer inside `KUBEVIEW_CHECK_CONTEXT_TIMEOUT`
(default 5s), **every leg reports SKIP, the jar is never launched, and
the script exits 0**. `KUBECONFIG=/dev/null` is the deterministic way to
exercise it.

### Leg contract

* **Registration** — executable `*.sh` / `*.mjs` files directly under the
  probe dir (default `scripts/probes/`, overridable via
  `KUBEVIEW_PROBE_DIR`), run in sorted filename order. `fixture.sh` is a
  sourced library, never a leg; `fixture-*` legs only register under
  `--with-fixture`.
* **Env exported to each leg** — `KUBEVIEW_PROBE_ORIGIN`
  (`http://127.0.0.1:<resolved-port>`, the freshly launched local-mode
  server) and `KUBEVIEW_CHECK_CONTEXT`, plus the ambient env
  (`KUBECONFIG`, `PATH`) so legs may kubectl/curl/jq.
* **Leg exit codes** — `exit 0` = PASS · `exit 2` = SKIP (cannot run on
  this host/cluster; not a failure) · `exit 1` (or any other non-zero) =
  FAIL — stdout/stderr is captured to a per-leg log and dumped under the
  leg's table cell for triage.
* **Leg runtime bound** — `KUBEVIEW_CHECK_LEG_TIMEOUT` seconds (default
  300; `0` disables). On expiry the leg's whole process tree is SIGTERMed
  then SIGKILLed and the leg reports FAIL (timed out) — a hung leg cannot
  hang the run. The `.mjs` legs additionally self-bound their WS waits
  ~10s under this value via `KUBEVIEW_PROBE_WS_WAIT_MS`.

### `--with-fixture` (REQ-603.1/.2; D4 opt-in mutation surface)

With `--with-fixture`, the harness sources `scripts/probes/fixture.sh`
(absent → usage error, exit 2) and calls `fixture_apply` after the server
is healthy and before any leg runs; `fixture_teardown` is called from the
EXIT `trap` — it fires on success, failure, and interrupt, and a teardown
FAIL fails an otherwise-clean run. `fixture_apply` runs
`kubectl apply -f scripts/probes/fixture.yaml` — namespace
`kubeview-e2e`, a 1-replica `kubeview-e2e-nginx` Deployment, and a
Service, every object labeled `kubeview.dev/e2e=true` so the entire
mutation surface is auditable — then waits for the Deployment to become
Available (`KUBEVIEW_FIXTURE_READY_TIMEOUT`, default 60s). Teardown
deletes the namespace (`KUBEVIEW_FIXTURE_DELETE_TIMEOUT`, default 60s)
and reports PASS only after a `get` verifies it absent. Only under
`--with-fixture` do `fixture-*` legs execute; a default run is
zero-mutation (enforced by `scripts/probes/verb-inventory.sh`, below).

### Artifacts

Each run works in `$(mktemp -d "${TMPDIR:-/tmp}/kubeview-real-cluster.XXXXXX")`:
per-leg logs at `<work>/legs/<leg>.log`, jar output at
`<work>/server.log`. The dir is removed on exit unless
`KUBEVIEW_CHECK_KEEP=true`, in which case its path is printed to stderr.

## Probe legs — `scripts/probes/`

Default-pass legs run in sorted filename order, so
`contexts-connect.sh` always connects the context's session before the
session-dependent legs need it. `fixture-*` legs run only under
`--with-fixture`.

| Leg | REQ | Seam under test |
|---|---|---|
| `scripts/probes/contexts-connect.sh` | 602.1 | `GET /api/contexts` non-empty + `POST /api/clusters/{ctx}/connect` → CONNECTED. The single non-GET request in the default suite |
| `scripts/probes/overview-health.sh` | 602.4 | `GET …/namespaces/overview?namespaces=$KUBEVIEW_PROBE_NAMESPACE` (default `default`) + `GET /api/health` → UP. GETs only |
| `scripts/probes/table-dtos.sh` | 602.2 | `GET …/kinds/{kind}/table` for pods/services/deployments + one discovered CRD kind (SKIP when the cluster has none — never FAIL for "none"). GETs only |
| `scripts/probes/verb-inventory.sh` | 602.5 | Static zero-mutation audit of the probe dir — no cluster/server traffic at all (section below) |
| `scripts/probes/watch-schema.mjs` | 602.3 | `/ws` subscribe ack + first `resource-delta` frame schema (kind via `KUBEVIEW_PROBE_WS_KIND`, default `pods`). Client→server: subscribe/unsubscribe only |
| `scripts/probes/fixture-port-forward.sh` | 603.6 | POST opens a real Fabric8 LocalPortForward to the fixture Service, real HTTP bytes flow, DELETE closes it; leak contract: a left-open tunnel is itself a FAIL |
| `scripts/probes/fixture-watch-delta.mjs` | 603.3 | `kubectl scale` on the fixture Deployment → assert a real `resource-delta` `add` frame for the new pod |
| `scripts/probes/fixture-log-tail.mjs` | 603.4 | `logs` channel subscription on a fixture pod → real `log` frames with non-empty `payload.line` |
| `scripts/probes/fixture-exec-roundtrip.mjs` | 603.5 | `exec` channel on a fixture pod → `echo kubeview-probe` round-trips through the WS↔apiserver stream; exit-code frame asserted |
| `scripts/probes/fixture.sh` | 603.2 | Sourced library (`fixture_apply` / `fixture_teardown`) — never run as a leg |
| `scripts/probes/fixture.yaml` | 603.1 | The fixture manifest: `kubeview-e2e` namespace + Deployment + Service, all `kubeview.dev/e2e=true` |

### verb-inventory.sh — the zero-mutation guard

`scripts/probes/verb-inventory.sh` statically scans every `*.sh`/`*.mjs`
file under the probe dir (executable or not — a non-executable sibling
can still be sourced or `node`-run), minus itself, `fixture.sh`, and the
`fixture-*` legs (the opt-in mutation surface, exempt per REQ-602.5). It
runs as a default-pass leg, so the "default pass mutates nothing" claim
is machine-checked every run rather than asserted. Allowed surface:
GET requests, the single sanctioned connect POST on
`/api/clusters/{ctx}/connect`, read-only kubectl, the ConOps §4
`kubectl exec … -- true` no-op, and WebSocket `subscribe`/`unsubscribe`
payloads. Its documented **known limits** (runtime-assembled verbs,
cross-file function resolution, reflective dispatch, `env -S`/bwrap-style
wrappers, etc.) are listed in the "Known limits" block of the script's
own header — all fail toward FAIL where feasible.

## scripts/e2e-check.sh + Playwright

```sh
scripts/e2e-check.sh      # no arguments
```

Same jar lifecycle and skip-gate as `real-cluster-check.sh`
(context unreachable → suite SKIP, jar never launched, exit 0), then runs
`npm run test:e2e` inside `ui/` — the suite itself is plain
`playwright test`. The resolved origin is exported as
`KUBEVIEW_E2E_BASE_URL`; `ui/playwright.config.ts` resolves baseURL as
`KUBEVIEW_E2E_BASE_URL` ?? `PLAYWRIGHT_BASE_URL` ?? `http://127.0.0.1:8080`
(the last fallback exists only so `--list`/ad-hoc runs don't crash; use
`PLAYWRIGHT_BASE_URL` to point specs at any already-running server).
Specs also read `KUBEVIEW_CHECK_CONTEXT` for the context name.

Exit codes: `0` suite passed (or skip-gate) · `1` suite failed or jar
lifecycle failed · `2` usage error.

One-time setup: `cd ui && npm install && npx playwright install chromium`
— bundled Chromium is the only browser project. Runner output always
lands under `ui/e2e-artifacts/` (`test-results/` +
`playwright-report/`); on suite failure it stays in place for triage.
The wrapper's own work dir is
`$(mktemp -d "${TMPDIR:-/tmp}/kubeview-e2e.XXXXXX")`, removed unless
`KUBEVIEW_CHECK_KEEP=true`.

## Environment variables

Every `KUBEVIEW_*`/`PLAYWRIGHT_*` name the shipped sources read
(`scripts/check-docs.sh` keeps this table honest):

### Harness wrappers + shared lib

| Var | Read by | Default | Meaning |
|---|---|---|---|
| `KUBEVIEW_CHECK_CONTEXT` | both wrappers, `fixture.sh`, all legs, e2e specs | `docker-desktop` | kubeconfig context under test |
| `KUBEVIEW_CHECK_JAR` | both wrappers via `scripts/lib/harness-lib.sh` | newest `server/build/libs/*.jar`, else `gradlew bootJar` | explicit jar path (not-found → exit 2) |
| `KUBEVIEW_CHECK_HEALTH_TIMEOUT` | both wrappers | 60 | seconds to wait for health 200 |
| `KUBEVIEW_CHECK_EXIT_TIMEOUT` | both wrappers | 30 | seconds to wait for exit after SIGTERM |
| `KUBEVIEW_CHECK_CONTEXT_TIMEOUT` | both wrappers | 5 | seconds for the kubectl `/readyz` preflight |
| `KUBEVIEW_CHECK_LEG_TIMEOUT` | `real-cluster-check.sh`; self-clamp in `*.mjs` legs | 300 (`0` disables) | per-leg bound before the process tree is killed → FAIL |
| `KUBEVIEW_CHECK_KEEP` | both wrappers | `false` | keep the temp work dir + leg/jar logs |
| `KUBEVIEW_PROBE_DIR` | `real-cluster-check.sh`, `fixture.sh`, `verb-inventory.sh` | `scripts/probes` | probe-leg directory (stub-suite seam) |
| `KUBEVIEW_PROBE_ORIGIN` | exported by `real-cluster-check.sh`; read by every leg | resolved per run | base URL of the launched local-mode server; legs SKIP when unset |
| `KUBEVIEW_E2E_BASE_URL` | exported by `e2e-check.sh`; read by `ui/playwright.config.ts` | resolved per run | baseURL for the Playwright suite |
| `KUBEVIEW_E2E_UI_DIR` | `e2e-check.sh` | `ui/` | ui directory to run `npm run test:e2e` in (stub-suite seam) |
| `PLAYWRIGHT_BASE_URL` | `ui/playwright.config.ts` | unset | ad-hoc baseURL override for runs outside the wrapper |

### Leg-level knobs

| Var | Read by | Default | Meaning |
|---|---|---|---|
| `KUBEVIEW_PROBE_REQ_TIMEOUT` | `contexts-connect.sh`, `table-dtos.sh`, `fixture-port-forward.sh` (60); `overview-health.sh` (30) | per-leg | per-request curl bound, seconds |
| `KUBEVIEW_PROBE_NAMESPACE` | `overview-health.sh` | `default` | namespace for the overview query |
| `KUBEVIEW_PROBE_WS_WAIT_MS` | all `*.mjs` legs | 60000 | self-bound WS wait; clamped ~10s under `KUBEVIEW_CHECK_LEG_TIMEOUT` when set |
| `KUBEVIEW_PROBE_WS_KIND` | `watch-schema.mjs` | `pods` | kind to subscribe for the delta cell |
| `KUBEVIEW_FIXTURE_READY_TIMEOUT` | `fixture.sh` | 60 | seconds for the fixture Deployment's Available condition |
| `KUBEVIEW_FIXTURE_DELETE_TIMEOUT` | `fixture.sh` | 60 | seconds for namespace `delete --wait` |
| `KUBEVIEW_PF_HTTP_WAIT` | `fixture-port-forward.sh` | 20 | seconds the HTTP cell retries while the tunnel's upstream dial lands |
| `KUBEVIEW_PF_HTTP_PORT` | `fixture-port-forward.sh` | unset | counterfactual-failure seam: curl this port instead of the descriptor's localPort — a port the tunnel never opened must produce FAIL + raw dump |

### Release + smoke scripts

| Var | Read by | Default | Meaning |
|---|---|---|---|
| `KUBEVIEW_RELEASE_TYPE` | `release-build.sh`, `release-matrix.sh` | `dmg` (macOS) / `deb` (Linux) / `exe` (Windows) | jpackage type (`dmg\|pkg\|exe\|msi\|deb\|rpm\|app-image`) |
| `KUBEVIEW_TYPE_<TARGET>` | `release-matrix.sh` | per-OS default | per-target type override, e.g. `KUBEVIEW_TYPE_MACOS_ARM64=pkg` |
| `KUBEVIEW_MAIN_CLASS` | `release-build.sh` | `com.kubeview.launcher.DesktopLauncher` | packaged entry point |
| `KUBEVIEW_APP_VERSION` | `release-build.sh` | project version minus `-SUFFIX` | jpackage `--app-version` (numeric coercion for macOS/Windows) |
| `KUBEVIEW_SKIP_UI` | `release-build.sh`, `release-matrix.sh` | `false` | skip the npm UI build |
| `KUBEVIEW_SKIP_TESTS` | `release-build.sh` | `false` | skip unit tests during release package |
| `KUBEVIEW_SKIP_SMOKE` | `release-matrix.sh` | `false` | build only, no per-artifact smoke run |
| `KUBEVIEW_SMOKE_HEALTH_TIMEOUT` | `smoke-check.sh` | 60 | seconds to wait for health 200 |
| `KUBEVIEW_SMOKE_ADVERT_TIMEOUT` | `smoke-check.sh` | 15 | seconds to wait for the advertised URL |
| `KUBEVIEW_SMOKE_EXIT_TIMEOUT` | `smoke-check.sh` | 30 | seconds to wait for exit after SIGTERM |
| `KUBEVIEW_SMOKE_KEEP` | `smoke-check.sh` | `false` | keep the temp install dir |

### Ambient env

| Var | Effect |
|---|---|
| `KUBECONFIG` | kubeconfig the contexts come from; `KUBECONFIG=/dev/null` forces the skip-gate |
| `TMPDIR` | root for all `mktemp` work dirs (harness + test scratch) |
| `PATH` | legs call `kubectl`, `curl`, `jq`, `node` |
|  `GRADLEW` | gradle executable for the jar build fallback + release scripts (default `./gradlew`) |
| `JAVA_HOME` | JDK with `jpackage`/`jlink` for `release-build.sh` (prefers `~/.sdkman/.../21.0.2-tem`, else sdkman `current`) |
| `PORT` | set on the launched jar's env — the resolved loopback port |
| `SPRING_PROFILES_ACTIVE` | stripped (`env -u`) when launching the jar so local mode always wins |

## Release + smoke scripts

```sh
scripts/release-build.sh [jpackage-type]   # dmg|pkg|exe|msi|deb|rpm|app-image
scripts/release-matrix.sh                  # build + smoke every reachable target
scripts/smoke-check.sh <artifact>          # install/launch/health/SIGTERM one artifact
```

`release-matrix.sh` prints a per-target `built`/`skipped`/`degraded`/`failed`
table — off-OS targets skip, never fail; an artifact `smoke-check.sh`
cannot exercise headlessly (Windows `.exe`/`.msi`, exit 2) records `built`
with an `(smoke unsupported: …)` note. Logs land in
`server/build/release-logs/<target>.log` (+ `-smoke.log`).

## Hermetic test suites — `scripts/tests/`

| Suite | Covers |
|---|---|
| `scripts/tests/real-cluster-check.test.sh` | the REQ-601 harness + `harness-lib.sh`: skip-gate order, 0/2/1 cells, leg timeout kill, fixture gating/teardown FAIL, SIGINT mid-leg, no-leak |
| `scripts/tests/fixture.test.sh` | `fixture.sh` + `fixture.yaml` semantics against a stubbed kubectl |
| `scripts/tests/verb-inventory.test.sh` | the REQ-602.5 scanner: violation corpus + clean corpus |
| `scripts/tests/e2e-check.test.sh` | the REQ-604.2 wrapper: skip-gate, jar lifecycle, suite rc propagation |

All hermetic — stub `kubectl`/`java`/`npm` on `PATH`, scratch dirs under
`TMPDIR`, no cluster/jar/network. Bash 3.2-safe.

## Concurrency caveat

Concurrent runs of `real-cluster-check.sh` itself are safe — `mktemp`
gives each run a unique work dir and the leg-kill scan is per-pid
(`pgrep -P`). The **test suites** are not fully isolation-proof across
worktrees sharing one `TMPDIR` or one process table:

* `scripts/tests/real-cluster-check.test.sh` asserts no
  `kubeview-real-cluster.*` dirs in `${TMPDIR:-/tmp}` newer than its
  marker — a *foreign* harness run in another worktree creates exactly
  those dirs in the shared `TMPDIR` → false positive.
  `scripts/tests/e2e-check.test.sh` scans `kubeview-e2e.*` the same way.
* The same suite's no-orphan probe is `pgrep -f "…|sleep 45"` — a process
  table scan, not a filesystem one: another worktree running the same
  test's timed-out leg leaves a real `sleep 45` → false positive.
  `TMPDIR` isolation does **not** help this one.

Isolation recipe for the filesystem scans:

```sh
TMPDIR=$(mktemp -d) bash scripts/tests/real-cluster-check.test.sh
TMPDIR=$(mktemp -d) bash scripts/tests/e2e-check.test.sh
```

Concurrent runs of the *same* suite on one host still need tolerance for
the process-global `pgrep` probes — or serialize them.

## Findings convention (D5)

A harness FAIL is a finding, not a patch request: failures become `FIX-`
task files on the `docs/tasks/` board with the leg's captured output
attached, worked by the pipeline like any other defect. The harness
itself never patches production code — it only ever reports.

## scripts/check-docs.sh — this document's guard

```sh
bash scripts/check-docs.sh    # exit 0 honest · 1 gap · 2 usage
```

The doc-vs-source cross-check behind the REQ-605 phase gate. It extracts
every `KUBEVIEW_*`/`PLAYWRIGHT_*` env var read in the shipped sources
(both directions — undocumented reads AND stale doc names flag), every
shipped file under `scripts/` plus `ui/playwright.config.ts` and
`ui/e2e/*.ts`, every `--flag` on a top-level usage/synopsis line, the
required contract tokens (skip-gate, leg `exit 0`/`exit 2`/`exit 1`,
`--with-fixture`, `fixture_apply`/`fixture_teardown` + `trap`,
`kubeview-e2e`, `kubeview.dev/e2e`, `FIX-` findings, the
`npx playwright install chromium` one-time setup, the `TMPDIR`/`mktemp`
concurrency note), and verifies every `scripts/…` path this file
references still exists. Standalone — no cluster, no jar.

