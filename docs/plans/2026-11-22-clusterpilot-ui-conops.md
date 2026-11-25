# ConOps — ClusterPilot UI (Aptakube model, OpenAPI-driven)

Date: 2026-11-22 | Status: approved (ask_user_question gate — all six sections validated)

## 1. Problem Statement

`clusterpilot-server` is a complete, fully-annotated Kubernetes client API —
64 paths / 69 operations documented under OpenAPI 3.1 at `/v3/api-docs` —
with no first-party UI. The only artifact on disk is a stale Angular bundle
(`ui/dist`) carried over from the old `ClusterPilot-v2` monorepo; it does not
cover the kubectl-parity API surface added since.

We are building a fresh UI that treats the OpenAPI specification as the
type contract, modeled on **Aptakube**: top context/namespace bar, filtered
grouped sidebar, dense tabbed workbench, single-scroll details, YAML as a
side pane, minimal chrome.

## 2. Stakeholders / Users

- **Local operator** — runs `java -jar clusterpilot.jar` (loopback), filesystem
  kubeconfigs, mutation protection levels, all features including `cp` and
  saved port-forwards.
- **Hosted user** — authenticates via OIDC (or bearer JWT), sees only
  owner-scoped contexts, mutation policy enforced server-side and surfaced
  in the UI (locked/denied affordances).
- **Maintainers** — the OpenAPI spec is the contract; UI types are
  regenerated from it, so server-side API changes surface as type errors.

## 3. Operational Scenarios

- **Browse** — connect through the top-bar context picker; sidebar shows
  grouped kinds with a typeahead filter; each kind opens a dense list tab
  (namespace-aware, sortable, per-list filter).
- **Inspect** — row click opens a detail view: sticky header + actions,
  single-scroll sections (metadata, spec, conditions, events), YAML side
  pane on demand.
- **Act** — context menus / dialogs for the full verb set: scale, restart,
  delete, cordon/drain/taints, rollout pause/resume/undo/status/history,
  labels/annotations editors, set-image, autoscale, expose, certificate
  approve/deny, can-i.
- **Stream** — WebSocket surfaces: log streaming, exec/attach terminal,
  debug sessions, watch deltas invalidating list caches.
- **Operate** — Helm releases (list/install/upgrade/rollback/uninstall +
  op polling), port-forward management + saved forwards, pod/node metrics,
  file copy (cp) download/upload.
- **Hosted** — OIDC login flow → same surface owner-scoped; `cp` works
  under hosted (owner-scoped sessions).

## 4. Constraints & Assumptions

- **Stack**: Vite + React + TypeScript + Tailwind CSS + shadcn/ui;
  TanStack Table for dense lists; TanStack Query for server state.
- **Client**: `openapi-typescript` (typed paths/schemas) + `openapi-fetch`;
  generated from a **committed `ui/openapi.json`** produced by a Gradle
  export task (boot server once, save `/v3/api-docs`).
- **WebSocket**: `/ws` hub (watches, logs, exec, attach) is not expressible
  in the spec → a small hand-written typed WS client mirrors its contract.
- **Contracts**: no server changes; every documented status code's payload
  drives UI error surfaces (`mutation_denied` 403 → locked affordance).
- **Embedding**: `ui/dist` output copies into the jar exactly as today —
  Vite emits `dist/` directly, so the Gradle copy path adjusts from
  `dist/browser` to `dist`.
- **Scope order** (shell-first): scaffold+spec pipeline → topbar/sidebar/
  tabs/lists → detail+YAML → action dialogs → WS surfaces → Helm/PF/
  metrics/hosted.

## 5. Design Decisions

1. **Fresh codebase** — no port of the old Angular app; `ClusterPilot-v2/ui`
   is reference material only.
2. **Spec-as-contract** — types regenerate from committed `openapi.json`;
   spec changes produce reviewable diffs and compile errors on drift.
3. **TanStack Query** as the server-state layer — watch deltas invalidate
   query caches (no bespoke cache mirroring).
4. **Aptakube layout** — top bar (context + namespace + global filter),
   sidebar (typeahead + favorites/recents + dense grouped kinds),
   browser-style tabs with per-tab scope, dense sortable tables,
   single-scroll detail with sticky header, YAML as a toggled side pane.
5. **Auth split** — `/api/me` (or capabilities endpoint) resolves
   local vs hosted mode; hosted renders the OIDC login flow and
   owner-scoped UI affordances.
6. **Slice delivery** — six slices land independently, each with its own
   requirements + verification; the jar ships whatever `ui/dist` contains
   per build (UI present from slice 1 onward).

## 6. Quality Attributes

- **Type safety** — spec-generated types end-to-end; `tsc --strict` clean.
- **Responsiveness** — dense renders stay sub-second on watch deltas;
  optimistic UI for mutations where the server echoes state.
- **Testability** — Vitest + Testing Library specs per component/service;
  WS client has contract tests against recorded frames.
- **Accessibility** — keyboard navigation through sidebar/tabs/lists,
  ARIA on menus/dialogs, contrast-safe dark theme.
- **Build parity** — `./gradlew :server:bootJar` embeds `ui/dist`;
  `uiNpmBuild` drives `npm ci`/`npm run build` when `clusterpilot.skip.ui=false`.
