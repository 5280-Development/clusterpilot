# REQ-002: OpenAPI Spec Pipeline — Decomposition

**Parent:** Export `/v3/api-docs` to committed `ui/openapi.json` via a
Gradle task; generate typed client code at UI build time.

**Parent File:** `../2026-11-22-clusterpilot-ui-requirements.md`

---

### REQ-002.1: Gradle exportOpenApiSpec task
- **Shall:** A Gradle task shall boot the Spring app with a test-safe
  profile, GET `/v3/api-docs`, and write it to `ui/openapi.json`.
- **Rationale:** Design §5.2 — committed spec authored by the server.
- **Parent:** REQ-002
- **Verification:** Automated test — task run writes `ui/openapi.json`
  whose `openapi` field starts with `3.1` and `paths` is non-empty.
- **Status:** Implementable

### REQ-002.2: Committed openapi.json
- **Shall:** `ui/openapi.json` shall be committed and contain every API
  path (≥ 60 paths) with all documented response status codes.
- **Rationale:** Constraints §4 — committed generator input; ConOps §2 —
  "64 paths / 69 operations."
- **Parent:** REQ-002
- **Verification:** Automated test — `npm test` spec parses the file and
  asserts `paths` count ≥ 60 and each operation has ≥1 responses entry.
- **Status:** Implementable

### REQ-002.3: openapi-typescript codegen
- **Shall:** `npm run gen:api` shall run `openapi-typescript` against
  `ui/openapi.json`, emitting `src/api/schema.d.ts`.
- **Rationale:** Constraints §4 — generator strategy.
- **Parent:** REQ-002
- **Verification:** Automated test — generated file exists and exports
  `paths`; `tsc --noEmit` on a file importing `paths` compiles.
- **Status:** Implementable

### REQ-002.4: Typed API client factory
- **Shall:** `src/api/client.ts` shall export an `openapi-fetch` client
  bound to generated types with `/api` base path and credentials
  `"same-origin"`, plus thin helpers (GET/POST/PUT/DELETE) that surface
  documented error payloads.
- **Rationale:** Design §5.2 — `openapi-fetch` + thin client.
- **Parent:** REQ-002
- **Verification:** Automated test — mock `fetch`; a typed call to a
  documented GET path issues `GET /api/...` and a 4xx response resolves
  to the documented error shape.
- **Status:** Implementable
