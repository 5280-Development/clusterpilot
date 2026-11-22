package com.kubeview.node.dto;

/**
 * REQ-901 — outcome of a single-node mutation (cordon, uncordon, taints):
 * the node touched, the action performed, and a kubectl-style summary.
 */
public record NodeActionResult(String node, String action, String message) {}
