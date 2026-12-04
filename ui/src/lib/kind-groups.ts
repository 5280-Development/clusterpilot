/** Kubernetes kind → sidebar group taxonomy (kubectl-style groupings). */

export const KIND_GROUPS = [
  "Cluster",
  "Workloads",
  "Config",
  "Network",
  "Storage",
  "Security",
  "Helm",
  "CRD",
] as const;

export type KindGroup = (typeof KIND_GROUPS)[number];

const KIND_TO_GROUP: Record<string, KindGroup> = {
  // Workloads
  pods: "Workloads",
  deployments: "Workloads",
  statefulsets: "Workloads",
  daemonsets: "Workloads",
  replicasets: "Workloads",
  jobs: "Workloads",
  cronjobs: "Workloads",
  replicationcontrollers: "Workloads",
  // Network
  services: "Network",
  ingresses: "Network",
  ingressclasses: "Network",
  networkpolicies: "Network",
  endpoints: "Network",
  endpointslices: "Network",
  // Storage
  persistentvolumeclaims: "Storage",
  persistentvolumes: "Storage",
  storageclasses: "Storage",
  volumeattachments: "Storage",
  csidrivers: "Storage",
  csinodes: "Storage",
  // Config
  configmaps: "Config",
  secrets: "Config",
  serviceaccounts: "Config",
  resourcequotas: "Config",
  limitranges: "Config",
  horizontalpodautoscalers: "Config",
  poddisruptionbudgets: "Config",
  priorityclasses: "Config",
  // Security
  roles: "Security",
  rolebindings: "Security",
  clusterroles: "Security",
  clusterrolebindings: "Security",
  certificatesigningrequests: "Security",
  // Cluster
  nodes: "Cluster",
  namespaces: "Cluster",
  events: "Cluster",
  apiservices: "Cluster",
  leases: "Cluster",
  mutatingwebhookconfigurations: "Cluster",
  validatingwebhookconfigurations: "Cluster",
  // Helm
  helmreleases: "Helm",
  // CRD
  customresourcedefinitions: "CRD",
};

export function groupFor(kind: string): KindGroup {
  return KIND_TO_GROUP[kind] ?? "CRD";
}

/** Owner chains for the cascading resource tree (parent kind → owned child kinds). */
export const KIND_CHILDREN: Record<string, string[]> = {
  deployments: ["replicasets"],
  replicasets: ["pods"],
  statefulsets: ["pods"],
  daemonsets: ["pods"],
  jobs: ["pods"],
  cronjobs: ["jobs"],
};

/** Transitive closure of KIND_CHILDREN — every descendant kind a tree can show. */
export function descendantKinds(kind: string): string[] {
  const out: string[] = [];
  const seen = new Set<string>();
  const walk = (k: string) => {
    for (const child of KIND_CHILDREN[k] ?? []) {
      if (seen.has(child)) continue;
      seen.add(child);
      out.push(child);
      walk(child);
    }
  };
  walk(kind);
  return out;
}
