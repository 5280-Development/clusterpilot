package io.github.fifty280.cluster.pilot.pf;

import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.timeout;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.shutdownQuietly;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import io.github.fifty280.cluster.pilot.cluster.TestClusterSupport;
import io.github.fifty280.cluster.pilot.cluster.model.ConnectRequest;
import io.github.fifty280.cluster.pilot.cluster.model.ProtectionState;
import io.github.fifty280.cluster.pilot.pf.ServiceTargetResolver.UnresolvableTargetException;
import io.github.fifty280.cluster.pilot.pf.dto.TunnelDescriptor;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.LocalPortForward;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * REQ-101.1/REQ-101.2 — {@link PortForwardService} tunnel lifecycle: a fake
 * {@link PortForwardOpener} binds a real {@code 127.0.0.1} {@link ServerSocket}
 * that echoes bytes, so the gate ("listener accepts and pipes; terminate
 * closes") is exercised over real TCP without relying on the mock API server's
 * websocket fidelity. Tunnels are keyed by {@code (owner, context)} and a
 * {@code DISCONNECTED} event closes the whole set.
 */
class PortForwardServiceIT {

  private KubernetesMockServer cluster;
  private KubernetesClient adminClient;
  private ClusterConnectionManager connections;
  private PortForwardService service;

  /** Observability into what the service passed to the opener. */
  private final AtomicReference<InetAddress> seenBind = new AtomicReference<>();
  private final AtomicInteger seenRemotePort = new AtomicInteger(-1);
  private final List<EchoForward> echoes = new CopyOnWriteArrayList<>();

  @BeforeEach
  void setUp() {
    cluster = TestClusterSupport.startMockServer();
    adminClient = cluster.createClient();
    connections =
        new ClusterConnectionManager(
            TestClusterSupport.sourceOf(Map.of("ctx", cluster.url("/"))),
            () -> ConnectionOwnerResolver.LOCAL,
            Duration.ofMinutes(5),
            Duration.ofMillis(50),
            Duration.ofMillis(100));
    connections.connect(new ConnectRequest("ctx", ProtectionState.OPEN));

    PortForwardOpener echoOpener =
        (pod, remotePort, bindAddress, localPort) -> {
          seenBind.set(bindAddress);
          seenRemotePort.set(remotePort);
          EchoForward forward = new EchoForward(bindAddress, localPort);
          echoes.add(forward);
          return forward;
        };
    service =
        new PortForwardService(
            connections,
            () -> ConnectionOwnerResolver.LOCAL,
            new ServiceTargetResolver(),
            echoOpener);
  }

  @AfterEach
  void tearDown() {
    service.destroy();
    echoes.forEach(EchoForward::close); // safety net for leaked listeners
    try {
      connections.disconnect("ctx");
    } catch (ClusterConnectionManager.UnknownConnectionException ignored) {
      // the test disconnected it already
    }
    connections.destroy();
    adminClient.close();
    shutdownQuietly(cluster);
  }

  private void createService(
      String ns, String name, Map<String, String> selector, int port, IntOrString targetPort) {
    adminClient
        .services()
        .inNamespace(ns)
        .resource(
            new io.fabric8.kubernetes.api.model.ServiceBuilder()
                .withNewMetadata()
                .withName(name)
                .withNamespace(ns)
                .endMetadata()
                .withNewSpec()
                .withSelector(selector)
                .addNewPort()
                .withPort(port)
                .withTargetPort(targetPort)
                .endPort()
                .endSpec()
                .build())
        .create();
  }

  private void createPod(String ns, String name, Map<String, String> labels) {
    adminClient
        .pods()
        .inNamespace(ns)
        .resource(
            new io.fabric8.kubernetes.api.model.PodBuilder()
                .withNewMetadata()
                .withName(name)
                .withNamespace(ns)
                .withLabels(labels)
                .endMetadata()
                .withNewSpec()
                .addNewContainer()
                .withName("app")
                .withImage("img")
                .addNewPort()
                .withName("http")
                .withContainerPort(9090)
                .endPort()
                .endContainer()
                .endSpec()
                .build())
        .create();
  }

  @Test
  void forward_pipes_bytes_and_terminate_closes() throws Exception {
    createPod("pf", "p", Map.of("app", "web"));

    TunnelDescriptor tunnel = service.forward("ctx", "pods", "pf", "p", 0, 8080);

    assertThat(tunnel).isNotNull();
    assertThat(tunnel.id()).isNotBlank();
    assertThat(tunnel.context()).isEqualTo("ctx");
    assertThat(tunnel.targetKind()).isEqualTo("pods");
    assertThat(tunnel.namespace()).isEqualTo("pf");
    assertThat(tunnel.name()).isEqualTo("p");
    assertThat(tunnel.remotePort()).isEqualTo(8080);
    assertThat(tunnel.localPort()).isGreaterThan(0); // localPort=0 -> ephemeral
    assertThat(tunnel.state()).isEqualTo(TunnelDescriptor.State.OPEN);
    assertThat(tunnel.createdAt()).isNotNull();
    assertThat(seenBind.get()).as("bind is loopback only").satisfies(InetAddress::isLoopbackAddress);

    assertThat(service.list("ctx"))
        .extracting(TunnelDescriptor::id)
        .containsExactly(tunnel.id());

    // The listener accepts TCP on 127.0.0.1 and pipes bytes end to end.
    try (Socket socket = new Socket("127.0.0.1", tunnel.localPort())) {
      byte[] marker = "clusterpilot".getBytes(StandardCharsets.UTF_8);
      socket.getOutputStream().write(marker);
      socket.getOutputStream().flush();
      byte[] echoed = socket.getInputStream().readNBytes(marker.length);
      assertThat(new String(echoed, StandardCharsets.UTF_8)).isEqualTo("clusterpilot");
    }

    assertThat(service.terminate("ctx", tunnel.id())).isTrue();
    assertThat(service.list("ctx")).isEmpty();
    assertListenerClosed("listener closed after terminate", tunnel.localPort());
  }

  @Test
  void forward_to_service_target_resolves_pod_and_pipes() throws Exception {
    Map<String, String> selector = Map.of("app", "web");
    createService("pf", "web-svc", selector, 80, new IntOrString("http"));
    createPod("pf", "web-0", selector); // container port http -> 9090

    TunnelDescriptor tunnel = service.forward("ctx", "services", "pf", "web-svc", 0, 80);

    assertThat(tunnel.targetKind()).isEqualTo("services");
    assertThat(tunnel.namespace()).isEqualTo("pf");
    assertThat(tunnel.name()).isEqualTo("web-svc");
    assertThat(seenRemotePort.get())
        .as("service port 80 resolved through targetPort to pod containerPort")
        .isEqualTo(9090);
    assertThat(tunnel.remotePort()).isEqualTo(9090);

    try (Socket socket = new Socket("127.0.0.1", tunnel.localPort())) {
      socket.getOutputStream().write("svc".getBytes(StandardCharsets.UTF_8));
      socket.getOutputStream().flush();
      byte[] echoed = socket.getInputStream().readNBytes(3);
      assertThat(new String(echoed, StandardCharsets.UTF_8)).isEqualTo("svc");
    }
  }

  @Test
  void disconnect_closes_all_tunnels_for_the_owner_context() throws Exception {
    createPod("pf", "p", Map.of("app", "web"));
    TunnelDescriptor tunnel = service.forward("ctx", "pods", "pf", "p", 0, 8080);
    try (Socket socket = new Socket("127.0.0.1", tunnel.localPort())) {
      assertThat(socket.isConnected()).isTrue();
    }

    connections.disconnect("ctx"); // publishes DISCONNECTED -> teardown

    await(
        "tunnels torn down on disconnect",
        Duration.ofSeconds(10),
        () -> service.list("ctx").isEmpty());
    assertListenerClosed("listener closed on connection teardown", tunnel.localPort());
  }

  // ---- forward-vs-teardown race (FIX-review-portforward-service) -----------

  /**
   * Replaces the setUp service with one whose opener parks inside {@code
   * open()} until {@code release} fires — the deterministic interleaving hook
   * for the forward-vs-teardown races: the session is resolved and the
   * client captured, then teardown runs while the open is still in flight.
   */
  private void swapInBlockingOpener(CountDownLatch entered, CountDownLatch release) {
    service.destroy(); // detach the setUp instance; replaced below
    PortForwardOpener blocking =
        (pod, remotePort, bindAddress, localPort) -> {
          entered.countDown();
          try {
            assertThat(release.await(timeout(Duration.ofSeconds(10)).toMillis(), TimeUnit.MILLISECONDS))
                .as("test released the parked open")
                .isTrue();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted in parked opener", e);
          }
          EchoForward forward = new EchoForward(bindAddress, localPort);
          echoes.add(forward);
          return forward;
        };
    service =
        new PortForwardService(
            connections,
            () -> ConnectionOwnerResolver.LOCAL,
            new ServiceTargetResolver(),
            blocking);
  }

  /** Starts a {@code forward} call on its own thread; the outcome lands in {@code failure}. */
  private Thread parkedForward(AtomicReference<Throwable> failure) {
    Thread caller =
        new Thread(
            () -> {
              try {
                service.forward("ctx", "pods", "pf", "p", 0, 8080);
              } catch (Throwable t) {
                failure.set(t);
              }
            },
            "pf-forward-caller");
    caller.start();
    return caller;
  }

  private void assertRejectedForward(AtomicReference<Throwable> failure) {
    assertThat(failure.get())
        .as("forward fails instead of returning a dead tunnel")
        .isInstanceOf(IllegalStateException.class);
    assertThat(service.list("ctx")).isEmpty();
    assertThat(echoes).hasSize(1);
    int port = echoes.get(0).getLocalPort();
    assertListenerClosed("the just-bound loopback listener was closed, not leaked", port);
  }

  /**
   * Closing a listener does not instantly refuse connections — a SYN already
   * queued in the accept backlog can still complete {@code connect()}. Poll
   * until the port refuses instead of asserting once.
   */
  private void assertListenerClosed(String description, int port) {
    await(
        description,
        Duration.ofSeconds(10),
        () -> {
          try {
            new Socket("127.0.0.1", port).close();
            return false;
          } catch (IOException e) {
            return true;
          }
        });
  }

  /**
   * The disconnect-before-{@code computeIfAbsent} ordering: {@code forward}
   * resolves the session, parks inside the opener, and {@code disconnect()}
   * tears the session down — its DISCONNECTED {@code closeAll} finds no map
   * to remove, so only the post-put session re-validation can catch the
   * orphaned tunnel.
   */
  @Test
  void forward_interrupted_by_disconnect_throws_and_leaves_no_listener() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    swapInBlockingOpener(entered, release);
    createPod("pf", "p", Map.of("app", "web"));

    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread caller = parkedForward(failure);
    assertThat(entered.await(timeout(Duration.ofSeconds(10)).toMillis(), TimeUnit.MILLISECONDS))
        .as("forward parked inside the opener")
        .isTrue();

    connections.disconnect("ctx"); // session.close() -> DISCONNECTED -> closeAll
    release.countDown();
    caller.join(10_000);

    assertRejectedForward(failure);
  }

  /**
   * The reconnect-swap ordering (RECONNECTING {@code attachClient}): the
   * session stays open but the client that authorized the open is swapped
   * for a fresh one — the already-published DISCONNECTED {@code closeAll}
   * will never revisit a map created now.
   */
  @Test
  void forward_interrupted_by_client_swap_throws_and_leaves_no_listener() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    swapInBlockingOpener(entered, release);
    createPod("pf", "p", Map.of("app", "web"));

    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread caller = parkedForward(failure);
    assertThat(entered.await(timeout(Duration.ofSeconds(10)).toMillis(), TimeUnit.MILLISECONDS))
        .as("forward parked inside the opener")
        .isTrue();

    ClusterSession session =
        connections.session(ConnectionOwnerResolver.LOCAL, "ctx").orElseThrow();
    session.attachClient(cluster.createClient()); // swap + close the old client
    release.countDown();
    caller.join(10_000);

    assertRejectedForward(failure);
  }

  /**
   * The shutdown twin: a {@code forward} in flight while {@code destroy()}
   * drains the map must not leak a listener past {@code tunnels.clear()}.
   */
  @Test
  void forward_interrupted_by_destroy_throws_and_leaves_no_listener() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    swapInBlockingOpener(entered, release);
    createPod("pf", "p", Map.of("app", "web"));

    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread caller = parkedForward(failure);
    assertThat(entered.await(timeout(Duration.ofSeconds(10)).toMillis(), TimeUnit.MILLISECONDS))
        .as("forward parked inside the opener")
        .isTrue();

    service.destroy();
    release.countDown();
    caller.join(10_000);

    assertRejectedForward(failure);
  }

  // ---- negative-path contracts (the REQ-101.3 status mapping) --------------

  @Test
  void terminate_unknown_id_returns_false() {
    assertThat(service.terminate("ctx", "no-such-tunnel")).isFalse();
  }

  @Test
  void forward_on_unconnected_context_throws() {
    assertThatThrownBy(() -> service.forward("ghost", "pods", "pf", "p", 0, 8080))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void forward_unknown_pod_throws_unresolvable() {
    assertThatThrownBy(() -> service.forward("ctx", "pods", "pf", "ghost", 0, 8080))
        .isInstanceOf(UnresolvableTargetException.class);
  }

  @Test
  void forward_to_selectorless_service_throws_unresolvable() {
    createService("pf", "external", Map.of(), 80, new IntOrString(80));

    assertThatThrownBy(() -> service.forward("ctx", "services", "pf", "external", 0, 80))
        .isInstanceOf(UnresolvableTargetException.class);
  }

  @Test
  void forward_to_unknown_service_throws_unresolvable() {
    assertThatThrownBy(() -> service.forward("ctx", "services", "pf", "ghost", 0, 80))
        .isInstanceOf(UnresolvableTargetException.class);
  }

  @Test
  void forward_rejects_unknown_target_kind() {
    assertThatThrownBy(() -> service.forward("ctx", "deployments", "pf", "p", 0, 8080))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void forward_rejects_out_of_range_ports() {
    assertThatThrownBy(() -> service.forward("ctx", "pods", "pf", "p", 0, 0))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> service.forward("ctx", "pods", "pf", "p", 0, 65536))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> service.forward("ctx", "pods", "pf", "p", -1, 8080))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> service.forward("ctx", "pods", "pf", "p", 65536, 8080))
        .isInstanceOf(IllegalArgumentException.class);
  }

  /**
   * Loopback {@link ServerSocket} that echoes every accepted connection's
   * bytes back — the test-side stand-in for a real Fabric8
   * {@link LocalPortForward} pipe.
   */
  private static final class EchoForward implements LocalPortForward {
    private final ServerSocket server;
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private volatile boolean alive = true;

    EchoForward(InetAddress bind, int localPort) throws IOException {
      server = new ServerSocket();
      server.bind(new InetSocketAddress(bind, localPort));
      Thread accept = new Thread(this::acceptLoop, "pf-echo-accept-" + server.getLocalPort());
      accept.setDaemon(true);
      accept.start();
    }

    private void acceptLoop() {
      while (alive) {
        try {
          Socket socket = server.accept();
          sockets.add(socket);
          Thread echo =
              new Thread(
                  () -> {
                    try (socket) {
                      socket.getInputStream().transferTo(socket.getOutputStream());
                    } catch (IOException ignored) {
                      // peer went away — echo loop ends
                    }
                  },
                  "pf-echo-pipe-" + server.getLocalPort());
          echo.setDaemon(true);
          echo.start();
        } catch (IOException e) {
          return; // listener closed
        }
      }
    }

    @Override
    public InetAddress getLocalAddress() {
      return server.getInetAddress();
    }

    @Override
    public int getLocalPort() {
      return server.getLocalPort();
    }

    @Override
    public boolean isAlive() {
      return alive;
    }

    @Override
    public boolean errorOccurred() {
      return false;
    }

    @Override
    public Collection<Throwable> getClientThrowables() {
      return List.of();
    }

    @Override
    public Collection<Throwable> getServerThrowables() {
      return List.of();
    }

    @Override
    public void close() {
      alive = false;
      try {
        server.close();
      } catch (IOException ignored) {
      }
      for (Socket socket : sockets) {
        try {
          socket.close();
        } catch (IOException ignored) {
        }
      }
      sockets.clear();
    }
  }
}
