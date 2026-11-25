package io.github.fifty280.cluster.pilot.pf;

import io.fabric8.kubernetes.client.LocalPortForward;
import io.fabric8.kubernetes.client.dsl.PodResource;
import java.io.IOException;
import java.net.InetAddress;

/**
 * Seam over the blocking Fabric8 {@code portForward} open — like
 * {@code LogService#openWatch}, it exists so tests can substitute a fake that
 * binds a real loopback socket without depending on mock-API-server websocket
 * fidelity.
 */
@FunctionalInterface
public interface PortForwardOpener {

  /**
   * Opens a local listener bound to {@code bindAddress:localPort} piping to
   * the pod's {@code remotePort} — mirrors
   * {@code PodResource#portForward(int, InetAddress, int)}.
   */
  LocalPortForward open(PodResource pod, int remotePort, InetAddress bindAddress, int localPort)
      throws IOException;

  /** Production impl — delegates to Fabric8 {@code pod.portForward(...)}. */
  static PortForwardOpener fabric8() {
    return (pod, remotePort, bindAddress, localPort) ->
        pod.portForward(remotePort, bindAddress, localPort);
  }
}
