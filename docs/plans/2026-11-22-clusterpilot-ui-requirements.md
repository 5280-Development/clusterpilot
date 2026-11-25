# ClusterPilot UI Requirements

**ConOps Source:** `docs/plans/2026-11-22-clusterpilot-ui-conops.md`

**Goal:** A fresh Aptakube-modeled React UI for clusterpilot-server, with the
committed OpenAPI 3.1 spec as the end-to-end type contract.

**Stakeholders:** Local operator (loopback jar, filesystem kubeconfigs);
hosted user (OIDC/JWT, owner-scoped); maintainers (spec drift = type errors).

**Constraints:** Vite + React + TS strict + Tailwind + shadcn/ui;
openapi-typescript + openapi-fetch + TanStack Query/Table; committed
`ui/openapi.json` via Gradle export; hand-written typed `/ws` client; no
server changes; `ui/dist` embeds into `clusterpilot.jar`.

**Decomposition Tree:** `docs/plans/2026-11-22-clusterpilot-ui/`

---

## System Requirements

### REQ-001: Application Scaffold
- **Shall:** The system shall provide a Vite + React + TypeScript-strict
  application under `ui/` with Tailwind CSS, shadcn/ui components, Vitest +
  Testing Library, and a lint/format baseline — producing `ui/dist`.
- **Rationale:** Traces to Constraints (§4) and Design Decisions (§5.1).
  Fresh codebase; every later slice builds on this toolchain.
- **Parent:** System-level
- **Verification:** Automated test — `npm run build` emits `ui/dist/` with
  `index.html` + hashed assets; `npm run test` runs a smoke spec;
  `tsc --noEmit --strict` reports zero errors.
- **Status:** Decomposed → `REQ-001/requirements.md`

### REQ-002: OpenAPI Spec Pipeline
- **Shall:** The system shall export the server's `/v3/api-docs` to a
  committed `ui/openapi.json` via a Gradle task, and generate typed
  path/schema definitions + an `openapi-fetch` client from it at UI build
  time.
- **Rationale:** Traces to Constraints §4 and Design §5.2. Spec-as-contract;
  drift produces compile errors, not runtime surprises.
- **Parent:** System-level
- **Verification:** Automated test — export task writes `ui/openapi.json`
  containing `"openapi": "3.1`; generated `paths.d.ts` type-checks; a spec
  asserts the fetch client calls the base URL prefix `/api` for every
  documented path.
- **Status:** Decomposed → `REQ-002/requirements.md`

### REQ-003: Aptakube Shell (Topbar + Sidebar + Tabs)
- **Shall:** The system shall render a top bar with context picker,
  namespace selector, and global filter; a sidebar with kind typeahead,
  favorites/recents, and dense grouped kinds; and browser-style tabs
  (open/pin/close/overflow) with per-tab scope.
- **Rationale:** Traces to Design §5.4 and Scenarios (browse). The Aptakube
  skeleton every other surface hangs off.
- **Parent:** System-level
- **Verification:** Automated test — component specs exercise context
  switching, namespace scoping, sidebar filter narrowing, tab open/pin/
  close with scope retention.
- **Status:** Decomposed → `REQ-003/requirements.md`

### REQ-004: Kind List Views
- **Shall:** The system shall render a dense, sortable, per-list-filterable
  table for every registered kind (from `/kinds` + table metadata),
  namespace-scoped, refreshed by watch deltas.
- **Rationale:** Traces to Scenarios (browse) and Design §5.4. The list is
  the primary working surface.
- **Parent:** System-level
- **Verification:** Automated test — for a table metadata fixture, rows
  render per columns, sorting/filtering narrow rows, and a simulated watch
  delta updates the list without full reload.
- **Status:** Decomposed → `REQ-004/requirements.md`

### REQ-005: Detail Views + YAML Side Pane
- **Shall:** The system shall render a single-scroll detail view (sticky
  header + action bar; sections: metadata, spec, status, conditions,
  events) with YAML available as a toggled side pane backed by a code
  editor.
