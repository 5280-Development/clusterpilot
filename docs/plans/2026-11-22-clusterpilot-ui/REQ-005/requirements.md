# REQ-005: Detail Views + YAML — Decomposition

**Parent:** Single-scroll detail (sticky header + action bar; metadata,
spec, status, conditions, events sections) with a toggled YAML side pane.

**Parent File:** `../2026-11-22-clusterpilot-ui-requirements.md`

---

### REQ-005.1: Detail route + sticky header
- **Shall:** Selecting a row shall navigate to a detail view with a
  sticky header showing name/kind/namespace/status plus an action bar.
- **Rationale:** Design §5.4 — "single-scroll detail with sticky
  summary header + action bar."
- **Parent:** REQ-005
- **Verification:** Automated test — fixture pod renders header fields;
  action bar renders verb buttons for the kind.
- **Status:** Implementable

### REQ-005.2: Detail sections
- **Shall:** The detail body shall render sections for metadata,
  spec, status, conditions, and events — empty sections collapsed.
- **Rationale:** Design §5.4 — single-scroll surface sections.
- **Parent:** REQ-005
- **Verification:** Automated test — fixture with 2 conditions + 1 event
  renders those rows; missing spec section is collapsed/absent.
- **Status:** Implementable

### REQ-005.3: YAML side pane
- **Shall:** A toggle shall open YAML in a side pane (not a tab) using a
  code editor, populated from the YAML/document endpoint.
- **Rationale:** Design §5.4 — "YAML as a side pane toggle inside the
  detail."
- **Parent:** REQ-005
- **Verification:** Automated test — toggle opens pane showing the YAML
  text; toggle again closes it; list/detail state preserved.
- **Status:** Implementable

### REQ-005.4: YAML edit + apply
- **Shall:** The YAML pane shall support editing and saving through the
  documented YAML apply endpoint, showing the server's response status
  on success/conflict.
- **Rationale:** Scenarios — "edit YAML."
- **Parent:** REQ-005
- **Verification:** Automated test — editing + save issues the apply
  call with the new document; a 409/422 shows the server message.
- **Status:** Implementable
