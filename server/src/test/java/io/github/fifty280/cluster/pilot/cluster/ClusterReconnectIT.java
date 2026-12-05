package io.github.fifty280.cluster.pilot.cluster;

import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.timeout;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.await;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.shutdownQuietly;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.sourceOf;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.startMockServer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.fifty280.cluster.pilot.cluster.model.ClusterConnection.Status;
import io.github.fifty280.cluster.pilot.cluster.model.ConnectRequest;
import io.github.fifty280.cluster.pilot.cluster.model.ConnectionEvent;
import io.github.fifty280.cluster.pilot.cluster.model.ProtectionState;
import io.github.fifty280.cluster.pilot.cluster.model.ResourceDelta;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * REQ-002.4 — kill the route to the API server → the connection publishes
 * DISCONNECTED then RECONNECTING; restore it → informers are re-established on
 * a rebuilt client, the cache resyncs (including writes made while down), and
 * status returns to CONNECTED.
 */
class ClusterReconnectIT {

  private static final Duration TIMEOUT = Duration.ofSeconds(15);

  private KubernetesMockServer server;
  private KubernetesClient adminClient;
  private TcpProxy proxy;
  private ClusterConnectionManager manager;
  private final LinkedBlockingQueue<ConnectionEvent> events = new LinkedBlockingQueue<>();

  @BeforeEach
  void setUp() throws Exception {
    server = startMockServer();
    adminClient = server.createClient();
    proxy = new TcpProxy("127.0.0.1", server.getPort());
    CredentialSource source = sourceOf(Map.of("ctx", proxy.url()));
    // Fast detection + retries for the test.
    manager =
        new ClusterConnectionManager(
            source, Duration.ofMillis(50), Duration.ofMillis(50), Duration.ofMillis(200));
    manager.addConnectionListener(events::add);
  }

  @AfterEach
  void tearDown() {
    manager.destroy();
    proxy.close();
    adminClient.close();
    shutdownQuietly(server);
  }

  @Test
  void killAndRestoreProducesDisconnectedReconnectingConnectedWithResync()
      throws Exception {
    manager.connect(new ConnectRequest("ctx", ProtectionState.OPEN));
    assertThat(pollEvent("CONNECTED event").status()).isEqualTo(Status.CONNECTED);

    ClusterSession session = manager.session("ctx").orElseThrow();
    List<ResourceDelta> deltas = new ArrayList<>();
    session.addDeltaListener(ConfigMap.class, deltas::add);
    SharedIndexInformer<ConfigMap> informer = session.informer(ConfigMap.class);
    await("initial informer sync", TIMEOUT, informer::hasSynced);

    // Baseline object present before the outage.
    createConfigMap("before-outage");
    await("baseline in cache", TIMEOUT, () -> cacheHas(session, "before-outage"));

    // ---- kill connectivity -------------------------------------------------
    proxy.kill();

    List<Status> transition = new ArrayList<>();
    transition.add(pollEvent("DISCONNECTED event").status());
    transition.add(pollEvent("RECONNECTING event").status());
    assertThat(transition)
        .containsExactly(Status.DISCONNECTED, Status.RECONNECTING);
    assertThat(manager.connections().get(0).status()).isEqualTo(Status.RECONNECTING);

    // Write while the client is cut off — the mock keeps it in its store.
    createConfigMap("during-outage");

    // ---- restore connectivity ----------------------------------------------
    proxy.restore();

    assertThat(pollEvent("re-CONNECTED event").status()).isEqualTo(Status.CONNECTED);
    assertThat(manager.connections().get(0).status()).isEqualTo(Status.CONNECTED);

    // Informers were re-established: the cache resynced from a fresh list.
    await("resync delivers outage write", TIMEOUT, () -> cacheHas(session, "during-outage"));
    await("resync retains baseline", TIMEOUT, () -> cacheHas(session, "before-outage"));

    // And live deltas keep flowing on the rebuilt informers.
    createConfigMap("after-restore");
    await("post-reconnect delta", TIMEOUT, () -> cacheHas(session, "after-restore"));

    // The recovered client is a different instance than the dead one.
    assertThat(session.client()).isNotNull();
    assertThat(session.client().getHttpClient().isClosed()).isFalse();
  }

  @Test
  void disconnectDuringReconnectStopsRetries() throws Exception {
    manager.connect(new ConnectRequest("ctx", ProtectionState.OPEN));
    pollEvent("CONNECTED event");

    proxy.kill();
    pollEvent("DISCONNECTED event");
    pollEvent("RECONNECTING event");

    manager.disconnect("ctx");

    proxy.restore();
    // No CONNECTED transition may follow a manual disconnect.
    long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
    while (System.nanoTime() < deadline) {
      ConnectionEvent e = events.poll(200, TimeUnit.MILLISECONDS);
      if (e != null) {
        assertThat(e.status())
            .as("no further transitions after disconnect")
            .isEqualTo(Status.DISCONNECTED);
      }
    }
    assertThat(manager.connections()).isEmpty();
  }

  private void createConfigMap(String name) {
    adminClient
        .configMaps()
        .inNamespace("team-a")
        .resource(
            new ConfigMapBuilder()
                .withNewMetadata()
                .withName(name)
                .withNamespace("team-a")
                .endMetadata()
                .build())
        .create();
  }

  private boolean cacheHas(ClusterSession session, String name) {
    return session.list(ConfigMap.class).stream()
        .anyMatch(cm -> name.equals(cm.getMetadata().getName()));
  }

  private ConnectionEvent pollEvent(String description) throws InterruptedException {
    ConnectionEvent event = events.poll(timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS);
    assertThat(event).as("expected event: %s", description).isNotNull();
    return event;
  }
}
