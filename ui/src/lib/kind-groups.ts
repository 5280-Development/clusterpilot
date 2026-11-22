/** Kubernetes kind → sidebar group taxonomy (kubectl-style groupings). */

export const KIND_GROUPS = [
  "Workloads",
  "Network",
  "Storage",
  "Config",
  "Security",
  "Cluster",
  "Helm",
  "Other",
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
  customresourcedefinitions: "Cluster",
  apiservices: "Cluster",
  leases: "Cluster",
  mutatingwebhookconfigurations: "Cluster",
  validatingwebhookconfigurations: "Cluster",
  // Helm
  helmreleases: "Helm",
};

export function groupFor(kind: string): KindGroup {
  return KIND_TO_GROUP[kind] ?? "Other";
}
