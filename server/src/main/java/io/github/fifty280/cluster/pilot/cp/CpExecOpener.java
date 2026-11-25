package io.github.fifty280.cluster.pilot.cp;

import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.ExecWatch;

/**
 * REQ-902 — the exec-open seam for {@link CpService}: one blocking
 * {@code pods/exec} open for a non-interactive remote command (the
 * {@code PortForwardOpener} precedent). Production binds it to {@link
 * io.github.fifty280.cluster.pilot.exec.ExecService#openNonInteractiveExec}; tests interpose
 * stub {@link ExecWatch}es (kubernetes-server-mock exec fidelity is not
 * assumed).
 */
@FunctionalInterface
public interface CpExecOpener {

  /**
   * Opens a non-TTY exec of {@code command} on {@code pod}. A {@code
   * null} container means the pod default (no {@code inContainer} call).
   * The caller owns the returned watch.
   */
  ExecWatch open(
      KubernetesClient client, String namespace, String pod, String container, String[] command);
}
