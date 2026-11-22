# KubeView Server

Spring Boot backend producing `kubeview.jar` with the Angular UI embedded as
static assets (`../ui/dist/browser` → `target/classes/static`).

## Build & test

- `mvn -f server/pom.xml verify` — full build: `npm ci` + `npm run build` in
  `../ui`, copies the bundle into the jar, then runs unit + integration tests.
- `-Dkubeview.skip.ui=true` — skips the **npm cycle only** (fast server-only
  test loops). A pre-built `ui/dist` is still copied into
  `target/classes/static`, so asset-dependent tests (`StaticAssetsIT`,
  `SpaFallbackIT`) keep working as long as `ui/dist` exists. On a fresh
  checkout with no `ui/dist`, those tests fail — run one full build or
  `npm run build` in `ui/` first.
- `-Dkubeview.skip.ui.copy=true` — additionally skips the dist copy (for
  compile-only or decoder/service-focused runs).
