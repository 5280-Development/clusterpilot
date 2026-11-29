# Multi-Cluster Health Board Requirements

**ConOps Source:** `docs/plans/2026-11-28-health-board-conops.md`

**Goal:** Give the operator one view summarizing health across every connected cluster, instead of opening `/health` per context.

**Stakeholders:** The operator running multiple connected cluster sessions (local or hosted mode).

**Constraints:** Frontend fan-out only — no server changes; only `CONNECTED` contexts; read-only surface; reuse the existing connections endpoint and health endpoint.

**Decomposition Tree:** `docs/plans/2026-11-28-health-board/` (all requirements implementable at Level 0 — no decomposition needed)

---

## System Requirements

### REQ-001: Connected-Context Discovery
- **Shall:** The board page shall fetch `GET /api/clusters` and derive its card list from the connections whose `status` equals `"CONNECTED"`, preserving the endpoint's list order.
- **Rationale:** Traces to ConOps §3/§4 — connected contexts have warm informer caches, making per-context scans cheap; order follows the connections list.
- **Parent:** System-level
- **Verification:** Automated test — stub `/api/clusters` with a mix of CONNECTED / DISCONNECTED / RECONNECTING entries; render the page; assert only the CONNECTED contexts produce cards and in list order.
- **Status:** Implementable

### REQ-002: Per-Context Health Fan-Out
- **Shall:** For every connected context, the board shall issue `GET /api/clusters/{ctx}/health` and render a card containing that context's `kinds[]` card grid (kind name, total, healthy/unhealthy counts, event severity chips) via the shared renderer (REQ-004).
- **Rationale:** Traces to ConOps §3.1/§5 — full per-kind cards per cluster through the existing health contract.
- **Parent:** System-level
- **Verification:** Automated test — stub two connected contexts with distinct health payloads; assert both contexts' requests fire and each card shows its own kind counts (e.g. ctx-a `8 healthy` on pods, ctx-b different numbers).
- **Status:** Implementable

### REQ-003: Context Card Header
- **Shall:** Each context card shall display the context name and its connection status, and the card header shall link to `/health` for that context.
- **Rationale:** Traces to ConOps §3.1/§3.2 — identity plus drill-down into the per-context findings view.
- **Parent:** System-level
- **Verification:** Automated test — assert each card shows its context label and an element linking to `/health` (via the shell context switch + navigation path).
- **Status:** Implementable

### REQ-004: Shared Kind-Card Renderer
- **Shall:** The `kinds[]` card-grid markup shall be extracted into a shared component consumed by both `HealthPage` and the board page, so card rendering cannot drift between them.
- **Rationale:** Traces to ConOps §5/§6 — single renderer keeps board cards semantically identical to `/health` cards.
- **Parent:** System-level
- **Verification:** Automated test — existing `HealthPage` spec still passes against the extracted component (cards render counts + severity + `/k/{kind}` links), and the board spec renders the same structure.
- **Status:** Implementable

### REQ-005: Per-Card Failure Isolation
- **Shall:** A rejected health fetch for one context shall render an error state inside that context's card while the other contexts' cards render their data normally.
- **Rationale:** Traces to ConOps §3.3/§6 — `Promise.allSettled` semantics; one bad cluster must not blank the board.
- **Parent:** System-level
- **Verification:** Automated test — two connected contexts, one health fetch 500s; assert the failed card shows an error indicator and the other card still shows its kind counts.
- **Status:** Implementable

### REQ-006: Per-Card Loading State
- **Shall:** While a context's health fetch is pending, that context's card shall show a loading skeleton.
- **Rationale:** Traces to ConOps §5 — per-card skeletons during fan-out.
- **Parent:** System-level
- **Verification:** Automated test — deferred-resolution health stub; assert pending cards expose a loading indicator while resolved cards show data.
- **Status:** Implementable

### REQ-007: Empty State
- **Shall:** When no connection has `status == "CONNECTED"`, the board page shall render an empty-state message directing the user to connect a cluster — zero cards.
- **Rationale:** Traces to ConOps §3.4.
- **Parent:** System-level
- **Verification:** Automated test — stub `/api/clusters` with only DISCONNECTED entries (or empty); assert the empty-state message renders and no cards exist.
- **Status:** Implementable

### REQ-008: Navigation Surface
- **Shall:** The app shall mount the board page at route `/board` and list a `Board` entry in the sidebar Tools group.
- **Rationale:** Traces to ConOps §5 — sidebar Tools entry + route.
- **Parent:** System-level
- **Verification:** Automated test — assert the Tools list contains an entry navigating to `/board` and a route exists for that path rendering `BoardPage`.
- **Status:** Implementable

---

## Traceability Matrix

| REQ-ID | ConOps Section | Parent | Verification | Status | File |
|--------|---------------|--------|-------------|--------|------|
| REQ-001 | §3.1, §4 | System-level | Test: mixed-status clusters → only CONNECTED cards, in order | Implementable | (this file) |
| REQ-002 | §3.1, §5 | System-level | Test: two contexts → both health calls, per-card kind counts | Implementable | (this file) |
| REQ-003 | §3.1, §3.2 | System-level | Test: card shows name+status, header links `/health` | Implementable | (this file) |
| REQ-004 | §5, §6 | System-level | Test: HealthPage + board share the card renderer | Implementable | (this file) |
| REQ-005 | §3.3, §6 | System-level | Test: one 500 → error card, others fine | Implementable | (this file) |
| REQ-006 | §5 | System-level | Test: pending fetch → skeleton in that card | Implementable | (this file) |
| REQ-007 | §3.4 | System-level | Test: no CONNECTED → empty state, zero cards | Implementable | (this file) |
| REQ-008 | §5 | System-level | Test: Tools entry + `/board` route → BoardPage | Implementable | (this file) |

---

## Phase Gate

| REQ-ID | Gate | Verify | Pass | Fail |
|--------|------|--------|------|------|
| REQ-001 | Connected filter | Render with mixed statuses | Cards == CONNECTED contexts in list order | A DISCONNECTED/RECONNECTING context yields a card |
| REQ-002 | Fan-out + grid | 2 contexts, distinct payloads | Each context's health fetched once; each card shows its own counts | Missing call or counts crossed between cards |
| REQ-003 | Card header | Inspect card DOM | Context name + status + `/health` link present | Missing name, status, or link |
| REQ-004 | Shared renderer | HealthPage + board specs | Both render identical card structure from one component | Duplicated markup or divergent rendering |
| REQ-005 | Failure isolation | 1 of 2 fetches 500s | Failed card shows error; other card shows counts | Whole page errors or failed card shows stale/garbage |
| REQ-006 | Loading skeleton | Deferred fetch | Pending card exposes loading indicator | Pending card renders empty or fake data |
| REQ-007 | Empty state | Zero CONNECTED | Empty-state message, zero cards | Blank page or cards rendered |
| REQ-008 | Navigation | Sidebar + router | Tools entry → `/board` → `BoardPage` | Missing entry or 404 route |
