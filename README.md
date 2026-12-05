# ClusterPilot

[![ci](https://github.com/5280-Development/clusterpilot/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/5280-Development/clusterpilot/actions/workflows/ci.yml)
[![CodeQL](https://github.com/5280-Development/clusterpilot/actions/workflows/codeql.yml/badge.svg?branch=main)](https://github.com/5280-Development/clusterpilot/actions/workflows/codeql.yml)
[![release](https://img.shields.io/github/v/release/5280-Development/clusterpilot)](https://github.com/5280-Development/clusterpilot/releases)
[![license](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)
[![JDK](https://img.shields.io/badge/JDK-21-orange)](https://adoptium.net/temurin/releases/?version=21)
[![downloads](https://img.shields.io/github/downloads/5280-Development/clusterpilot/total)](https://github.com/5280-Development/clusterpilot/releases)

A Kubernetes client application: a Spring Boot server exposing a fully
OpenAPI-documented cluster API plus a React/Vite single-page UI embedded
in the same jar. Runs as a **local** desktop-style app (loopback, your
filesystem kubeconfig, no login) or as a **hosted** multi-user service
(OIDC auth, per-owner credential vault).

Java package: `io.github.fifty280.cluster.pilot`. The packaged artifact is
`clusterpilot.jar`.

## Repository layout

| Path | Contents |
|---|---|
| `server/` | Spring Boot backend (Gradle module `:server`) — REST + WebSocket API over the fabric8 kubernetes-client, informer-cache health/metrics, port-forward tunnels, exec/attach/cp channels, Helm ops, hosted-mode authz + vault |
| `ui/` | React 19 + Vite SPA — the app shell (sidebar tree, tab strip, ⌘K palette), resource tables/details/logs, health cards, kubeconfig + port-forward management |
| `ui/dist/` | **Committed** Vite bundle — copied into the jar's `classpath:/static` by `processResources`, so a nodeless Gradle build still embeds the UI |
| `ui/openapi.json` | Committed OpenAPI 3.1 export — generator input for the typed UI client (`src/api/schema.d.ts`) |
| `scripts/` | Verification + release harness (`check-docs.sh`, e2e/probe suites, release scripts) — see `scripts/README.md` |
| `packaging/` | jlink+jpackage installer build — see `packaging/README.md` |
| `docs/plans/` | ConOps + per-requirement design docs |

## Requirements

| Tool | Version | Needed for |
|---|---|---|
| JDK | **21** (Gradle toolchain) | server build, running the jar |
| Gradle | 9.8.2 | via `./gradlew` wrapper — no local install needed |
| Node + npm | 18+ (developed on 24) | UI build/tests — **not** needed for server-only work |
| bash 3.2+, `kubectl`, `curl`, `jq` | — | the `scripts/` check harness |
| A kubeconfig context | — | live features (`~/.kube/config` by default; unit/ITs use a mock cluster) |

## Build

```sh
# Fast path (default): server-only build. The committed ui/dist is
# embedded — npm is never invoked.
./gradlew :server:bootJar          # → server/build/libs/clusterpilot.jar

# Full build incl. the UI cycle (npm ci + vite build):
./gradlew :server:bootJar -Pclusterpilot.skip.ui=false
```

The `clusterpilot.skip.ui` property defaults to `true`: Gradle never
touches npm; it just copies the committed `ui/dist` into the jar. Set it
to `false` to rebuild the SPA as part of the build.

UI standalone build:

```sh
cd ui
npm ci
npm run build                  # tsc --noEmit + vite build → ui/dist
```

## Run

```sh
java -jar server/build/libs/clusterpilot.jar        # http://127.0.0.1:8080
java -jar ... --server.port=8081                  # second instance
```

**Local mode** (default profile): binds loopback only, no login, reads
`$KUBECONFIG` (colon-separated lists merge like kubectl, default
`~/.kube/config`). Connect to a context from the context picker; the UI
then proxies every read through per-session informer caches.

**Hosted mode**: `SPRING_PROFILES_ACTIVE=hosted` requires OIDC + vault +
datasource env vars (`CLUSTERPILOT_OIDC_*`, `CLUSTERPILOT_VAULT_*`,
`CLUSTERPILOT_DB_*`, `CLUSTERPILOT_ALLOWED_ORIGINS`) — all fail-closed
at boot. See `server/src/main/resources/application-hosted.yml`.

Useful config (`clusterpilot.*`, all env-overridable):

- `KUBECONFIG` — kubeconfig path(s)
- `PORT` — listener port (8080 default)
- `CLUSTERPILOT_PORTFORWARDS_PATH` — saved port-forward store
- `clusterpilot.prometheus.urls.<context>` — pin a Prometheus URL per context

## Test

```sh
./gradlew :server:test               # unit tests (*Test)
./gradlew :server:integrationTest    # integration tests (*IT, mock cluster)
./gradlew :server:verify             # both

cd ui
npm run test                         # vitest suite
npm run typecheck && npm run lint    # static gates
```

Live-cluster verification (optional — skips cleanly with no cluster):

```sh
scripts/real-cluster-check.sh        # probe suite vs your kubeconfig context
scripts/e2e-check.sh                 # Playwright browser suite
bash scripts/check-docs.sh           # harness doc-vs-source cross-check
```

## API contract

The OpenAPI spec is the contract between server and UI. After changing
controllers/DTOs:

```sh
./gradlew :server:exportOpenApiSpec  # boots the jar → ui/openapi.json
cd ui && npm run gen:api             # → src/api/schema.d.ts
```

Interactive docs at `/swagger-ui/index.html`, raw spec at `/v3/api-docs`.

## Conventions worth knowing

- **`ui/dist` is tracked** — always `npm run build` + commit dist after UI
  changes, or the packaged jar serves a stale SPA.
- **UI tests** (`npm run test`) must pass before committing UI work;
  the SPA-specific invariants (sticky `th` headers, every page owns a
  viewport-bounded `overflow-auto` scroller, unpinned tabs are reusable
  "preview" slots) are all test-covered.
- **localStorage keys** are `clusterpilot:*` (prefs, shell, tabs).
- `scripts/README.md` machine-checks every `CLUSTERPILOT_*` env var and
  script name — run `bash scripts/check-docs.sh` after touching the harness.

## Packaging

`packaging/README.md` documents `scripts/release-build.sh` — a
jlink-trimmed JRE + jar bundled into a per-platform installer (`.pkg`,
`.dmg`, `.msi`, `.deb` via jpackage).
