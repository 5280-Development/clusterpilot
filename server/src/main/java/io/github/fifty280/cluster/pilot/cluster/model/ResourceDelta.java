package io.github.fifty280.cluster.pilot.cluster.model;

import io.fabric8.kubernetes.api.model.HasMetadata;

/**
 * One informer cache change for a watched kind (ConOps §5 — WS deltas, not
 * full re-lists). Emitted to {@code ClusterSession.addDeltaListener}
 * subscribers; the WebSocket plumbing serializes {@code payload} directly.
 *
 * @param type add/update/delete
 * @param kind watched resource kind (lowercase plural, e.g. "configmaps")
 * @param namespace resource namespace (null/empty for cluster-scoped kinds)
 * @param name resource name
 * @param uid resource uid
 * @param payload the resource as seen by the informer (post-change for
 *     ADD/UPDATE, last-known state for DELETE)
 */
public record ResourceDelta(
    Type type,
    String kind,
    String namespace,
    String name,
    String uid,
    HasMetadata payload) {

  /** Delta kinds emitted by informer event handlers. */
  public enum Type {
    ADD,
    UPDATE,
    DELETE
  }
}
