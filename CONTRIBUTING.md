# Contributing

## Prerequisites

- **JDK 21** — the Gradle toolchain resolves it; no Gradle install needed (use `./gradlew`)
- **Node 20+** — only when changing `ui/` source or regenerating `ui/dist`
- bash + kubectl + jq — only for the live-cluster check harness in `scripts/`

## Development loop

```bash
./gradlew :server:bootJar        # build (uses committed ui/dist — no npm needed)
java -jar server/build/libs/clusterpilot.jar   # serve on 127.0.0.1:8080
```

For UI work:

```bash
cd ui
npm ci
npm run dev        # Vite dev server with HMR
npm run test       # vitest
npm run typecheck  # tsc --noEmit
npm run lint       # eslint
npm run build      # writes ui/dist — commit it (see below)
```

## Conventions that will bite you

- **`ui/dist` is committed.** `processResources` copies it into the jar's
  `classpath:/static`, so `./gradlew :server:bootJar` embeds the UI without
  node. Every UI source change needs `npm run build` and the dist output
  committed alongside it — otherwise the jar serves stale UI.
- **Full UI build:** `./gradlew :server:bootJar -Pclusterpilot.skip.ui=false`
  runs `npm ci` + `vite build` as part of the build.
- **OpenAPI is the contract.** After changing server endpoints, regenerate:
  `./gradlew :server:exportOpenApiSpec` → `cd ui && npm run gen:api`, and
  commit both `ui/openapi.json` and `ui/src/api/schema.d.ts`.
- **Storage keys** are namespaced `clusterpilot:*` (localStorage prefs, tabs).
- **Async test assertions** must poll — use
  `TestClusterSupport.await(description, Duration, BooleanSupplier)` rather
  than one-shot asserts on informer caches, listener sockets, or tunnel
  state. Fixed sleeps and immediate post-close connects are proven flakes.

## Tests

```bash
./gradlew :server:test              # unit tests (*Test)
./gradlew :server:integrationTest   # ITs (*IT) against fabric8 mock servers
./gradlew :server:verify            # both — this is what CI runs
```

`integrationTest` forks JVMs (`maxParallelForks`) — tests must not bind
fixed ports or share filesystem state; mock servers and Spring contexts
already use ephemeral/`RANDOM_PORT` resources.

## Pull requests

- CI (`ci` workflow) must be green: `:server:verify` + UI test/typecheck/lint/build.
- Keep commits scoped; reference REQ/plan docs in `docs/plans/` when the
  change implements a tracked requirement.
- Don't commit secrets, kubeconfigs, or tokens — test fixtures use
  `%s-token`-style placeholders.
