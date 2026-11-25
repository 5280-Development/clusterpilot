# REQ-006: Action Dialogs — Decomposition

**Parent:** Every mutation verb reachable via context menus + parameter
dialogs, honoring mutation-policy states.

**Parent File:** `../2026-11-22-clusterpilot-ui-requirements.md`

---

### REQ-006.1: Verb registry + context menu framework
- **Shall:** A registry shall map kinds → verb menu items rendered in a
  row/detail context menu, with a shared dialog scaffold for parameter
  forms.
- **Rationale:** Scenarios — "act via context menus."
- **Parent:** REQ-006
- **Verification:** Automated test — pod row shows Attach/Debug/Copy/
  Delete items; node row shows lifecycle; opening an item mounts the
  dialog.
- **Status:** Implementable

### REQ-006.2: Workload mutations
- **Shall:** Scale, restart, delete, set-image, autoscale, and expose
  dialogs shall POST/PATCH their documented endpoints with form-validated
  payloads.
- **Rationale:** Scenarios — workload operations.
- **Parent:** REQ-006
- **Verification:** Automated test — each dialog submits the documented
  method+path+body; invalid input blocks submit with a message.
- **Status:** Implementable

### REQ-006.3: Node lifecycle ops
- **Shall:** Cordon, uncordon, and drain (gracePeriod/ignoreDaemonsets/
  force options) and the taints KV editor shall call the node endpoints.
- **Rationale:** Scenarios — "cordoning a node."
- **Parent:** REQ-006
- **Verification:** Automated test — drain dialog emits documented body
  including options; taint add/remove hits the documented patch.
- **Status:** Implementable

### REQ-006.4: Rollout ops + viewers
- **Shall:** Pause/resume/undo dialogs and status/history viewers shall
  call the rollout endpoints; history rows offer "undo to this revision."
- **Rationale:** Scenarios — rollout operations.
- **Parent:** REQ-006
- **Verification:** Automated test — undo posts `toRevision`; history
  renders revision rows and wires per-row undo.
- **Status:** Implementable

### REQ-006.5: Metadata editors
- **Shall:** Labels and annotations KV editors shall patch
  `metadata.labels`/`metadata.annotations` including null-value removals.
- **Rationale:** Scenarios — "edit labels."
- **Parent:** REQ-006
- **Verification:** Automated test — removing a key emits a null-value
  patch entry; seeds prefill from the loaded object.
- **Status:** Implementable

### REQ-006.6: Certificates + can-i
- **Shall:** CSR list rows shall expose approve/deny actions, and a can-i
  check shall disable/label verbs the connection cannot perform.
- **Rationale:** Scenarios — "approving a CSR"; Design §5.5.
- **Parent:** REQ-006
- **Verification:** Automated test — approve/deny POST the endpoints;
  can-i=false renders the verb disabled with a reason tooltip.
- **Status:** Implementable

### REQ-006.7: Mutation-policy affordances
- **Shall:** Read-only or locked connections shall render all mutation
  verbs disabled with the policy reason surfaced.
- **Rationale:** Constraints — mutation-policy states gate verbs.
- **Parent:** REQ-006
- **Verification:** Automated test — a read-only capability payload
  disables every mutation item and shows the policy reason.
- **Status:** Implementable
