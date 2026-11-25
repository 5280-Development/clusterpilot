package io.github.fifty280.cluster.pilot.namespace.dto;

import java.util.List;
import java.util.Map;

/**
 * REQ-006.1 — the overview aggregation for one selected (context, namespace)
 * pair (SRS §3.1.4.2 Overview tab). Every field is derived from the {@code
 * ClusterSession} informer cache — never a per-request API call.
 *
 * @param context kubeconfig context owning the namespace (cluster attribution)
 * @param name namespace name
 * @param status the namespace phase ({@code Active}/{@code Terminating}), or
 *     {@link #NOT_FOUND} when the object is absent from the cache
 * @param createdAt ISO-8601 creation timestamp (the UI renders it as an age);
 *     null for a missing namespace
 * @param labels metadata labels — drives the UI's chip filter
 * @param annotations metadata annotations — drives the UI's chip filter
 * @param quotas one {@link QuotaUsage} row per (ResourceQuota, resource) pair
 * @param limitRanges one {@link LimitRangeEntry} row per {@code spec.limits[]}
 *     item of each LimitRange
 * @param pvcCounts PersistentVolumeClaim counts by status phase
 * @param health health indicators: failing pods, warning events, recent
 *     container restarts
 * @param counts network/config object counts
 */
public record NamespaceOverview(
    String context,
    String name,
    String status,
    String createdAt,
    Map<String, String> labels,
    Map<String, String> annotations,
    List<QuotaUsage> quotas,
    List<LimitRangeEntry> limitRanges,
    PvcCounts pvcCounts,
    Health health,
    Counts counts) {

  /** {@link #status()} when the namespace object is absent from the cache. */
  public static final String NOT_FOUND = "NotFound";

  /**
   * One resource inside one ResourceQuota: the quota's hard limit vs its
   * current usage, rendered by the UI as "used / hard".
   */
  public record QuotaUsage(String quota, String resource, String used, String hard) {}

  /**
   * One {@code spec.limits[]} entry of a LimitRange. The quantity maps are
   * resource name ({@code cpu}, {@code memory}, …) → quantity string.
   * {@code defaultLimit} is the API's {@code default} field, renamed for the
   * wire.
   */
  public record LimitRangeEntry(
      String limitRange,
      String type,
      Map<String, String> min,
      Map<String, String> max,
      Map<String, String> defaultRequest,
      Map<String, String> defaultLimit) {}

  /** PVC counts by phase; {@code other} folds every non-Bound/Pending/Lost phase. */
  public record PvcCounts(long bound, long pending, long lost, long other, long total) {}

  /**
   * Health indicators for the namespace.
   *
   * @param failingPods pods in a failing state (same detection as the
   *     cluster health page)
   * @param warningEvents core v1 events of type {@code Warning}
   * @param recentRestarts cumulative {@code restartCount} across container
   *     statuses whose last termination finished within the service's
   *     recent-restart window
   */
  public record Health(long failingPods, long warningEvents, long recentRestarts) {}

  /** Counts of namespace-scoped network and config objects. */
  public record Counts(long services, long ingresses, long configMaps, long secrets) {}
}
