package io.github.fifty280.cluster.pilot.metrics.dto;

import java.util.List;

/**
 * REQ-012.1 — the metrics usage report for one cluster + kind
 * ({@code "pods"} or {@code "nodes"}). When metrics-server is absent the
 * response is explicit: {@code available:false} plus a human-readable
 * {@code reason} and an empty item list — never an HTTP error.
 *
 * <p>Each {@link Usage} carries the live usage sample (millicores / bytes)
 * joined with the requests/limits read from the informer-cached resource
 * payload — pod container {@code resources} sums for pods,
 * {@code status.allocatable} as the limit for nodes — so the detail usage
 * bars always have a track to draw against even when usage itself is
 * absent (nulls).
 *
 * @param context the connection context the report was read from
 * @param kind {@code "pods"} or {@code "nodes"}
 * @param available whether the cluster's metrics API is served
 * @param reason why metrics are unavailable (null when available)
 * @param items per-object usage rows — empty when unavailable
 */
public record UsageReport(
    String context, String kind, boolean available, String reason, List<Usage> items) {

  /** Explicit "no metrics-server" response — deliberately not an error. */
  public static UsageReport unavailable(String context, String kind, String reason) {
    return new UsageReport(context, kind, false, reason, List.of());
  }

  /**
   * One object's usage + resource requirements. All fields nullable except
   * {@code name}: usage is null when the metrics API has no sample for the
   * object; requests/limits are null when the resource declares none.
   * Quantities are normalized — CPU in millicores, memory in bytes.
   *
   * @param namespace owning namespace (null for cluster-scoped kinds)
   * @param name object name
   * @param cpuMillicores summed container CPU usage in millicores
   * @param memoryBytes summed container memory usage in bytes
   * @param cpuRequestMillicores summed CPU requests in millicores
   * @param cpuLimitMillicores summed CPU limits in millicores (node: allocatable)
   * @param memoryRequestBytes summed memory requests in bytes
   * @param memoryLimitBytes summed memory limits in bytes (node: allocatable)
   */
  public record Usage(
      String namespace,
      String name,
      Long cpuMillicores,
      Long memoryBytes,
      Long cpuRequestMillicores,
      Long cpuLimitMillicores,
      Long memoryRequestBytes,
      Long memoryLimitBytes) {}
}
