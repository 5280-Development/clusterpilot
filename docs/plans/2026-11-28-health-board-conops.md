# ConOps — Multi-Cluster Health Board

Date: 2026-11-28 · Status: Approved by user

## 1. Problem Statement

Health data is strictly per-context today: `/health` renders
`GET /api/clusters/{ctx}/health` for the single active context. An operator
with several connected clusters must switch contexts and open the page
repeatedly to spot problems.

## 2. Stakeholders / Users

The operator running multiple connected cluster sessions, in local mode
(loopback, filesystem kubeconfigs) or hosted mode (per-owner contexts).

## 3. Operational Scenarios

1. User opens `/board` → one card per **connected** context: context name,
   connection status, and the full per-kind health grid (the same
   `KindHealth` cards `/health` renders — totals, healthy/unhealthy counts,
   event severity chips).
2. Clicking a kind card links to `/k/{kind}`; clicking the context card
   header links to `/health` for that context's full findings view.
3. A context whose health call fails shows an inline error state inside its
   card — other cards still render.
4. With zero connected contexts the page shows an empty state pointing the
   user to connect a cluster.

## 4. Constraints & Assumptions

- Frontend fan-out: `/api/clusters/{ctx}/health` per connected context via
  `Promise.allSettled` — **no server changes**.
- Context list comes from the existing connections endpoint; only
  `CONNECTED` status is included (informer caches are warm, so per-context
  scans are cheap).
- Read-only surface — no mutation routes, no new authz surface.
- Card order follows the connections list order.

## 5. Design Decisions

- **Approach B (frontend fan-out)** chosen over a server aggregation
  endpoint: zero backend surface; the per-context endpoint is already the
  contract.
- New `ui/src/pages/BoardPage.tsx` mounted at `/board`; the kind-card grid
  markup/styles from `HealthPage` are extracted to a small shared renderer
  so the two pages cannot drift.
- Sidebar Tools group gains a `Board`/`اللوحة` entry; the command palette
  and routes table gain `/board`.
- Per-card loading skeleton while its context request is in flight;
  per-card error state on rejection.

## 6. Quality Attributes

- **Isolation:** a failed context call degrades only its own card.
- **Consistency:** shared renderer = same card semantics as `/health`.
- **Testability:** vitest covers multi-context render, failure state, and
  empty state.
- **Scope discipline:** no new API surface, no backend work, no caching
  layer — the health endpoint already answers this data.