- **Rationale:** Traces to Scenarios (inspect) and Design §5.4.
- **Parent:** System-level
- **Verification:** Automated test — detail spec renders sections from a
  fixture; YAML pane toggles and displays the document; edit+save round-
  trips through the YAML endpoint.
- **Status:** Decomposed → `REQ-005/requirements.md`

### REQ-006: Action Dialogs (Verb Surface)
- **Shall:** The system shall expose every mutation verb via row/detail
  context menus and parameter dialogs — scale, restart, delete, cordon/
  uncordon/drain/taints, rollout (pause/resume/undo/status/history),
  labels/annotations editors, set-image, autoscale, expose, certificate
  approve/deny, can-i — honoring mutation-policy states.
- **Rationale:** Traces to Scenarios (act) and Constraints (status-code-
  driven affordances). API-first parity must be reachable from the UI.
- **Parent:** System-level
- **Verification:** Automated test — dialog specs per verb assert the
  correct endpoint + payload; a read-only/locked connection renders verbs
  disabled.
- **Status:** Decomposed → `REQ-006/requirements.md`

### REQ-007: WebSocket Surfaces
- **Shall:** The system shall provide a typed `/ws` client and the
  surfaces on it: watch deltas driving list/detail invalidation, log
  streaming with follow/pause, and exec/attach terminal sessions.
- **Rationale:** Traces to Scenarios (stream) and Constraints §4 (`/ws`
  not spec-expressible → hand-written client mirroring its contract).
- **Parent:** System-level
- **Verification:** Automated test — contract tests replay recorded frames
  for watch/log/exec channels; UI specs assert delta→cache invalidation
  and terminal input/output wiring.
- **Status:** Decomposed → `REQ-007/requirements.md`

### REQ-008: Helm, Port-Forward, Metrics Surfaces
- **Shall:** The system shall render Helm release list/detail with
  install/upgrade/rollback/uninstall dialogs and async op polling; port-
  forward management with saved-forward definitions; and pod/node metrics
  views.
- **Rationale:** Traces to Scenarios (operate).
- **Parent:** System-level
- **Verification:** Automated test — release list renders, an op submit
  polls the ops endpoint to completion, forward create/stop calls the
  documented endpoints, metrics views render time-series fixtures.
- **Status:** Decomposed → `REQ-008/requirements.md`

### REQ-009: Hosted-Mode Surface
- **Shall:** The system shall resolve local-vs-hosted mode (capabilities
  + `/api/me`), render the OIDC login flow in hosted mode, and scope UI
  affordances to owner-visible contexts and capabilities (including
  hosted `cp`).
- **Rationale:** Traces to Stakeholders (hosted user) and Design §5.5.
- **Parent:** System-level
- **Verification:** Automated test — mode-resolution spec per capability
  payload; hosted mode renders login affordance + owner-scoped lists;
  hidden features (e.g. local-only) don't render.
- **Status:** Decomposed → `REQ-009/requirements.md`

### REQ-010: Build + Embed Integration
- **Shall:** The Gradle build shall run `npm ci` + `npm run build` when
  `-Pclusterpilot.skip.ui=false`, copy `ui/dist` (Vite layout) into the jar's
  static assets, and gate the build on UI unit tests.
- **Rationale:** Traces to Constraints §4 (embedding) and §6 (build parity).
- **Parent:** System-level
- **Verification:** Automated test — `bootJar` contains
  `BOOT-INF/classes/static/index.html` and hashed assets; StaticAssetsIT
  passes against the Vite layout.
- **Status:** Decomposed → `REQ-010/requirements.md`

---

## Traceability Matrix

