package io.github.fifty280.cluster.pilot.rollout.dto;

/**
 * REQ-904.2 — one entry of {@code GET
 * /api/clusters/{ctx}/rollout/{kind}/{ns}/{name}/history}: a numbered revision
 * of the workload, sourced from an owned ReplicaSet (deployments) or an owned
 * ControllerRevision (statefulsets, daemonsets).
 *
 * @param revision the revision number — the {@code
 *     deployment.kubernetes.io/revision} annotation for ReplicaSets, the
 *     ControllerRevision's {@code revision} field otherwise
 * @param name the backing history object's name (ReplicaSet or
 *     ControllerRevision)
 * @param changeCause the {@code kubernetes.io/change-cause} annotation, or
 *     {@code null} when the change was never recorded
 * @param createdAt the backing object's creationTimestamp
 */
public record RolloutRevision(long revision, String name, String changeCause, String createdAt) {}
