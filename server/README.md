# ClusterPilot Server

Spring Boot backend producing `clusterpilot.jar` with the React UI embedded as
static assets (`../ui/dist` → `build/resources/main/static`).

## Build & test

- `./gradlew :server:verify` — full build: copies `ui/dist` into the jar,
  then runs unit tests (`*Test`) plus integration tests (`*IT`).
- `./gradlew :server:bootJar` — produces `server/build/libs/clusterpilot.jar`.
- `-Pclusterpilot.skip.ui=true` (default) — skips the **npm cycle only** (fast
  server-only test loops). A pre-built `ui/dist` is still copied into
  `build/resources/main/static`, so asset-dependent tests (`StaticAssetsIT`,
  `SpaFallbackIT`) keep working as long as `ui/dist` exists. On a fresh
  checkout with no `ui/dist`, those tests fail — run `npm run build` in
  `ui/` first.
- `-Pclusterpilot.skip.ui=false` — additionally runs `npm ci` + `npm run build`
  in `../ui` as part of the jar build.