| REQ-ID | ConOps Section | Parent | Status | File |
|--------|---------------|--------|--------|------|
| REQ-001 | Constraints/Design 5.1 | System | Decomposed | (this file) |
| REQ-001.1 | Constraints §4 | REQ-001 | Implementable | REQ-001/requirements.md |
| REQ-001.2 | Design §5.1 | REQ-001 | Implementable | REQ-001/requirements.md |
| REQ-001.3 | Quality §6 | REQ-001 | Implementable | REQ-001/requirements.md |
| REQ-001.4 | Design §5.1 | REQ-001 | Implementable | REQ-001/requirements.md |
| REQ-001.5 | Constraints §4 | REQ-001 | Implementable | REQ-001/requirements.md |
| REQ-002 | Constraints/Design 5.2 | System | Decomposed | (this file) |
| REQ-002.1 | Design §5.2 | REQ-002 | Implementable | REQ-002/requirements.md |
| REQ-002.2 | Constraints §4 | REQ-002 | Implementable | REQ-002/requirements.md |
| REQ-002.3 | Constraints §4 | REQ-002 | Implementable | REQ-002/requirements.md |
| REQ-002.4 | Design §5.2 | REQ-002 | Implementable | REQ-002/requirements.md |
| REQ-003 | Design 5.4 | System | Decomposed | (this file) |
| REQ-003.1 | Scenarios: connect | REQ-003 | Implementable | REQ-003/requirements.md |
| REQ-003.2 | Scenarios: browse | REQ-003 | Implementable | REQ-003/requirements.md |
| REQ-003.3 | Design §5.4 | REQ-003 | Implementable | REQ-003/requirements.md |
| REQ-003.4 | Design §5.4 | REQ-003 | Implementable | REQ-003/requirements.md |
| REQ-003.5 | Design §5.4 | REQ-003 | Implementable | REQ-003/requirements.md |
| REQ-003.6 | Design §5.4 | REQ-003 | Implementable | REQ-003/requirements.md |
| REQ-003.7 | Design §5.4 | REQ-003 | Implementable | REQ-003/requirements.md |
| REQ-003.8 | Design §5.4 | REQ-003 | Implementable | REQ-003/requirements.md |
| REQ-004 | Scenarios: browse | System | Decomposed | (this file) |
| REQ-004.1 | Scenarios: browse | REQ-004 | Implementable | REQ-004/requirements.md |
| REQ-004.2 | Design §5.2 | REQ-004 | Implementable | REQ-004/requirements.md |
| REQ-004.3 | Design §5.4 | REQ-004 | Implementable | REQ-004/requirements.md |
| REQ-004.4 | Design §5.4 | REQ-004 | Implementable | REQ-004/requirements.md |
| REQ-004.5 | Scenarios: browse | REQ-004 | Implementable | REQ-004/requirements.md |
| REQ-004.6 | Design §5.5 | REQ-004 | Implementable | REQ-004/requirements.md |
| REQ-004.7 | Design §5.4 | REQ-004 | Implementable | REQ-004/requirements.md |
| REQ-005 | Scenarios: inspect | System | Decomposed | (this file) |
| REQ-005.1 | Design §5.4 | REQ-005 | Implementable | REQ-005/requirements.md |
| REQ-005.2 | Design §5.4 | REQ-005 | Implementable | REQ-005/requirements.md |
| REQ-005.3 | Design §5.4 | REQ-005 | Implementable | REQ-005/requirements.md |
| REQ-005.4 | Scenarios: act | REQ-005 | Implementable | REQ-005/requirements.md |
| REQ-006 | Scenarios: act | System | Decomposed | (this file) |
| REQ-006.1 | Scenarios: act | REQ-006 | Implementable | REQ-006/requirements.md |
| REQ-006.2 | Scenarios: act | REQ-006 | Implementable | REQ-006/requirements.md |
| REQ-006.3 | Scenarios: act | REQ-006 | Implementable | REQ-006/requirements.md |
| REQ-006.4 | Scenarios: act | REQ-006 | Implementable | REQ-006/requirements.md |
| REQ-006.5 | Scenarios: act | REQ-006 | Implementable | REQ-006/requirements.md |
| REQ-006.6 | Scenarios: act | REQ-006 | Implementable | REQ-006/requirements.md |
| REQ-006.7 | Constraints §4 | REQ-006 | Implementable | REQ-006/requirements.md |
| REQ-007 | Scenarios: stream | System | Decomposed | (this file) |
| REQ-007.1 | Constraints §4 | REQ-007 | Implementable | REQ-007/requirements.md |
| REQ-007.2 | Scenarios: stream | REQ-007 | Implementable | REQ-007/requirements.md |
| REQ-007.3 | Scenarios: stream | REQ-007 | Implementable | REQ-007/requirements.md |
| REQ-007.4 | Scenarios: stream | REQ-007 | Implementable | REQ-007/requirements.md |
| REQ-007.5 | Scenarios: stream | REQ-007 | Implementable | REQ-007/requirements.md |
| REQ-008 | Scenarios: operate | System | Decomposed | (this file) |
| REQ-008.1 | Scenarios: operate | REQ-008 | Implementable | REQ-008/requirements.md |
| REQ-008.2 | Scenarios: operate | REQ-008 | Implementable | REQ-008/requirements.md |
| REQ-008.3 | Scenarios: operate | REQ-008 | Implementable | REQ-008/requirements.md |
| REQ-008.4 | Scenarios: operate | REQ-008 | Implementable | REQ-008/requirements.md |
| REQ-008.5 | Scenarios: operate+hosted | REQ-008 | Implementable | REQ-008/requirements.md |
| REQ-009 | Stakeholders | System | Decomposed | (this file) |
| REQ-009.1 | Design §5.5 | REQ-009 | Implementable | REQ-009/requirements.md |
| REQ-009.2 | Stakeholders | REQ-009 | Implementable | REQ-009/requirements.md |
| REQ-009.3 | Stakeholders | REQ-009 | Implementable | REQ-009/requirements.md |
| REQ-010 | Constraints/Quality | System | Decomposed | (this file) |
| REQ-010.1 | Constraints §4 | REQ-010 | Implementable | REQ-010/requirements.md |
| REQ-010.2 | Design §5 | REQ-010 | Implementable | REQ-010/requirements.md |
| REQ-010.3 | Quality §6 | REQ-010 | Implementable | REQ-010/requirements.md |
| REQ-010.4 | Constraints §4 | REQ-010 | Implementable | REQ-010/requirements.md |

