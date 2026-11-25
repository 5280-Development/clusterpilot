package io.github.fifty280.cluster.pilot.cluster;

import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.await;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.shutdownQuietly;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.kubeconfigYaml;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.startMockServer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.fifty280.cluster.pilot.cluster.model.ClusterConnection;
import io.github.fifty280.cluster.pilot.cluster.model.ClusterConnection.Status;
import io.github.fifty280.cluster.pilot.cluster.model.ConnectRequest;
import io.github.fifty280.cluster.pilot.cluster.model.ProtectionState;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * REQ-002.5 — the connection manager is credential-source agnostic: the same
 * {@link ConnectRequest} succeeds identically whether kubeconfig material
 * comes from the filesystem source (REQ-002.1 impl), a per-user vault, or the
 * admin-managed shared-cluster registry. The vault and registry legs use
 * test doubles implementing {@link CredentialSource} here; their real
 * implementations land in IMPL-credential-vault and
 * IMPL-admin-registry-visibility.
 */
class CredentialSourceAbstractionIT {

  private KubernetesMockServer server;
  private String kubeconfig;
  private final List<ClusterConnectionManager> managers = new java.util.ArrayList<>();

  @TempDir Path tempDir;

  @BeforeEach
  void setUp() {
    server = startMockServer();
    kubeconfig = kubeconfigYaml("shared", server.url("/"));
  }

  @AfterEach
  void tearDown() {
    managers.forEach(ClusterConnectionManager::destroy);
    shutdownQuietly(server);
  }

  /** Filesystem leg — the real FileSystemCredentialSource over a kubeconfig file. */
  @Test
  void connectViaFilesystemCredentialSource() throws Exception {
    Path file = tempDir.resolve("kubeconfig");
    Files.writeString(file, kubeconfig);

    CredentialSource source = new FileSystemCredentialSource(List.of(file));
    assertIdenticalConnectSucceeds(source);
  }

  /** Vault leg — test double shaped like the hosted per-user vault. */
  @Test
  void connectViaVaultCredentialSourceDouble() {
    assertIdenticalConnectSucceeds(new VaultCredentialSourceDouble());
  }

  /** Admin-registry leg — test double shaped like the shared-cluster registry. */
  @Test
  void connectViaAdminRegistryCredentialSourceDouble() {
    assertIdenticalConnectSucceeds(new AdminRegistryCredentialSourceDouble());
  }

  private void assertIdenticalConnectSucceeds(CredentialSource source) {
    ClusterConnectionManager manager =
        new ClusterConnectionManager(
            source, Duration.ofMinutes(5), Duration.ofMillis(50), Duration.ofMillis(100));
    managers.add(manager);

    ClusterConnection conn =
        manager.connect(new ConnectRequest("shared", ProtectionState.PROTECTED));

    assertThat(conn.status()).isEqualTo(Status.CONNECTED);
    assertThat(conn.context()).isEqualTo("shared");
    assertThat(conn.protection()).isEqualTo(ProtectionState.PROTECTED);

    ClusterSession session = manager.session("shared").orElseThrow();
    assertThat(session.protection()).isEqualTo(ProtectionState.PROTECTED);

    // The connection is fully functional regardless of the source.
    SharedIndexInformer<ConfigMap> informer = session.informer(ConfigMap.class);
    await("informer sync", Duration.ofSeconds(10), informer::hasSynced);
    manager.disconnect("shared");
    assertThat(manager.connections()).isEmpty();
  }

  /**
   * Test double for the hosted per-user credential vault: kubeconfig bytes are
   * held in memory keyed by context, exactly as an encrypted-at-rest vault
   * would serve them.
   */
  private final class VaultCredentialSourceDouble implements CredentialSource {
    private final Map<String, byte[]> vault = new LinkedHashMap<>();

    VaultCredentialSourceDouble() {
      vault.put("shared", kubeconfig.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public List<ContextInfo> contexts() {
      return List.of(new ContextInfo("shared", server.url("/"), false));
    }

    @Override
    public Optional<byte[]> kubeconfig(String contextName) {
      return Optional.ofNullable(vault.get(contextName));
    }
  }

  /**
   * Test double for the admin-managed shared-cluster registry: contexts are
   * registered centrally and visible to every user.
   */
  private final class AdminRegistryCredentialSourceDouble implements CredentialSource {
    private final Map<String, byte[]> registry = new LinkedHashMap<>();

    AdminRegistryCredentialSourceDouble() {
      registry.put("shared", kubeconfig.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public List<ContextInfo> contexts() {
      return List.of(new ContextInfo("shared", server.url("/"), false));
    }

    @Override
    public Optional<byte[]> kubeconfig(String contextName) {
      return Optional.ofNullable(registry.get(contextName));
    }
  }
}
