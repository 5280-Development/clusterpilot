/** Verb registry — kind → action menu items, all endpoints from the spec. */

export interface FieldDef {
  key: string;
  label: string;
  type: "text" | "number" | "checkbox" | "select" | "kv";
  required?: boolean;
  options?: string[];
}

export interface VerbDef {
  id: string;
  label: string;
  group?: "lifecycle" | "rollout" | "certificates" | "metadata";
  danger?: boolean;
  /** HTTP method + spec path template */
  method: "GET" | "POST" | "PATCH" | "DELETE";
  path: string;
  fields?: FieldDef[];
  /** opens a viewer dialog rather than a form */
  viewer?: "rollout-status" | "rollout-history";
  /** navigates elsewhere instead of a dialog (attach/debug/copy surfaces) */
  navigate?: string;
}

const WORKLOADS = ["deployments", "statefulsets", "daemonsets"];
const SCALABLE = [...WORKLOADS, "replicasets"];
const ALL = "*";

/** kind pattern → verbs */
const REGISTRY: [string[], VerbDef[]][] = [
  [
    ["pods"],
    [
      { id: "logs", label: "Logs", method: "GET", path: "", navigate: "logs" },
      { id: "exec", label: "Exec", method: "GET", path: "", navigate: "exec" },
      { id: "attach", label: "Attach…", method: "GET", path: "", navigate: "attach" },
      { id: "debug", label: "Debug container…", method: "POST", path: "/api/clusters/{ctx}/pods/{ns}/{name}/debug", fields: [{ key: "image", label: "Image", type: "text", required: true }, { key: "container", label: "Container name", type: "text" }] },
      { id: "copy", label: "Copy files…", method: "GET", path: "", navigate: "cp" },
      { id: "expose", label: "Expose…", method: "POST", path: "/api/clusters/{ctx}/kinds/{kind}/{ns}/{name}/expose", fields: [{ key: "port", label: "Port", type: "number", required: true }, { key: "targetPort", label: "Target port", type: "number" }, { key: "type", label: "Type", type: "select", options: ["ClusterIP", "NodePort", "LoadBalancer"] }, { key: "name", label: "Service name", type: "text" }] },
    ],
  ],
  [
    ["nodes"],
    [
      { id: "cordon", label: "Cordon", method: "POST", path: "/api/clusters/{ctx}/nodes/{name}/cordon" },
      { id: "uncordon", label: "Uncordon", method: "POST", path: "/api/clusters/{ctx}/nodes/{name}/uncordon" },
      { id: "drain", label: "Drain…", danger: true, method: "POST", path: "/api/clusters/{ctx}/nodes/{name}/drain", fields: [{ key: "gracePeriodSeconds", label: "Grace period (s)", type: "number" }, { key: "ignoreDaemonSets", label: "Ignore DaemonSets", type: "checkbox" }, { key: "force", label: "Force", type: "checkbox" }, { key: "timeoutSeconds", label: "Timeout (s)", type: "number" }] },
      { id: "taints", label: "Manage taints…", method: "PATCH", path: "/api/clusters/{ctx}/nodes/{name}/taints", fields: [{ key: "taints", label: "Taints", type: "kv" }] },
    ],
  ],
  [
    WORKLOADS,
    [
      { id: "logs", label: "Logs", method: "GET", path: "", navigate: "logs" },
      { id: "rollout-status", label: "Rollout status…", group: "rollout", method: "GET", path: "/api/clusters/{ctx}/rollout/{kind}/{ns}/{name}/status", viewer: "rollout-status" },
      { id: "rollout-history", label: "Rollout history…", group: "rollout", method: "GET", path: "/api/clusters/{ctx}/rollout/{kind}/{ns}/{name}/history", viewer: "rollout-history" },
      { id: "rollout-pause", label: "Pause rollout", group: "rollout", method: "POST", path: "/api/clusters/{ctx}/rollout/{kind}/{ns}/{name}/pause" },
      { id: "rollout-resume", label: "Resume rollout", group: "rollout", method: "POST", path: "/api/clusters/{ctx}/rollout/{kind}/{ns}/{name}/resume" },
      { id: "rollout-undo", label: "Undo rollout…", group: "rollout", danger: true, method: "POST", path: "/api/clusters/{ctx}/rollout/{kind}/{ns}/{name}/undo", fields: [{ key: "toRevision", label: "To revision", type: "number" }] },
      { id: "set-image", label: "Set image…", method: "POST", path: "/api/clusters/{ctx}/kinds/{kind}/{ns}/{name}/set-image", fields: [{ key: "container", label: "Container", type: "text", required: true }, { key: "image", label: "Image", type: "text", required: true }] },
    ],
  ],
  [
    SCALABLE,
    [
      { id: "scale", label: "Scale…", method: "POST", path: "/api/clusters/{ctx}/kinds/{kind}/{ns}/{name}/scale", fields: [{ key: "replicas", label: "Replicas", type: "number", required: true }] },
      { id: "autoscale", label: "Autoscale…", method: "POST", path: "/api/clusters/{ctx}/kinds/{kind}/{ns}/{name}/autoscale", fields: [{ key: "min", label: "Min replicas", type: "number", required: true }, { key: "max", label: "Max replicas", type: "number", required: true }, { key: "cpuPercent", label: "CPU %", type: "number" }] },
      { id: "expose", label: "Expose…", method: "POST", path: "/api/clusters/{ctx}/kinds/{kind}/{ns}/{name}/expose", fields: [{ key: "port", label: "Port", type: "number", required: true }, { key: "targetPort", label: "Target port", type: "number" }, { key: "type", label: "Type", type: "select", options: ["ClusterIP", "NodePort", "LoadBalancer"] }, { key: "name", label: "Service name", type: "text" }] },
    ],
  ],
  [
    ["deployments", "statefulsets", "daemonsets", "replicasets", "pods"],
    [
      { id: "restart", label: "Restart", method: "POST", path: "/api/clusters/{ctx}/kinds/{kind}/{ns}/{name}/restart" },
    ],
  ],
  [
    [ALL],
    [
      { id: "edit-labels", label: "Edit labels…", group: "metadata", method: "PATCH", path: "/api/clusters/{ctx}/kinds/{kind}/{ns}/{name}/labels", fields: [{ key: "labels", label: "Labels", type: "kv" }] },
      { id: "edit-annotations", label: "Edit annotations…", group: "metadata", method: "PATCH", path: "/api/clusters/{ctx}/kinds/{kind}/{ns}/{name}/annotations", fields: [{ key: "annotations", label: "Annotations", type: "kv" }] },
      { id: "delete", label: "Delete…", danger: true, method: "POST", path: "/api/clusters/{ctx}/kinds/{kind}/{ns}/{name}/delete", fields: [{ key: "propagationPolicy", label: "Propagation", type: "select", options: ["Background", "Foreground", "Orphan"] }] },
    ],
  ],
  [
    ["certificatesigningrequests"],
    [
      { id: "csr-approve", label: "Approve", group: "certificates", method: "POST", path: "/api/clusters/{ctx}/certificates/{name}/approve", fields: [{ key: "message", label: "Message", type: "text" }] },
      { id: "csr-deny", label: "Deny", group: "certificates", danger: true, method: "POST", path: "/api/clusters/{ctx}/certificates/{name}/deny", fields: [{ key: "reason", label: "Reason", type: "text" }] },
    ],
  ],
];

export function verbsFor(kind: string): VerbDef[] {
  const out: VerbDef[] = [];
  for (const [kinds, verbs] of REGISTRY) {
    if (kinds.includes(ALL) || kinds.includes(kind)) out.push(...verbs);
  }
  return out;
}

const READ_ONLY_IDS = new Set([
  "rollout-status",
  "rollout-history",
  "attach",
  "exec",
  "logs",
  "copy",
]);

export function isMutatingVerb(id: string): boolean {
  return !READ_ONLY_IDS.has(id);
}
