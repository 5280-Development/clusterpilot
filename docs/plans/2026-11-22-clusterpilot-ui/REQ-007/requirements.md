# REQ-007: WebSocket Surfaces — Decomposition

**Parent:** Typed `/ws` client + watch deltas, log streaming, exec/attach.

**Parent File:** `../2026-11-22-clusterpilot-ui-requirements.md`

---

### REQ-007.1: Typed WS client
- **Shall:** A hand-written client shall manage `/ws` connection, channel
  subscribe/unsubscribe, JSON frame (de)serialization, and reconnect with
  backoff.
- **Rationale:** Constraints §4 — "`/ws` … not fully expressible in
  OpenAPI → hand-written typed client."
- **Parent:** REQ-007
- **Verification:** Automated test — a fake WS asserts subscribe frames,
  channel routing to handlers, and reconnect after close.
- **Status:** Implementable

### REQ-007.2: Watch channel → cache
- **Shall:** Watch frames (ADDED/MODIFIED/DELETED/BOOKMARK/ERROR) shall
  map to typed events that patch the TanStack Query list/detail caches.
- **Rationale:** Scenarios — "watch deltas drive refreshes without jank."
- **Parent:** REQ-007
- **Verification:** Automated test — contract test replays recorded frames;
  cache shows the delta; an ERROR frame resubscribes after backoff.
- **Status:** Implementable

### REQ-007.3: Log streaming surface
- **Shall:** A log viewer shall stream pod logs via WS with follow/pause,
  container selection, and tail-lines control.
- **Rationale:** Scenarios — "tail logs."
- **Parent:** REQ-007
- **Verification:** Automated test — replayed log frames append lines;
  pause suspends rendering; container switch resubscribes with the
  documented params.
- **Status:** Implementable

### REQ-007.4: Exec/attach terminal
- **Shall:** A terminal surface shall open an exec/attach WS channel,
  write stdin frames to the terminal and send keystrokes upstream.
- **Rationale:** Scenarios — "exec into containers."
- **Parent:** REQ-007
- **Verification:** Automated test — fake channel: incoming frames render
  in terminal buffer; keypress produces a stdin frame.
- **Status:** Implementable

### REQ-007.5: Debug container session
- **Shall:** The debug surface shall create an ephemeral debug container
  via the documented debug endpoint, then open an exec-like terminal
  channel into it.
- **Rationale:** Scenarios: Stream — "debug sessions."
- **Parent:** REQ-007
- **Verification:** Automated test — debug submit POSTs the documented
  endpoint with the debug spec; success opens a terminal channel routed
  to the debug container.
- **Status:** Implementable
