# REQ-009: Hosted-Mode Surface — Decomposition

**Parent:** Resolve local-vs-hosted via capabilities + `/api/me`; OIDC
login; owner-scoped UI affordances.

**Parent File:** `../2026-11-22-clusterpilot-ui-requirements.md`

---

### REQ-009.1: Mode resolution
- **Shall:** On boot the app shall fetch capabilities + `/api/me` and
  expose a `mode` ("local" | "hosted") plus the user/principal to global
  state.
- **Rationale:** Design §5.5 — capabilities/`/api/me` resolve mode.
- **Parent:** REQ-009
- **Verification:** Automated test — hosted payload yields `hosted` mode
  + principal; local payload yields `local`.
- **Status:** Implementable

### REQ-009.2: Hosted login surface
- **Shall:** In hosted mode without a session the app shall render a
  sign-in affordance that navigates to the OIDC entry path; 401 API
  responses redirect to sign-in.
- **Rationale:** Stakeholders — hosted user auth'd via OIDC.
- **Parent:** REQ-009
- **Verification:** Automated test — hosted+anonymous state renders the
  sign-in screen; a mocked 401 triggers the redirect path.
- **Status:** Implementable

### REQ-009.3: Owner-scoped + capability gating
- **Shall:** In hosted mode the context list shall render only
  owner-visible entries, and UI features marked local-only shall not
  render.
- **Rationale:** Stakeholders — owner-scoped views; Constraints.
- **Parent:** REQ-009
- **Verification:** Automated test — fixture with other-owner contexts
  hides them; a local-only feature flag is not rendered in hosted mode.
- **Status:** Implementable
