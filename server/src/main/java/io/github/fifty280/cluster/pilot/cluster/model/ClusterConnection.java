package io.github.fifty280.cluster.pilot.cluster.model;

/**
 * DTO describing one managed cluster connection (ConOps §5
 * {@code ClusterConnectionManager}). Surfaced by {@code GET /api/clusters} and
 * by connection-status events.
 *
 * @param id stable identifier of the connection (the kubeconfig context name)
 * @param context kubeconfig context this connection serves
 * @param status lifecycle status
 * @param protection mutation policy declared at connect time
 */
public record ClusterConnection(
    String id, String context, Status status, ProtectionState protection) {

  /** Connection lifecycle published to the UI (REQ-002.4). */
  public enum Status {
    CONNECTED,
    DISCONNECTED,
    RECONNECTING
  }
}
