# REQ-003: Aptakube Shell — Decomposition

**Parent:** Top bar (context, namespace, global filter) + sidebar
(typeahead, favorites/recents, grouped kinds) + browser-style tabs.

**Parent File:** `../2026-11-22-clusterpilot-ui-requirements.md`

---

### REQ-003.1: Context picker
- **Shall:** The top bar shall render a context picker listing GET
  `/api/connections` entries; selecting one issues the activate call and
  updates global state + persisted selection.
- **Rationale:** Scenarios: Browse — "connect through the top-bar context
  picker."
- **Parent:** REQ-003
- **Verification:** Automated test — mock the endpoints; selecting
  `minikube` issues POST activate and re-renders picker selection.
- **Status:** Implementable

### REQ-003.2: Namespace selector
- **Shall:** The top bar shall render a namespace selector populated from
  GET `/api/namespaces`, supporting "All namespaces"; selection scopes
  subsequent list calls.
- **Rationale:** Scenarios — "select a namespace."
- **Parent:** REQ-003
- **Verification:** Automated test — selecting `default` makes the next
  list call carry `namespace=default`; "All" omits it.
- **Status:** Implementable

### REQ-003.3: Global filter
- **Shall:** The top bar shall render a global filter input that narrows
  sidebar kinds and dispatches to the search surface.
- **Rationale:** Design §5.4 — global filter in top bar.
- **Parent:** REQ-003
- **Verification:** Automated test — typing "deploy" filters sidebar to
  matching kinds; submitting routes to search results.
- **Status:** Implementable

### REQ-003.4: Sidebar kind typeahead
- **Shall:** The sidebar shall have a filter/typeahead input narrowing
  the grouped kinds to matching names/shortnames.
- **Rationale:** Design §5.4 — "filter/typeahead input at top."
- **Parent:** REQ-003
- **Verification:** Automated test — fixture kinds; typing "po" shows
  `pods`; clears restore all groups.
- **Status:** Implementable

### REQ-003.5: Favorites + recents
- **Shall:** The sidebar shall have a favorites toggle (star) per kind
  and a recents section of the last-opened kinds, persisted to
  localStorage.
- **Rationale:** Design §5.4 — "favorites/recents section above the
  tree."
- **Parent:** REQ-003
- **Verification:** Automated test — starring `pods` persists across a
  re-render; opening kinds populates recents newest-first, capped.
- **Status:** Implementable

### REQ-003.6: Grouped kind taxonomy
- **Shall:** The sidebar shall render kinds grouped by the taxonomy
  (Workloads/Network/…), collapsible, with icons, driven by GET `/kinds`
  + a static group map.
- **Rationale:** Design §5.4 — taxonomy stays, ergonomics change.
- **Parent:** REQ-003
- **Verification:** Automated test — fixture kinds render under correct
  group headers; collapsed groups persist state.
- **Status:** Implementable

### REQ-003.7: Tab model
- **Shall:** The workbench shall manage tabs (open one per kind+ns,
  close, pin, overflow scroll) with per-tab context+namespace scope
  stored in a tab-store.
- **Rationale:** Design §5.4 — "browser-like tabs with pin, overflow,
  drag."
- **Parent:** REQ-003
- **Verification:** Automated test — store spec: open dedups by
  kind+namespace; pin prevents close-all-others; each tab retains its
  own namespace.
- **Status:** Implementable

### REQ-003.8: Tab-driven routing
- **Shall:** The active tab shall drive the main pane route —
  list route for kind tabs, detail route on row select — with URL sync.
- **Rationale:** Design §5.4 — tabs scope the workbench.
- **Parent:** REQ-003
- **Verification:** Automated test — switching tabs updates the route
  and rendered pane; direct URL loads the correct tab state.
- **Status:** Implementable
