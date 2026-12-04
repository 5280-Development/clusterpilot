package io.github.fifty280.cluster.pilot.pf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.shutdownQuietly;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.timeout;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import io.github.fifty280.cluster.pilot.cluster.TestClusterSupport;
import io.github.fifty280.cluster.pilot.cluster.model.ConnectRequest;
import io.github.fifty280.cluster.pilot.cluster.model.ProtectionState;
import io.github.fifty280.cluster.pilot.pf.dto.TunnelDescriptor;
import io.fabric8.kubernetes.api.model.EndpointsBuilder;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointSliceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import io.fabric8.kubernetes.client.LocalPortForward;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * REQ-207.1/REQ-207.2 — self-healing service/workload tunnels. A fake
 * {@link PortForwardOpener} binds a real {@code 127.0.0.1} echo socket
 * <em>per backing pod</em>, so "the tunnel followed the ready pod" is proven
 * by which echo socket a fresh client connection lands on — the bound local
 * port never changes across retargets.
 *
 * <p>Endpoint deltas are driven through the mock API server: the service's
 * {@code TunnelRetargeter} watch (EndpointSlice informer, or the Endpoints
 * fallback when the capability probe is stubbed {@code false}) sees the
 * fixture change and the retarget executor re-resolves + re-opens.
 */
class TunnelRetargetIT {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  private KubernetesMockServer cluster;
  private KubernetesClient adminClient;
  private ClusterConnectionManager connections;
  private PortForwardService service;

  /** The fake forwards the opener created, in order and indexed by the pod they pipe to. */
  private final List<EchoForward> echoes = new CopyOnWriteArrayList<>();
  private final Map<String, EchoForward> echoesByPod = new ConcurrentHashMap<>();

