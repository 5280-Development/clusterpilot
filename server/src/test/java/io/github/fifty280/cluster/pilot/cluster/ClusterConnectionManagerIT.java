package io.github.fifty280.cluster.pilot.cluster;

import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.await;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.shutdownQuietly;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.sourceOf;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.startMockServer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.ClusterUnreachableException;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownContextException;
import io.github.fifty280.cluster.pilot.cluster.model.ClusterConnection;
import io.github.fifty280.cluster.pilot.cluster.model.ClusterConnection.Status;
import io.github.fifty280.cluster.pilot.cluster.model.ConnectRequest;
import io.github.fifty280.cluster.pilot.cluster.model.ConnectionEvent;
import io.github.fifty280.cluster.pilot.cluster.model.ProtectionState;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * REQ-002.2 — one {@link KubernetesClient} per connected context; disconnect
 * tears down only that context. Status events are published (REQ-002.4).
 */
class ClusterConnectionManagerIT {

  private KubernetesMockServer serverA;
  private KubernetesMockServer serverB;
  private CredentialSource credentialSource;
  private ClusterConnectionManager manager;
  private final List<ConnectionEvent> events = new CopyOnWriteArrayList<>();

  @BeforeEach
  void setUp() {
    serverA = startMockServer();
    serverB = startMockServer();
    Map<String, String> contexts = new LinkedHashMap<>();
    contexts.put("ctx-a", serverA.url("/"));
    contexts.put("ctx-b", serverB.url("/"));
    credentialSource = sourceOf(contexts);
    // Generous health-check interval: this IT asserts lifecycle, not failover.
    manager =
        new ClusterConnectionManager(
            credentialSource, Duration.ofMinutes(5), Duration.ofMillis(100), Duration.ofMillis(200));
    manager.addConnectionListener(events::add);
  }

  @AfterEach
  void tearDown() {
    manager.destroy();
    shutdownQuietly(serverA);
    shutdownQuietly(serverB);
  }

  @Test
  void connectTwoContextsCreatesIsolatedClients() {
    ClusterConnection a = manager.connect(new ConnectRequest("ctx-a", ProtectionState.OPEN));
    ClusterConnection b =
        manager.connect(new ConnectRequest("ctx-b", ProtectionState.READ_ONLY));

    assertThat(a.status()).isEqualTo(Status.CONNECTED);
    assertThat(a.protection()).isEqualTo(ProtectionState.OPEN);
    assertThat(b.protection()).isEqualTo(ProtectionState.READ_ONLY);

    assertThat(manager.connections())
        .containsExactlyInAnyOrder(
            new ClusterConnection("ctx-a", "ctx-a", Status.CONNECTED, ProtectionState.OPEN),
            new ClusterConnection("ctx-b", "ctx-b", Status.CONNECTED, ProtectionState.READ_ONLY));

    ClusterSession sessionA = manager.session("ctx-a").orElseThrow();
    ClusterSession sessionB = manager.session("ctx-b").orElseThrow();
    assertThat(sessionA.client()).isNotSameAs(sessionB.client());
    assertThat(sessionA.client().getConfiguration().getMasterUrl())
        .contains(String.valueOf(serverA.getPort()));
    assertThat(sessionB.client().getConfiguration().getMasterUrl())
        .contains(String.valueOf(serverB.getPort()));

    // Both clients are live against their own API server.
    sessionA.client().namespaces().list();
    sessionB.client().namespaces().list();
  }

  @Test
  void disconnectClosesOnlyThatContext() {
    manager.connect(new ConnectRequest("ctx-a", ProtectionState.OPEN));
    manager.connect(new ConnectRequest("ctx-b", ProtectionState.OPEN));
    KubernetesClient clientA = manager.session("ctx-a").orElseThrow().client();
    KubernetesClient clientB = manager.session("ctx-b").orElseThrow().client();

    manager.disconnect("ctx-a");

    assertThat(manager.session("ctx-a")).isEmpty();
    assertThat(manager.connections())
        .containsExactly(
            new ClusterConnection("ctx-b", "ctx-b", Status.CONNECTED, ProtectionState.OPEN));
    await("client A closed", Duration.ofSeconds(5), clientA.getHttpClient()::isClosed);
    assertThat(clientB.getHttpClient().isClosed()).isFalse();
    clientB.namespaces().list(); // B unaffected
  }

  @Test
  void statusEventsArePublishedOnConnectAndDisconnect() {
    manager.connect(new ConnectRequest("ctx-a", ProtectionState.PROTECTED));
    manager.disconnect("ctx-a");

    assertThat(events)
        .extracting(ConnectionEvent::status)
        .containsExactly(Status.CONNECTED, Status.DISCONNECTED);
    assertThat(events).extracting(ConnectionEvent::context).containsOnly("ctx-a");
  }

  @Test
  void connectRejectsUnknownContextAndUnreachableCluster() {
    assertThatThrownBy(() -> manager.connect(new ConnectRequest("nope", ProtectionState.OPEN)))
        .isInstanceOf(UnknownContextException.class);

    CredentialSource dead =
        sourceOf(Map.of("dead", "http://127.0.0.1:1")); // nothing listens here
    ClusterConnectionManager deadManager =
        new ClusterConnectionManager(
            dead, Duration.ofMinutes(5), Duration.ofMillis(50), Duration.ofMillis(100));
    try {
      assertThatThrownBy(
              () -> deadManager.connect(new ConnectRequest("dead", ProtectionState.OPEN)))
          .isInstanceOf(ClusterUnreachableException.class);
      assertThat(deadManager.connections()).isEmpty();
    } finally {
      deadManager.destroy();
    }
  }

  @Test
  void reconnectWithSameContextIsIdempotentAndCanUpdateProtection() {
    manager.connect(new ConnectRequest("ctx-a", ProtectionState.OPEN));
    ClusterConnection again =
        manager.connect(new ConnectRequest("ctx-a", ProtectionState.PROTECTED));

    assertThat(again.status()).isEqualTo(Status.CONNECTED);
    assertThat(again.protection()).isEqualTo(ProtectionState.PROTECTED);
    assertThat(manager.session("ctx-a").orElseThrow().protection())
        .isEqualTo(ProtectionState.PROTECTED);
    assertThat(manager.connections()).hasSize(1);
  }

  @Test
  void reconnectWithoutProtectionFlagPreservesDeclaredProtection() {
    // FIX-review-mutation-policy I1 — an idempotent re-connect that omits
    // the protection flag must not silently reset the session to OPEN;
    // otherwise any client reconnect erases a READ_ONLY/PROTECTED marking.
    manager.connect(new ConnectRequest("ctx-a", ProtectionState.READ_ONLY));
    ClusterConnection again = manager.connect(new ConnectRequest("ctx-a", null));

    assertThat(again.protection()).isEqualTo(ProtectionState.READ_ONLY);
    assertThat(manager.session("ctx-a").orElseThrow().protection())
        .isEqualTo(ProtectionState.READ_ONLY);

    // Sanity: an explicit flag still updates in place.
    ClusterConnection updated =
        manager.connect(new ConnectRequest("ctx-a", ProtectionState.OPEN));
    assertThat(updated.protection()).isEqualTo(ProtectionState.OPEN);
  }
}
