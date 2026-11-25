package io.github.fifty280.cluster.pilot.node.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * REQ-901 — optional body of {@code POST …/drain}: kubectl-compatible
 * drain flags. All fields optional; absent means the kubectl default —
 * DaemonSet-managed pods refuse the drain, blocked pods are never
 * force-deleted.
 */
@Schema(name = "DrainRequest", description = "Node drain options (kubectl drain parity)")
public record DrainRequest(
    @Schema(
            description =
                "Seconds of grace given to each evicted pod before"
                    + " termination (DeleteOptions.gracePeriodSeconds)")
        Long gracePeriodSeconds,
    @Schema(
            description =
                "Skip DaemonSet-managed pods instead of refusing the"
                    + " drain (kubectl --ignore-daemonsets); default false")
        Boolean ignoreDaemonSets,
    @Schema(
            description =
                "Delete pods whose eviction is blocked by a"
                    + " PodDisruptionBudget instead of failing 409"
                    + " (kubectl --force); default false")
        Boolean force,
    @Schema(
            description =
                "Bound in seconds on the post-eviction wait for pods to"
                    + " terminate; 0 skips the wait; absent means the"
                    + " server default (120s)")
        Long timeoutSeconds) {}