  /** EndpointSlice-capable service (the production default for a discovery-serving cluster). */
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
    service = serviceWith(client -> true);
  }

  private PortForwardService serviceWith(Predicate<KubernetesClient> endpointSliceCapable) {
    PortForwardOpener perPodEcho =
        (pod, remotePort, bindAddress, localPort) -> {
          String podName =
              pod.get() != null && pod.get().getMetadata() != null
                  ? pod.get().getMetadata().getName()
                  : "?";
          EchoForward forward = new EchoForward(bindAddress, localPort, podName);
          echoes.add(forward);
          echoesByPod.put(podName, forward);
          return forward;
        };
    return new PortForwardService(
        connections,
        () -> ConnectionOwnerResolver.LOCAL,
        new ServiceTargetResolver(),
        perPodEcho,
        endpointSliceCapable);
  }

  @AfterEach
  void tearDown() {
    service.destroy();
    echoes.forEach(EchoForward::close); // safety net for leaked listeners
    try {
      connections.disconnect("ctx");
    } catch (ClusterConnectionManager.UnknownConnectionException ignored) {
      // already disconnected
    }
    connections.destroy();
    adminClient.close();
    shutdownQuietly(cluster);
  }

  // ---- fixtures ---------------------------------------------------------------

  private void createService(
      String ns, String name, Map<String, String> selector, int port, IntOrString targetPort) {
    adminClient
        .services()
        .inNamespace(ns)
        .resource(
            new ServiceBuilder()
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
        .createOr(NonDeletingOperation::patch);
  }

  private void createPod(String ns, String name, Map<String, String> labels, boolean ready) {
    createPod(ns, name, labels, ready, "http");
  }

  /** {@code portName} names the pod's single declared container port — "http" maps a named targetPort, anything else doesn't. */
  private void createPod(
      String ns, String name, Map<String, String> labels, boolean ready, String portName) {
    adminClient
        .pods()
        .inNamespace(ns)
        .resource(pod(ns, name, labels, ready, portName))
        .createOr(NonDeletingOperation::patch);
  }

  private static Pod pod(String ns, String name, Map<String, String> labels, boolean ready) {
    return pod(ns, name, labels, ready, "http");
  }

  private static Pod pod(
      String ns, String name, Map<String, String> labels, boolean ready, String portName) {
    return new PodBuilder()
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
        .withName(portName)
        .withContainerPort(9090)
        .endPort()
        .endContainer()
        .endSpec()
        .withNewStatus()
        .addNewCondition()
        .withType("Ready")
        .withStatus(ready ? "True" : "False")
        .endCondition()
        .endStatus()
        .build();
  }

  private void setPodReady(String ns, String name, Map<String, String> labels, boolean ready) {
    adminClient.pods().inNamespace(ns).resource(pod(ns, name, labels, ready)).update();
  }

  /** One slice per service is enough — a real cluster would spread endpoints across several. */
  private void putSlice(String ns, String slice, String svc, Map<String, Boolean> readyByPod) {
    EndpointSliceBuilder builder =
        new EndpointSliceBuilder()
            .withNewMetadata()
            .withName(slice)
            .withNamespace(ns)
            .withLabels(Map.of("kubernetes.io/service-name", svc))
            .endMetadata()
            .withAddressType("IPv4");
    int i = 0;
    for (Map.Entry<String, Boolean> pod : readyByPod.entrySet()) {
      int octet = 10 + i++;
      builder
          .addNewEndpoint()
          .withAddresses("10.0.0." + octet)
          .withNewConditions()
          .withReady(pod.getValue())
          .endConditions()
          .withNewTargetRef()
          .withKind("Pod")
          .withName(pod.getKey())
          .withNamespace(ns)
          .endTargetRef()
          .endEndpoint();
    }
    builder.addNewPort().withName("http").withPort(9090).endPort();
    adminClient
        .discovery()
        .v1()
        .endpointSlices()
        .inNamespace(ns)
        .resource(builder.build())
        .createOr(NonDeletingOperation::patch);
  }

  private void putEndpoints(String ns, String svc, List<String> readyPods) {
    EndpointsBuilder builder =
        new EndpointsBuilder()
            .withNewMetadata()
            .withName(svc)
            .withNamespace(ns)
            .endMetadata();
    var subset = builder.addNewSubset();
    int i = 0;
    for (String pod : readyPods) {
      subset
          .addNewAddress()
          .withIp("10.0.0." + (10 + i++))
          .withNewTargetRef()
          .withKind("Pod")
          .withName(pod)
          .withNamespace(ns)
          .endTargetRef()
          .endAddress();
    }
    subset.addNewPort().withPort(9090).endPort().endSubset();
    adminClient.endpoints().inNamespace(ns).resource(builder.build()).createOr(NonDeletingOperation::patch);
  }

  private void createDeployment(String ns, String name, Map<String, String> selector) {
    adminClient
        .apps()
        .deployments()
        .inNamespace(ns)
        .resource(
            new DeploymentBuilder()
                .withNewMetadata()
                .withName(name)
                .withNamespace(ns)
                .endMetadata()
                .withNewSpec()
                .withNewSelector()
                .withMatchLabels(selector)
                .endSelector()
                .endSpec()
                .build())
        .createOr(NonDeletingOperation::patch);
  }

  // ---- async assertions ---------------------------------------------------------

  /** Polls {@link PortForwardService#list} until a tunnel satisfies {@code condition}. */
  private TunnelDescriptor awaitTunnel(Predicate<TunnelDescriptor> condition, String what)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeout(TIMEOUT).toNanos();
    List<TunnelDescriptor> last = List.of();
    while (System.nanoTime() < deadline) {
      last = service.list("ctx");
      for (TunnelDescriptor d : last) {
        if (condition.test(d)) {
          return d;
        }
      }
      Thread.sleep(50);
    }
    fail("timed out waiting for " + what + " — last descriptors: " + last);
    return null; // unreachable
  }

  private void awaitEcho(String pod, String what) throws InterruptedException {
    long deadline = System.nanoTime() + timeout(TIMEOUT).toNanos();
    while (System.nanoTime() < deadline) {
      EchoForward forward = echoesByPod.get(pod);
      if (forward != null && forward.isAlive()) {
        return;
      }
      Thread.sleep(50);
    }
    fail("timed out waiting for a live forward to " + what + " (" + pod + ")");
  }

  /** Connects to the tunnel's local listener and verifies echo bytes flow end-to-end. */
  private static void assertEchoes(int localPort, String payload) throws IOException {
    try (Socket socket = new Socket("127.0.0.1", localPort)) {
      socket.getOutputStream().write(payload.getBytes(StandardCharsets.UTF_8));
      socket.getOutputStream().flush();
      byte[] echoed = socket.getInputStream().readNBytes(payload.length());
      assertThat(new String(echoed, StandardCharsets.UTF_8)).isEqualTo(payload);
    }
  }

  private TunnelDescriptor sole() {
    List<TunnelDescriptor> tunnels = service.list("ctx");
    assertThat(tunnels).hasSize(1);
    return tunnels.get(0);
  }

  // ---- REQ-207.1: EndpointSlice delta → retarget --------------------------------

  @Test
  void retargets_on_endpoint_delta() throws Exception {
    Map<String, String> selector = Map.of("app", "web");
    createService("pf", "web-svc", selector, 80, new IntOrString("http"));
    createPod("pf", "web-a", selector, true);
    createPod("pf", "web-b", selector, true);
    putSlice("pf", "web-svc-x", "web-svc", Map.of("web-a", true, "web-b", false));

    TunnelDescriptor tunnel = service.forward("ctx", "services", "pf", "web-svc", 0, 80);
    int port = tunnel.localPort();
    assertThat(tunnel.backingPod()).isEqualTo("web-a");
    assertThat(tunnel.retargets()).isEmpty();
    assertEchoes(port, "via-a");
    assertThat(echoesByPod.get("web-a").accepted.get()).isEqualTo(1);

    // A goes unready, B becomes ready — one slice update, one delta.
    putSlice("pf", "web-svc-x", "web-svc", Map.of("web-a", false, "web-b", true));

    TunnelDescriptor retargeted =
        awaitTunnel(d -> "web-b".equals(d.backingPod()) && d.state() == TunnelDescriptor.State.OPEN,
            "retarget to web-b");
    awaitEcho("web-b", "the retargeted backing pod");

    // The listener identity is preserved: same port, bytes now reach B's socket.
    assertThat(retargeted.localPort()).isEqualTo(port);
    assertEchoes(port, "via-b");
    assertThat(echoesByPod.get("web-b").accepted.get()).isEqualTo(1);
    assertThat(echoesByPod.get("web-a").isAlive())
        .as("the pre-retarget forward was closed")
        .isFalse();

    // REQ-207.2 — descriptor reports backingPod + the retarget event.
    assertThat(retargeted.backingPod()).isEqualTo("web-b");
    assertThat(retargeted.retargets())
        .anySatisfy(
            e -> {
              assertThat(e.fromPod()).isEqualTo("web-a");
              assertThat(e.toPod()).isEqualTo("web-b");
              assertThat(e.reason()).isEqualTo("ready-set-changed");
              assertThat(e.timestamp()).isNotNull();
            });
  }

  @Test
  void degrades_with_no_ready_pods_then_recovers() throws Exception {
    Map<String, String> selector = Map.of("app", "web");
    createService("pf", "web-svc", selector, 80, new IntOrString("http"));
    createPod("pf", "web-a", selector, true);
    createPod("pf", "web-b", selector, true);
    putSlice("pf", "web-svc-x", "web-svc", Map.of("web-a", true, "web-b", false));

    TunnelDescriptor tunnel = service.forward("ctx", "services", "pf", "web-svc", 0, 80);
    int port = tunnel.localPort();
    assertThat(tunnel.backingPod()).isEqualTo("web-a");

    // Empty ready set → DEGRADED, but the local listener stays bound.
    putSlice("pf", "web-svc-x", "web-svc", Map.of("web-a", false, "web-b", false));
    TunnelDescriptor degraded =
        awaitTunnel(d -> d.state() == TunnelDescriptor.State.DEGRADED, "degraded state");
    assertThat(degraded.backingPod()).isEqualTo("web-a");
    assertEchoes(port, "still-bound");
    assertThat(degraded.retargets())
        .anySatisfy(
            e -> {
              assertThat(e.fromPod()).isEqualTo("web-a");
              assertThat(e.toPod()).isNull();
              assertThat(e.reason()).isEqualTo("no-ready-pods");
            });

    // A different pod readies → the tunnel heals by retargeting onto it.
    putSlice("pf", "web-svc-x", "web-svc", Map.of("web-a", false, "web-b", true));
    TunnelDescriptor recovered =
        awaitTunnel(
            d -> "web-b".equals(d.backingPod()) && d.state() == TunnelDescriptor.State.OPEN,
            "recovery retarget to web-b");
    assertThat(recovered.localPort()).isEqualTo(port);
    assertEchoes(port, "via-b");
    assertThat(echoesByPod.get("web-b").isAlive()).isTrue();
    assertThat(recovered.retargets())
        .anySatisfy(
            e -> {
              assertThat(e.fromPod()).isEqualTo("web-a");
              assertThat(e.toPod()).isEqualTo("web-b");
            });

    // Same-pod recovery: degrade again, then the backing pod itself readies —
    // the bound forward is kept, only the flag flips.
    putSlice("pf", "web-svc-x", "web-svc", Map.of("web-a", false, "web-b", false));
    awaitTunnel(d -> d.state() == TunnelDescriptor.State.DEGRADED, "second degrade");
    int echoesBefore = echoes.size();
    putSlice("pf", "web-svc-x", "web-svc", Map.of("web-a", false, "web-b", true));
    TunnelDescriptor samePodRecovery =
        awaitTunnel(d -> d.state() == TunnelDescriptor.State.OPEN, "same-pod recovery");
    assertThat(samePodRecovery.backingPod()).isEqualTo("web-b");
    assertThat(echoes).as("no re-open needed — the bound forward survived").hasSize(echoesBefore);
    assertThat(samePodRecovery.retargets())
        .anySatisfy(e -> assertThat(e.reason()).isEqualTo("recovered"));
  }

  // ---- REQ-207.1: Endpoints fallback ---------------------------------------------

  @Test
  void retargets_via_endpoints_when_discovery_api_absent() throws Exception {
    service.destroy(); // replace the setUp instance with the capability-stubbed one
    service = serviceWith(client -> false);

    Map<String, String> selector = Map.of("app", "web");
    createService("pf", "web-svc", selector, 80, new IntOrString("http"));
    createPod("pf", "web-a", selector, true);
    createPod("pf", "web-b", selector, true);
    putEndpoints("pf", "web-svc", List.of("web-a"));

    TunnelDescriptor tunnel = service.forward("ctx", "services", "pf", "web-svc", 0, 80);
    assertThat(tunnel.backingPod()).isEqualTo("web-a");

    putEndpoints("pf", "web-svc", List.of("web-b"));

    TunnelDescriptor retargeted =
        awaitTunnel(d -> "web-b".equals(d.backingPod()), "endpoints fallback retarget");
    assertEchoes(tunnel.localPort(), "via-b");
    assertThat(retargeted.retargets())
        .anySatisfy(
            e -> {
              assertThat(e.fromPod()).isEqualTo("web-a");
              assertThat(e.toPod()).isEqualTo("web-b");
            });
  }

  // ---- REQ-207.1: workload tunnels ------------------------------------------------

  @Test
  void workload_tunnel_retargets_on_pod_readiness_delta() throws Exception {
    Map<String, String> selector = Map.of("app", "web");
    createDeployment("pf", "web", selector);
    createPod("pf", "web-a", selector, true);
    createPod("pf", "web-b", selector, true);

    TunnelDescriptor tunnel = service.forward("ctx", "workloads", "pf", "web", 0, 8080);
    int port = tunnel.localPort();
    assertThat(tunnel.targetKind()).isEqualTo("workloads");
    assertThat(tunnel.backingPod()).isEqualTo("web-a"); // sorted-first ready member
    assertEchoes(port, "wl-a");

    // A drops out of Ready — the pod informer delta retargets to B.
    setPodReady("pf", "web-a", selector, false);

    TunnelDescriptor retargeted =
        awaitTunnel(d -> "web-b".equals(d.backingPod()), "workload retarget to web-b");
    awaitEcho("web-b", "the workload's new backing pod");
    assertThat(retargeted.localPort()).isEqualTo(port);
    assertEchoes(port, "wl-b");
    assertThat(retargeted.retargets())
        .anySatisfy(
            e -> {
              assertThat(e.fromPod()).isEqualTo("web-a");
              assertThat(e.toPod()).isEqualTo("web-b");
            });
  }

  @Test
  void reopens_a_dead_forward_on_the_next_delta() throws Exception {
    Map<String, String> selector = Map.of("app", "web");
    createService("pf", "web-svc", selector, 80, new IntOrString("http"));
    createPod("pf", "web-a", selector, true);
    createPod("pf", "web-b", selector, true);
    putSlice("pf", "web-svc-x", "web-svc", Map.of("web-a", true, "web-b", false));

    TunnelDescriptor tunnel = service.forward("ctx", "services", "pf", "web-svc", 0, 80);
    int port = tunnel.localPort();
    assertThat(tunnel.backingPod()).isEqualTo("web-a");

    // The forward itself dies while its pod stays ready — the tunnel reads
    // DEGRADED (still tracked, still recoverable — CLOSED would read
    // terminal) until the next endpoint delta lets the retargeter notice and
    // re-open onto the same ready pod.
    echoesByPod.get("web-a").close();
    assertThat(sole().state()).isEqualTo(TunnelDescriptor.State.DEGRADED);

    // Any endpoint delta triggers the re-evaluation (b flips ready — a real
    // change so the update actually fires a watch event).
    putSlice("pf", "web-svc-x", "web-svc", Map.of("web-a", true, "web-b", true));

    TunnelDescriptor healed =
        awaitTunnel(d -> d.state() == TunnelDescriptor.State.OPEN, "dead-forward reopen");
    // web-a < web-b — the deterministic pick lands back on web-a.
    assertThat(healed.backingPod()).isEqualTo("web-a");
    assertThat(healed.localPort()).isEqualTo(port);
    assertEchoes(port, "reopened");
    assertThat(echoesByPod.get("web-a").isAlive()).isTrue();
    assertThat(healed.retargets())
        .anySatisfy(
            e -> {
              assertThat(e.fromPod()).isEqualTo("web-a");
              assertThat(e.toPod()).isEqualTo("web-a");
              assertThat(e.reason()).isEqualTo("ready-set-changed");
            });
  }

  // ---- REQ-207.1: retarget resolution failures -------------------------------------

  @Test
  void degrades_and_rearms_when_no_ready_pod_can_map_the_named_target_port() throws Exception {
    Map<String, String> selector = Map.of("app", "web");
    createService("pf", "web-svc", selector, 80, new IntOrString("http"));
    createPod("pf", "web-a", selector, true);
    // web-b declares no "http" container port — a retarget onto it cannot
    // resolve the service's named targetPort.
    createPod("pf", "web-b", selector, true, "metrics");
    putSlice("pf", "web-svc-x", "web-svc", Map.of("web-a", true, "web-b", false));

    TunnelDescriptor tunnel = service.forward("ctx", "services", "pf", "web-svc", 0, 80);
    int port = tunnel.localPort();
    assertThat(tunnel.backingPod()).isEqualTo("web-a");

    // The only ready endpoint is now a pod that can't map the port. The
    // retarget must NOT die leaving the tunnel OPEN on the stale pod — it
    // goes DEGRADED with a retry armed (containerPort resolution throws).
    putSlice("pf", "web-svc-x", "web-svc", Map.of("web-a", false, "web-b", true));

    TunnelDescriptor degraded =
        awaitTunnel(
            d -> d.state() == TunnelDescriptor.State.DEGRADED,
            "degraded on unmappable named targetPort");
    assertThat(degraded.backingPod()).isEqualTo("web-a");
    assertEchoes(port, "still-on-stale-pod");
    assertThat(degraded.retargets())
        .anySatisfy(
            e -> {
              assertThat(e.fromPod()).isEqualTo("web-a");
              assertThat(e.reason()).isEqualTo("no-usable-pod");
            });

    // The retry is armed: giving web-b the named port heals the tunnel with
    // no further endpoint delta — the service's slice watch doesn't see pod
    // spec changes, so only scheduleRetry can drive this recovery.
    createPod("pf", "web-b", selector, true);

    TunnelDescriptor healed =
        awaitTunnel(
            d -> "web-b".equals(d.backingPod()) && d.state() == TunnelDescriptor.State.OPEN,
            "retry-driven heal once web-b maps the port");
    assertThat(healed.localPort()).isEqualTo(port);
    assertEchoes(port, "via-b");
  }

  @Test
  void retarget_skips_a_ready_pod_that_cannot_map_the_named_target_port() throws Exception {
    Map<String, String> selector = Map.of("app", "web");
    createService("pf", "web-svc", selector, 80, new IntOrString("http"));
    createPod("pf", "web-a", selector, true);
    createPod("pf", "web-b", selector, true, "metrics"); // name-first, can't map "http"
    createPod("pf", "web-c", selector, true);
    putSlice("pf", "web-svc-x", "web-svc", Map.of("web-a", true, "web-b", false, "web-c", false));

    TunnelDescriptor tunnel = service.forward("ctx", "services", "pf", "web-svc", 0, 80);
    assertThat(tunnel.backingPod()).isEqualTo("web-a");

    // web-a drops. The name-first ready pick (web-b) can't map the named
    // targetPort — the retarget must land on the next ready pod that can.
    putSlice("pf", "web-svc-x", "web-svc", Map.of("web-a", false, "web-b", true, "web-c", true));

    TunnelDescriptor retargeted =
        awaitTunnel(
            d -> "web-c".equals(d.backingPod()) && d.state() == TunnelDescriptor.State.OPEN,
            "retarget past unmappable web-b to web-c");
    assertThat(retargeted.localPort()).isEqualTo(tunnel.localPort());
    assertEchoes(retargeted.localPort(), "via-c");
    assertThat(retargeted.retargets())
        .anySatisfy(
            e -> {
              assertThat(e.fromPod()).isEqualTo("web-a");
              assertThat(e.toPod()).isEqualTo("web-c");
              assertThat(e.reason()).isEqualTo("ready-set-changed");
            });
  }

  // ---- untouched legs ------------------------------------------------------------

  @Test
  void pod_tunnel_gets_no_watch_and_reports_its_pod() throws Exception {
    createPod("pf", "p", Map.of("app", "web"), true);

    TunnelDescriptor tunnel = service.forward("ctx", "pods", "pf", "p", 0, 8080);

    assertThat(tunnel.backingPod()).isEqualTo("p");
    assertThat(tunnel.retargets()).isEmpty();
    ClusterSession session =
        connections.session(ConnectionOwnerResolver.LOCAL, "ctx").orElseThrow();
    assertThat(session.informerKeys())
        .as("a pod tunnel demand-starts no endpoint watch")
        .doesNotContain("endpointslices", "endpoints");
  }

  @Test
  void retarget_history_is_bounded() throws Exception {
    Map<String, String> selector = Map.of("app", "web");
    createService("pf", "web-svc", selector, 80, new IntOrString("http"));
    createPod("pf", "web-a", selector, true);
    createPod("pf", "web-b", selector, true);
    putSlice("pf", "web-svc-x", "web-svc", Map.of("web-a", true, "web-b", false));

    TunnelDescriptor tunnel = service.forward("ctx", "services", "pf", "web-svc", 0, 80);
    assertThat(tunnel.backingPod()).isEqualTo("web-a");

    // Churn well past the bound — each flip must land before the next update
    // or the coalesced delta would skip a transition.
    for (int i = 0; i < 25; i++) {
      String to = i % 2 == 0 ? "web-b" : "web-a";
      String from = i % 2 == 0 ? "web-a" : "web-b";
      putSlice("pf", "web-svc-x", "web-svc", Map.of(from, false, to, true));
      awaitTunnel(d -> to.equals(d.backingPod()), "retarget " + i + " to " + to);
    }
    assertThat(sole().retargets())
        .as("history stays bounded at the oldest-first cap")
        .hasSize(PortForwardService.MAX_RETARGET_HISTORY)
        .allSatisfy(e -> assertThat(e.toPod()).isIn("web-a", "web-b"));
  }

  // ---- echo fake -------------------------------------------------------------------

  /**
   * Loopback {@link ServerSocket} that echoes bytes — the stand-in for a
   * Fabric8 {@link LocalPortForward}, tagged with the pod the opener was
   * asked to pipe to so the test can prove which pod a connection lands on.
   */
  private static final class EchoForward implements LocalPortForward {
    final String pod;
    final AtomicInteger accepted = new AtomicInteger();
    private final ServerSocket server;
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private volatile boolean alive = true;

    EchoForward(InetAddress bind, int localPort, String pod) throws IOException {
      this.pod = pod;
      server = new ServerSocket();
      server.bind(new InetSocketAddress(bind, localPort));
      Thread accept = new Thread(this::acceptLoop, "pf-retarget-echo-" + server.getLocalPort());
      accept.setDaemon(true);
      accept.start();
    }

    private void acceptLoop() {
      while (alive) {
        try {
          Socket socket = server.accept();
          accepted.incrementAndGet();
          sockets.add(socket);
          Thread echo =
              new Thread(
                  () -> {
                    try (socket) {
                      socket.getInputStream().transferTo(socket.getOutputStream());
                    } catch (IOException ignored) {
                      // peer went away
                    }
                  },
                  "pf-retarget-pipe-" + server.getLocalPort());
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