---

## Phase Gate

| REQ-ID | Gate | Verify | Pass | Fail |
|--------|------|--------|------|------|
| REQ-001.1 | App builds | `npm run build` | exits 0, emits dist/index.html + hashed assets | non-zero exit or missing dist |
| REQ-001.2 | shadcn wired | smoke spec renders Button+Dialog | components in DOM | render failure |
| REQ-001.3 | Test harness | `npm run test` | ≥1 spec passes | runner error or 0 specs |
| REQ-001.4 | Lint/format | `npm run lint` + format check | lint exit 0; misformatted file fails format check | lint errors or check passes on bad file |
| REQ-001.5 | Script contract | package.json scripts | all defined; `typecheck` exits 0 | missing script or typecheck errors |
| REQ-002.1 | Spec export | run export task | openapi.json written, `openapi`=3.1.x, paths non-empty | task fails or invalid doc |
| REQ-002.2 | Spec committed | `npm test` spec | paths ≥60, every op has responses | fewer paths or missing responses |
| REQ-002.3 | Typegen | `npm run gen:api` | schema.d.ts exports `paths`, compiles | missing file or type errors |
| REQ-002.4 | API client | mock fetch + typed call | issues `GET /api/…`; error shape on 4xx | wrong URL or untyped error |
| REQ-003.1 | Context picker | select context in spec | activate POST issued + selection rendered | no call or stale selection |
| REQ-003.2 | Namespace selector | select `default` | list calls carry `namespace=default`; `All` omits | param missing or wrong |
| REQ-003.3 | Global filter | type+submit | sidebar narrows; routes to search | no narrowing/routing |
| REQ-003.4 | Sidebar typeahead | type `po` | only matching kinds shown | unrelated kinds visible |
| REQ-003.5 | Favorites/recents | star + open kinds | persists across remount; recents newest-first | no persistence or wrong order |
| REQ-003.6 | Grouped taxonomy | render fixture kinds | groups + collapse persist | flat list or no groups |
| REQ-003.7 | Tab model | open/pin/close in store spec | dedup by kind+ns; pin survives close-others; per-tab ns | wrong dedup/pin/scope |
| REQ-003.8 | Tab routing | switch tabs | route + pane update; deep-link loads tab | stale route or pane |
| REQ-004.1 | Metadata columns | fixture table meta | N headers + extracted cell values | hardcoded or missing columns |
| REQ-004.2 | List fetching | mocked endpoint | rows cached under scope key; refetch reuses | wrong key or uncached |
| REQ-004.3 | Sortable table | click header | rows reorder asc→desc; compact density | no sort or wrong density |
| REQ-004.4 | Per-list filter | type query | rows narrow; zero-match state | rows unchanged |
| REQ-004.5 | Namespace scope | ns=default | namespaced calls get param; cluster-scoped don't | param missing/wrong |
| REQ-004.6 | Watch refresh | dispatch MODIFIED delta | row patched; no refetch | refetch or stale row |
| REQ-004.7 | Search results | submit filter + select result | grouped matches render; select navigates | no results or no nav |
| REQ-005.1 | Detail header | open fixture pod | header + action bar render | missing fields/actions |
| REQ-005.2 | Detail sections | fixture render | conditions+events shown; empty collapsed | missing sections |
| REQ-005.3 | YAML pane | toggle | pane opens w/ YAML; closes; state kept | pane missing or lost state |
| REQ-005.4 | YAML apply | edit+save | apply call with new doc; 4xx shows message | no call or silent failure |
| REQ-006.1 | Menu framework | open row menu | kind-appropriate items mount dialog | missing items/dialog |
| REQ-006.2 | Workload mutations | submit each dialog | documented method+path+body; validation blocks bad input | wrong call or accepts invalid |
| REQ-006.3 | Node ops | submit drain/taints | documented body incl. options | wrong endpoint/body |
| REQ-006.4 | Rollout | submit undo; open history | `toRevision` posted; history rows w/ per-row undo | wrong body or no undo wiring |
| REQ-006.5 | Metadata editors | remove a key | null-value patch emitted; seeds prefilled | patch missing nulls |
| REQ-006.6 | CSR + can-i | approve + can-i=false | POSTs issued; verb disabled w/ reason | wrong call or verb active |
| REQ-006.7 | Policy gating | read-only payload | all mutations disabled + reason shown | verb still enabled |
| REQ-007.1 | WS client | fake WS | subscribe frames sent; routing; reconnect | no frames/routing/reconnect |
| REQ-007.2 | Watch→cache | replay frames | deltas patch cache; ERROR→resubscribe | cache stale or no resub |
| REQ-007.3 | Log surface | replay frames | lines append; pause suspends; resub on switch | no lines or no pause |
| REQ-007.4 | Exec terminal | fake channel | output rendered; keystroke → stdin frame | no render or no stdin |
| REQ-007.5 | Debug session | submit debug spec | debug POST issued; terminal channel to debug container | wrong call or no channel |
| REQ-008.1 | Helm list/detail | fixture render | list + detail w/ revision/chart | missing data |
| REQ-008.2 | Helm ops | submit upgrade | op id polled to SUCCEEDED; list refreshed | no polling or refresh |
| REQ-008.3 | Port forwards | create/stop/CRUD | documented endpoints hit | wrong calls |
| REQ-008.4 | Metrics | fixtures + 404 | columns render; unavailable → empty state | crash or missing state |
| REQ-008.5 | File copy | download + upload + hosted | documented cp calls incl. hosted path | wrong endpoint or mode |
| REQ-009.1 | Mode resolution | boot w/ payloads | `hosted`/`local` + principal resolved | wrong mode |
| REQ-009.2 | Login surface | hosted+anonymous; 401 | sign-in rendered; 401→redirect | no affordance/redirect |
| REQ-009.3 | Scoping | fixture w/ foreign contexts | hidden; local-only features absent | leaked or rendered |
| REQ-010.1 | npm tasks | run task both flags | dist built when enabled; skipped when not | no dist or npm ran when skipped |
| REQ-010.2 | Static copy | inspect jar | static/index.html + hashed assets inside jar | assets missing |
| REQ-010.3 | UI tests gate | failing spec | build fails when UI enabled | build passes on failing tests |
| REQ-010.4 | SPA tests | `integrationTest` | StaticAssetsIT + SpaFallbackIT green | any failure |
