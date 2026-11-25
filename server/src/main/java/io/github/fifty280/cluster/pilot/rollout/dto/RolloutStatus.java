package io.github.fifty280.cluster.pilot.rollout.dto;

import java.util.List;

/**
 * REQ-904.1 — the payload of {@code GET
 * /api/clusters/{ctx}/rollout/{kind}/{ns}/{name}/status}: whether the rollout
 * has converged ({@code complete}), the workload's declared {@code conditions},
 * how many replicas already run the latest pod template ({@code
 * updatedReplicas}) and how many it wants ({@code desired}).
 *
 * <p>{@code complete} follows {@code kubectl rollout status}: the controller
 * has observed the latest generation, every desired replica runs the current
 * template, old replicas have drained, and all of them are ready/available.
 *
 * @param complete the rollout has fully converged
 * @param conditions the workload's status conditions, verbatim
 * @param updatedReplicas replicas running the current pod template
 * @param desired replicas the spec asks for
 */
public record RolloutStatus(
    boolean complete,
    List<RolloutCondition> conditions,
    int updatedReplicas,
    int desired) {

  /**
   * One status condition, normalized across the three workload kinds —
   * Deployment conditions carry {@code lastUpdateTime}; DaemonSet and
   * StatefulSet conditions don't, and leave it {@code null}.
   */
  public record RolloutCondition(
      String type,
      String status,
      String reason,
      String message,
      String lastUpdateTime,
      String lastTransitionTime) {}
}
