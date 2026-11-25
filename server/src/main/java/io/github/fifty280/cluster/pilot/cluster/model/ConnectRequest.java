package io.github.fifty280.cluster.pilot.cluster.model;

/**
 * Request to connect a kubeconfig context.
 *
 * @param context kubeconfig context name (may be omitted when the context is
 *     already fixed by the request path)
 * @param protection mutation policy applied to the resulting session; defaults
 *     to {@link ProtectionState#OPEN} when absent
 */
public record ConnectRequest(String context, ProtectionState protection) {

  public ProtectionState protectionOrDefault() {
    return protection == null ? ProtectionState.OPEN : protection;
  }
}
