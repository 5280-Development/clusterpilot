package io.github.fifty280.cluster.pilot.cluster;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A kubeconfig context as advertised to the UI.
 *
 * @param name context name as it appears in the kubeconfig
 * @param clusterServer the cluster API server URL the context points at
 * @param currentContext whether this is the ambient kubeconfig's
 *     current-context
 * @param savedEntry the saved-kubeconfig entry this context was merged from
 *     (REQ-305.2) — the manifest entry name the {@code /start} page groups
 *     saved contexts by; {@code null} for contexts read out of the ambient
 *     {@code $KUBECONFIG}/{@code ~/.kube/config} files
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ContextInfo(
    String name, String clusterServer, boolean currentContext, String savedEntry) {

  /**
   * Ambient (non-saved) context — {@code savedEntry} is {@code null}. Keeps
   * the pre-REQ-305.2 construction shape used by {@code KubeconfigContexts},
   * the hosted vault, and the admin registry.
   */
  public ContextInfo(String name, String clusterServer, boolean currentContext) {
    this(name, clusterServer, currentContext, null);
  }
}
