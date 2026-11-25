# REQ-010: Build + Embed Integration — Decomposition

**Parent:** Gradle runs npm ci/build (behind `-Pclusterpilot.skip.ui`), copies
`ui/dist` into the jar, and gates on UI tests.

**Parent File:** `../2026-11-22-clusterpilot-ui-requirements.md`

---

### REQ-010.1: Gradle npm tasks
- **Shall:** Gradle tasks shall run `npm ci` then `npm run build` in
  `ui/`, skippable via `-Pclusterpilot.skip.ui` (default true).
- **Rationale:** Constraints §4 — UI embeds via Gradle.
- **Parent:** REQ-010
- **Verification:** Automated test — task run with `skip.ui=false`
  produces `ui/dist`; with `skip.ui=true` npm does not execute.
- **Status:** Implementable

### REQ-010.2: processResources copies Vite dist
- **Shall:** `processResources` shall copy `ui/dist` (Vite layout —
  `dist/index.html` + `dist/assets/…`) into `static/`, replacing the old
  `dist/browser` path.
- **Rationale:** Design §5 — Vite emits `dist`, not `dist/browser`.
- **Parent:** REQ-010
- **Verification:** Automated test — `bootJar` listing shows
  `BOOT-INF/classes/static/index.html` and `static/assets/<hash>.js`.
- **Status:** Implementable

### REQ-010.3: UI tests gate the build
- **Shall:** The Gradle build shall run `npm run test` (vitest run mode)
  as part of `check` when UI build is enabled.
- **Rationale:** Quality §6 — Vitest on every surface; §6 CI parity.
- **Parent:** REQ-010
- **Verification:** Automated test — a failing vitest spec fails
  `./gradlew build` when UI is enabled.
- **Status:** Implementable

### REQ-010.4: Static asset + SPA tests still pass
- **Shall:** `StaticAssetsIT`/`SpaFallbackIT` shall pass against the new
  Vite bundle (hashed assets, `index.html`, SPA fallback behavior).
- **Rationale:** Constraints — embedding contract unchanged.
- **Parent:** REQ-010
- **Verification:** Automated test — `integrationTest` runs both suites
  green against the jar containing `ui/dist`.
- **Status:** Implementable
