package io.github.fifty280.cluster.pilot.node.dto;

import java.util.List;

/**
 * REQ-901 — outcome of a node drain: the pods evicted through the Eviction
 * API, the PDB-blocked pods force-deleted, the DaemonSet-managed pods left
 * running ({@code ignoreDaemonSets}), and a kubectl-style summary. Pod refs
 * are {@code namespace/name}.
 */
public record DrainResult(
    String node,
    List<String> evicted,
    List<String> forceDeleted,
    List<String> skippedDaemonSetPods,
    String message) {}
