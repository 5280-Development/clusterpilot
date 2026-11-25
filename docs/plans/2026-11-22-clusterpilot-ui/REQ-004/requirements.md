# REQ-004: Kind List Views — Decomposition

**Parent:** Dense, sortable, filterable tables for every registered kind,
namespace-scoped, watch-refreshed.

**Parent File:** `../2026-11-22-clusterpilot-ui-requirements.md`

---

### REQ-004.1: Table-metadata-driven columns
- **Shall:** List views shall build columns from GET
  `/kinds/{name}/table` metadata (header, jsonpath, priority), not
  per-kind hardcoding.
- **Rationale:** Scenarios — "generic list tab driven by table metadata."
- **Parent:** REQ-004
- **Verification:** Automated test — a fixture with 3 columns renders 3
  headers and per-row extracted cell values.
- **Status:** Implementable

### REQ-004.2: List data fetching
- **Shall:** List data shall load via the generated client against the
  plural-name list endpoint through TanStack Query (cache key: context +
  kind + namespace).
- **Rationale:** Design §5.2 — TanStack Query for REST fetching.
- **Parent:** REQ-004
- **Verification:** Automated test — mocked endpoint returns rows; query
  cache holds them under the scope key; refetch reuses the key.
- **Status:** Implementable

### REQ-004.3: Dense sortable table
- **Shall:** Rows shall render in TanStack Table at compact density with
  sortable headers.
- **Rationale:** Design §5.4 — "compact density is the default."
- **Parent:** REQ-004
- **Verification:** Automated test — clicking a header reorders rows
  asc→desc; row height class is the compact variant.
- **Status:** Implementable

### REQ-004.4: Per-list filter
- **Shall:** Each list shall have a filter input applying client-side
  matching across rendered cell values.
- **Rationale:** Design §5.4 — "per-list filter input."
- **Parent:** REQ-004
- **Verification:** Automated test — typing narrows visible rows; empty
  matches zero state renders.
- **Status:** Implementable

### REQ-004.5: Namespace scoping
- **Shall:** A namespace selection shall constrain list calls for
  namespaced kinds and be ignored for cluster-scoped kinds (per kind
  metadata).
- **Rationale:** Scenarios — "namespace-scoped."
- **Parent:** REQ-004
- **Verification:** Automated test — with ns `default` selected,
  namespaced-kind calls include the param and `nodes` calls don't.
- **Status:** Implementable

### REQ-004.6: Watch-delta refresh
- **Shall:** Watch deltas shall patch the query cache (add/update/delete)
  without a full list reload or visible jank.
- **Rationale:** Design §5.5 — "WebSocket deltas invalidate/incrementally
  update TanStack Query caches."
- **Parent:** REQ-004
- **Verification:** Automated test — dispatch a MODIFIED delta; the
  patched row updates; no refetch is issued.
- **Status:** Implementable

### REQ-004.7: Global search results
- **Shall:** Submitting the global filter shall route to a search results
  view rendering grouped matches (kind → names) from the documented
  search endpoint; selecting a match opens that kind's list/detail.
- **Rationale:** Design §5.4 — global filter in top bar dispatches to
  search surface.
- **Parent:** REQ-004
- **Verification:** Automated test — mocked search response renders
  grouped results; selecting a result navigates to the target view.
- **Status:** Implementable
