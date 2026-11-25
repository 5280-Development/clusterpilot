# REQ-008: Helm / Port-Forward / Metrics — Decomposition

**Parent:** Helm release list/detail + ops, port-forward management +
saved definitions, metrics views.

**Parent File:** `../2026-11-22-clusterpilot-ui-requirements.md`

---

### REQ-008.1: Helm release list + detail
- **Shall:** The Helm surface shall list releases (name, revision,
  chart, status, updated) and a detail pane with resources + values.
- **Rationale:** Scenarios — "browsing Helm releases."
- **Parent:** REQ-008
- **Verification:** Automated test — fixture releases render; detail
  calls the documented release endpoint and shows revision + chart.
- **Status:** Implementable

### REQ-008.2: Helm ops + polling
- **Shall:** Install/upgrade/rollback/uninstall dialogs shall submit the
  documented ops endpoints and poll the ops status endpoint until
  terminal state.
- **Rationale:** Scenarios — async Helm ops.
- **Parent:** REQ-008
- **Verification:** Automated test — submitting upgrade returns an op id;
  the UI polls to `SUCCEEDED`, then refreshes the release list.
- **Status:** Implementable

### REQ-008.3: Port-forward management
- **Shall:** The UI shall create/stop/list port forwards and CRUD saved
  forward definitions via their documented endpoints.
- **Rationale:** Scenarios — "start a port forward."
- **Parent:** REQ-008
- **Verification:** Automated test — create emits documented body; stop
  issues DELETE; saved forwards CRUD hits their paths.
- **Status:** Implementable

### REQ-008.4: Metrics views
- **Shall:** Pod/node metrics shall render current CPU/mem tables and
  query-backed time series where Prometheus is configured.
- **Rationale:** Scenarios — metrics views.
- **Parent:** REQ-008
- **Verification:** Automated test — fixtures render columns; a 404/
  unavailable response renders the documented empty state.
- **Status:** Implementable

### REQ-008.5: File copy surface
- **Shall:** The UI shall expose pod file copy download and upload via
  the documented cp endpoints (path pickers + progress), including under
  hosted mode.
- **Rationale:** Scenarios: Operate — "file copy (cp) download/upload";
  Hosted — "cp works under hosted."
- **Parent:** REQ-008
- **Verification:** Automated test — download issues the documented GET
  cp call; upload POSTs the documented body; hosted mode uses the
  documented hosted cp path.
- **Status:** Implementable
