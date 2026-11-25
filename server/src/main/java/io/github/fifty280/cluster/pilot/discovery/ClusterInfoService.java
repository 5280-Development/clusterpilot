package io.github.fifty280.cluster.pilot.discovery;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.discovery.dto.ClusterInfo;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.VersionInfo;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * REQ-913 — the {@code kubectl cluster-info} read: the context's API server
 * version ({@code GET /version}), the control-plane URL the session is bound
 * to (the kubeconfig's cluster endpoint), and one {@code
 * {name, kubeletVersion}} pair per node from a live {@code nodes()} list.
 *
 * <p>The endpoint is a GET under {@code /api/clusters/**} — a safe method, so
 * {@code MutationPolicyInterceptor} never engages. An unmanaged context is a
 * 404 before the cluster is touched; a failed upstream call surfaces as a
 * {@link io.fabric8.kubernetes.client.KubernetesClientException} for the
 * controller's 4xx-mirror/502 rule.
 */
@Service
public class ClusterInfoService {

  private final ClusterConnectionManager connections;

  public ClusterInfoService(ClusterConnectionManager connections) {
    this.connections = connections;
  }

  /**
   * @throws UnknownConnectionException no managed connection for {@code ctx}
   */
  public ClusterInfo info(String ctx) {
    ClusterSession session =
        connections
            .session(ctx)
            .orElseThrow(() -> new UnknownConnectionException(ctx));
    KubernetesClient client = session.client();
    VersionInfo version = client.getKubernetesVersion();
    List<ClusterInfo.NodeInfo> nodes =
        client.nodes().list().getItems().stream()
            .map(
                n ->
                    new ClusterInfo.NodeInfo(
                        n.getMetadata() != null ? n.getMetadata().getName() : null,
                        n.getStatus() != null && n.getStatus().getNodeInfo() != null
                            ? n.getStatus().getNodeInfo().getKubeletVersion()
                            : null))
            .toList();
    return new ClusterInfo(
        new ClusterInfo.ServerVersion(
            version != null ? version.getMajor() : null,
            version != null ? version.getMinor() : null,
            version != null ? version.getGitVersion() : null,
            version != null ? version.getPlatform() : null),
        controlPlaneUrl(client),
        nodes);
  }

  /** The configured master URL without its trailing slash. */
  private static String controlPlaneUrl(KubernetesClient client) {
    String master = client.getConfiguration().getMasterUrl();
    if (master != null && master.endsWith("/")) {
      return master.substring(0, master.length() - 1);
    }
    return master;
  }
}
