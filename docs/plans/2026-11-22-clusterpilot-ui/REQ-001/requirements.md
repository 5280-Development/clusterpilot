# REQ-001: Application Scaffold — Decomposition

**Parent:** The system shall provide a Vite + React + TypeScript-strict
application under `ui/` with Tailwind, shadcn/ui, Vitest + Testing Library,
and lint/format — producing `ui/dist`.

**Parent File:** `../2026-11-22-clusterpilot-ui-requirements.md`

---

### REQ-001.1: Vite + React + TS-strict skeleton
- **Shall:** `ui/` shall contain a Vite + React + TypeScript application
  with `"strict": true` tsconfig, `index.html` entry, and `src/main.tsx`.
- **Rationale:** Constraints §4 — fresh app foundation.
- **Parent:** REQ-001
- **Verification:** Automated test — `npm run build` exits 0 and emits
  `ui/dist/index.html` + hashed assets; `tsc --noEmit` clean.
- **Status:** Implementable

### REQ-001.2: Tailwind + shadcn/ui primitives
- **Shall:** Tailwind shall be wired (config + globals), and shadcn/ui
  base primitives (button, input, dropdown-menu, tabs, dialog, table)
  shall be installed under `src/components/ui/`.
- **Rationale:** Design §5.1 — shadcn/ui chosen component system.
- **Parent:** REQ-001
- **Verification:** Automated test — a smoke spec renders a `Button` and
  `Dialog` and asserts them in the DOM; Tailwind classes resolve in the
  built CSS.
- **Status:** Implementable

### REQ-001.3: Vitest + Testing Library harness
- **Shall:** Vitest shall be configured with jsdom + Testing Library
  (`npm run test` script), including a setup file and jsdom-compatible
  matchers.
- **Rationale:** Quality §6 — "Vitest + Testing Library on every surface."
- **Parent:** REQ-001
- **Verification:** Automated test — `npm run test` runs ≥1 passing spec
  that renders a component.
- **Status:** Implementable

### REQ-001.4: Lint + format baseline
- **Shall:** ESLint (typescript + react hooks) and Prettier configs shall
  exist with `lint`/`format` npm scripts.
- **Rationale:** Design §5.1 — clean, consistent codebase.
- **Parent:** REQ-001
- **Verification:** Automated test — `npm run lint` exits 0 on a clean
  tree; a deliberately misformatted file makes `format:check` exit ≠0.
- **Status:** Implementable

### REQ-001.5: npm script contract
- **Shall:** `package.json` shall define `dev`, `build`, `test`,
  `typecheck`, `lint`, and `gen:api` scripts; `build` shall include
  `tsc -b` or `tsc --noEmit` type-checking.
- **Rationale:** REQ-010 build integration consumes this contract.
- **Parent:** REQ-001
- **Verification:** Automated test — each script exists and `npm run
  typecheck` exits 0.
- **Status:** Implementable
