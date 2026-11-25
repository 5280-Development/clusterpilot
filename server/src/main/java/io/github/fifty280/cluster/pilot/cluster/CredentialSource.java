package io.github.fifty280.cluster.pilot.cluster;

import java.util.List;
import java.util.Optional;

/**
 * Extension point: where kubeconfig material comes from.
 *
 * <p>Phase-1 implementations (provided by later tasks):
 * <ul>
 *   <li>local mode — filesystem lookup of {@code $KUBECONFIG} / {@code ~/.kube/config}</li>
 *   <li>hosted mode — encrypted per-user vault + admin-managed shared clusters</li>
 * </ul>
 *
 * <p>Until a real implementation is registered, {@code DefaultBeans} installs a no-op
 * implementation so {@code GET /api/contexts} answers {@code 200 []}.
 */
public interface CredentialSource {

  /** All contexts the current caller may see. */
  List<ContextInfo> contexts();

  /** Raw kubeconfig bytes for a named context, if material exists for it. */
  Optional<byte[]> kubeconfig(String contextName);
}
