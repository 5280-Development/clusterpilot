package io.github.fifty280.cluster.pilot.cluster.model;

/**
 * Mutation policy declared at connect time (ConOps §3). Consumed by the
 * server-side mutation guard (IMPL-mutation-policy):
 * OPEN — mutations allowed; PROTECTED — require unlock token;
 * READ_ONLY — all mutations denied.
 */
public enum ProtectionState {
  OPEN,
  PROTECTED,
  READ_ONLY
}
