package io.github.fifty280.cluster.pilot.health.dto;

import java.util.List;
import java.util.Map;

/**
 * REQ-013.1 — the health summary for one connected cluster: three fixed
 * categories ({@link #FAILING_PODS}, {@link #BROKEN_DEPLOYMENTS},
 * {@link #WARNING_EVENTS}) whose {@link Item}s carry their cluster and
 * namespace attribution plus the fields needed to deep-link into the
 * resource detail view ({@code /clusters/{ctx}/namespaces/{ns}/{kind}/{name}}),
 * plus per-kind {@link KindHealth} cards counting healthy/unhealthy
 * resources and event severities attributed via involvedObject.
 */
public record HealthSummary(
    String context, List<Section> sections, List<KindHealth> kinds) {

  /** Sections-only form — cards default to empty. */
  public HealthSummary(String context, List<Section> sections) {
    this(context, sections, List.of());
  }

  /** Categories emitted by {@code HealthService}, in wire order. */
  public static final String FAILING_PODS = "failing-pods";
  public static final String BROKEN_DEPLOYMENTS = "broken-deployments";
  public static final String WARNING_EVENTS = "warning-events";

  /** One category of health findings. */
  public record Section(String category, List<Item> items) {}

  /**
   * Per-kind rollup for the health cards.
   *
   * @param kind lowercase plural resource name (deep-link segment)
   * @param total resources of this kind in scope
   * @param healthy resources with no health finding
   * @param unhealthy resources with a health finding
   * @param eventsByType event type → count for events whose involvedObject
   *     is this kind (e.g. {@code {"Normal": 12, "Warning": 3}})
   */
  public record KindHealth(
      String kind,
      long total,
      long healthy,
      long unhealthy,
      Map<String, Long> eventsByType) {}

  /**
   * A single health finding.
   *
   * @param context owning cluster context (cluster attribution)
   * @param namespace owning namespace — null only for non-namespaced kinds
   * @param name resource name
   * @param kind lowercase plural resource name (deep-link segment)
   * @param severity {@value #CRITICAL} or {@value #WARNING}
   * @param reason short machine reason (e.g. {@code CrashLoopBackOff})
   * @param message human-readable detail, may be null
   */
  public record Item(
      String context,
      String namespace,
      String name,
      String kind,
      String severity,
      String reason,
      String message) {}

  public static final String CRITICAL = "critical";
  public static final String WARNING = "warning";
}
