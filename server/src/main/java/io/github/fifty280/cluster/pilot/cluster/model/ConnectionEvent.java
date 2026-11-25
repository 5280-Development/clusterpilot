package io.github.fifty280.cluster.pilot.cluster.model;

import io.github.fifty280.cluster.pilot.cluster.model.ClusterConnection.Status;
import java.time.Instant;

/**
 * Connection status transition published by {@code ClusterConnectionManager}
 * (REQ-002.4 — connected/disconnected/reconnecting for the UI).
 *
 * @param owner principal the connection belongs to
 *     ({@code ConnectionOwnerResolver.LOCAL} in single-user modes); fans out
 *     only to that owner's WS sessions (REQ-003.3)
 * @param context kubeconfig context whose connection changed
 * @param status the new status
 * @param detail human-readable detail (failure cause, retry info; may be null)
 * @param occurredAt when the transition happened
 */
public record ConnectionEvent(
    String owner, String context, Status status, String detail, Instant occurredAt) {}
