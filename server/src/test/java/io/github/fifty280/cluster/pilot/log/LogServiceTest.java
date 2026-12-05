package io.github.fifty280.cluster.pilot.log;

import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.shutdownQuietly;

import io.github.fifty280.cluster.pilot.cluster.TestClusterSupport;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import io.github.fifty280.cluster.pilot.cluster.model.ProtectionState;
import io.github.fifty280.cluster.pilot.cluster.model.ResourceDelta;
import io.github.fifty280.cluster.pilot.watch.WatchHub;
import io.github.fifty280.cluster.pilot.watch.WsFrames;
import io.github.fifty280.cluster.pilot.watch.WsFrames.Subscription;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodCondition;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.LogWatch;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.fabric8.kubernetes.client.server.mock.KubernetesMixedDispatcher;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.Context;
import io.fabric8.mockwebserver.MockWebServer;
import io.fabric8.mockwebserver.ServerRequest;
import io.fabric8.mockwebserver.ServerResponse;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * REQ-009.3 — unsubscribe-vs-openStream concurrency. {@code openWatch} is a
 * blocking remote open; if the last unsubscribe lands inside that window,
 * {@code LogSession.close()} sweeps an empty stream list and the just-opened
 * {@link LogWatch} would be orphaned — an upstream request and a reader
 * thread parked in {@code readLine()} for the pod's lifetime. The fix must
 * re-check {@code session.closed} after registering the stream and close the
 * watch itself.
 */
class LogServiceTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  private KubernetesMockServer cluster;
  private KubernetesClient client;
  private ClusterConnectionManager connections;
  private WatchHub hub;

  @BeforeEach
  void setUp() {
    // Mixed dispatcher like LogServiceIT: CRUD persists pods; explicit
    // expectations are still available if a test needs them.
    Map<ServerRequest, Queue<ServerResponse>> responses = new LinkedHashMap<>();
    cluster =
        new KubernetesMockServer(
            new Context(),
            new MockWebServer(),
            responses,
            new KubernetesMixedDispatcher(responses),
            false);
    cluster.init();
    client = cluster.createClient();
    connections = mock(ClusterConnectionManager.class);
    hub = mock(WatchHub.class);
  }

  @AfterEach
  void tearDown() {
    client.close();
    shutdownQuietly(cluster);
  }

  private static Pod readyPod(String ns, String name) {
    Pod pod =
        new PodBuilder()
            .withNewMetadata()
            .withName(name)
            .withNamespace(ns)
            .endMetadata()
            .withNewSpec()
            .addNewContainer()
            .withName("app")
            .withImage("img")
            .endContainer()
            .endSpec()
            .build();
    var status = new io.fabric8.kubernetes.api.model.PodStatus();
    var ready = new PodCondition();
    ready.setType("Ready");
    ready.setStatus("True");
    status.setConditions(List.of(ready));
    pod.setStatus(status);
    return pod;
  }

  @Test
  void unsubscribe_during_watch_open_closes_the_just_opened_watch() throws Exception {
    String ns = "race";
    client.pods().inNamespace(ns).resource(readyPod(ns, "p")).create();
    ClusterSession clusterSession = new ClusterSession("ctx", ProtectionState.OPEN, client);
    when(connections.session(ConnectionOwnerResolver.LOCAL, "ctx"))
        .thenReturn(Optional.of(clusterSession));

    // A watch whose log body never arrives — a leaked reader would park in
    // readLine() forever, mirroring a follow=true stream that never EOFs.
    PipedOutputStream writer = new PipedOutputStream();
    PipedInputStream neverEof = new PipedInputStream(writer);
    LogWatch watch = mock(LogWatch.class);
    when(watch.getOutput()).thenReturn(neverEof);
    // watch.close() aborts the upstream request — the reader sees EOF. (Only
    // closing the write end wakes a reader parked in PipedInputStream.read.)
    doAnswer(
            invocation -> {
              writer.close();
              return null;
            })
        .when(watch)
        .close();

    // Latches park the stream-open thread inside openWatch — the exact
    // window between the blocking remote open and streams.add(stream).
    CountDownLatch openInFlight = new CountDownLatch(1);
    CountDownLatch finishOpen = new CountDownLatch(1);
    LogService service =
        new LogService(connections, new WorkloadPodResolver(), hub) {
          @Override
          LogWatch openWatch(PodResource podResource, String container, int tail) {
            openInFlight.countDown();
            try {
              finishOpen.await(TestClusterSupport.timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return watch;
          }
        };
    try {
      Subscription sub =
          new Subscription(
              WsFrames.CHANNEL_LOGS, "ctx", ns, null,
              Map.of("source", "pods", "name", "p"));
      service.retain(ConnectionOwnerResolver.LOCAL, sub);
      assertThat(openInFlight.await(TestClusterSupport.timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS))
          .as("starter reached the blocking watch open")
          .isTrue();

      // The last unsubscribe lands while the open is in flight: close() sees
      // an empty stream list and must not lose this stream.
      service.release(ConnectionOwnerResolver.LOCAL, sub);
      assertThat(service.subscriptionCount()).isZero();
      finishOpen.countDown();

      await(
          "no leaked upstream stream",
          Duration.ofSeconds(5),
          () -> service.openStreamCount() == 0);
      verify(watch, timeout(5000).times(1)).close();
    } finally {
      finishOpen.countDown();
      writer.close(); // unblock any leaked reader so it can exit
      service.destroy();
    }
  }

  /**
   * FIX-ws-suite-interference — a wedged {@code watchLog()} open must not
   * stall the single-threaded subscription starter and silence every later
   * {@code logs} subscription. Before the fix the blocking remote open ran
   * inline on the starter; a follow GET that never answers (e.g. the owning
   * connection's client was closed mid-open by {@code disconnect}) parked it
   * forever — subscribe acks still flowed (the hub path) but no session ever
   * started, so no line or notice frame was ever produced.
   */
  @Test
  void a_stuck_watch_open_does_not_wedge_later_subscriptions() throws Exception {
    client.pods().inNamespace("stuck").resource(readyPod("stuck", "p")).create();
    client.pods().inNamespace("ok").resource(readyPod("ok", "p")).create();
    ClusterSession clusterSession = new ClusterSession("ctx", ProtectionState.OPEN, client);
    when(connections.session(ConnectionOwnerResolver.LOCAL, "ctx"))
        .thenReturn(Optional.of(clusterSession));

    PipedOutputStream writer = new PipedOutputStream();
    PipedInputStream neverEof = new PipedInputStream(writer);
    LogWatch watch = mock(LogWatch.class);
    when(watch.getOutput()).thenReturn(neverEof);
    doAnswer(
            invocation -> {
              writer.close();
              return null;
            })
        .when(watch)
        .close();

    // Whichever subscription reaches openWatch first (the "stuck" one)
    // parks inside it; the other returns normally — starts and opens run on
    // the readers pool, so the assertions below hold whichever arrives
    // first (the first latch makes the parked invocation deterministic).
    CountDownLatch stuckOpenInFlight = new CountDownLatch(1);
    CountDownLatch finishStuckOpen = new CountDownLatch(1);
    java.util.concurrent.atomic.AtomicBoolean first = new java.util.concurrent.atomic.AtomicBoolean(true);
    LogService service =
        new LogService(connections, new WorkloadPodResolver(), hub) {
          @Override
          LogWatch openWatch(PodResource podResource, String container, int tail) {
            if (first.compareAndSet(true, false)) {
              stuckOpenInFlight.countDown();
              try {
                // Park until the test releases — a follow GET that never
                // answers must stay blocked for the duration, not recover on
                // its own after a timeout.
                finishStuckOpen.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
            return watch;
          }
        };
    try {
      Subscription stuckSub =
          new Subscription(
              WsFrames.CHANNEL_LOGS, "ctx", "stuck", null,
              Map.of("source", "pods", "name", "p"));
      Subscription okSub =
          new Subscription(
              WsFrames.CHANNEL_LOGS, "ctx", "ok", null,
              Map.of("source", "pods", "name", "p"));

      service.retain(ConnectionOwnerResolver.LOCAL, stuckSub);
      assertThat(stuckOpenInFlight.await(TestClusterSupport.timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS))
          .as("the stuck subscription reached its blocking watch open")
          .isTrue();

      service.retain(ConnectionOwnerResolver.LOCAL, okSub);
      // The wedged open must be confined to its own stream: the later
      // subscription still resolves and opens its pod stream.
      await(
          "later subscription opens its stream despite the stuck open",
          TIMEOUT,
          () -> service.openStreamCount() == 1);
      await(
          "exactly one stream opened",
          Duration.ofSeconds(1),
          () -> service.streamsOpenedTotal() == 1);
    } finally {
      finishStuckOpen.countDown();
      writer.close(); // unblock any parked reader so it can exit
      service.destroy();
    }
  }

  /**
   * FIX-review important-1 — a workload-source {@code release()} that
   * lands before {@code start()} attaches its pod-membership listener
   * must not leak it: {@code close()} detaches only when {@code
   * membershipDetach} is already visible, so the attach path itself has
   * to re-check {@code session.closed} and back the listener out.
   */
  @Test
  void release_before_workload_start_attaches_no_delta_listener() throws Exception {
    String ns = "early-release";
    CountDownLatch lookupInFlight = new CountDownLatch(1);
    CountDownLatch finishLookup = new CountDownLatch(1);
    CountDownLatch attachAttempted = new CountDownLatch(1);
    // Spy the attach itself so the test can wait until start() has run
    // past the listener-attach point before asserting it is gone.
    ClusterSession clusterSession =
        new ClusterSession("ctx", ProtectionState.OPEN, client) {
          @Override
          public Runnable addDeltaListener(
              String kind, java.util.function.Consumer<ResourceDelta> listener) {
            Runnable detach = super.addDeltaListener(kind, listener);
            attachAttempted.countDown();
            return detach;
          }
        };
    // Park the session lookup so release() runs entirely before start()
    // reaches the delta-listener attach.
    when(connections.session(ConnectionOwnerResolver.LOCAL, "ctx"))
        .thenAnswer(
            invocation -> {
              lookupInFlight.countDown();
              finishLookup.await(TestClusterSupport.timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS);
              return Optional.of(clusterSession);
            });

    LogService service = new LogService(connections, new WorkloadPodResolver(), hub);
    try {
      Subscription sub =
          new Subscription(
              WsFrames.CHANNEL_LOGS, "ctx", ns, null,
              Map.of("source", "deployments", "name", "web"));
      service.retain(ConnectionOwnerResolver.LOCAL, sub);
      assertThat(lookupInFlight.await(TestClusterSupport.timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS))
          .as("starter parked in the session lookup, before the listener attach")
          .isTrue();

      // The last unsubscribe lands before start() ever attaches: close()
      // sees a null detach handle and must not lose the later attach.
      service.release(ConnectionOwnerResolver.LOCAL, sub);
      assertThat(service.subscriptionCount()).isZero();
      finishLookup.countDown();

      assertThat(attachAttempted.await(TestClusterSupport.timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS))
          .as("start() ran to its listener attach")
          .isTrue();
      await(
          "no pod-membership listener leaked onto a dead session",
          Duration.ofSeconds(5),
          () -> !clusterSession.hasDeltaListeners("pods"));
    } finally {
      finishLookup.countDown();
      service.destroy();
      clusterSession.close();
    }
  }

  @Test
  void unsubscribe_after_open_still_closes_the_watch() throws Exception {
    String ns = "normal";
    client.pods().inNamespace(ns).resource(readyPod(ns, "p")).create();
    ClusterSession clusterSession = new ClusterSession("ctx", ProtectionState.OPEN, client);
    when(connections.session(ConnectionOwnerResolver.LOCAL, "ctx"))
        .thenReturn(Optional.of(clusterSession));

    PipedOutputStream writer = new PipedOutputStream();
    PipedInputStream neverEof = new PipedInputStream(writer);
    LogWatch watch = mock(LogWatch.class);
    when(watch.getOutput()).thenReturn(neverEof);
    doAnswer(
            invocation -> {
              writer.close();
              return null;
            })
        .when(watch)
        .close();

    LogService service =
        new LogService(connections, new WorkloadPodResolver(), hub) {
          @Override
          LogWatch openWatch(PodResource podResource, String container, int tail) {
            return watch;
          }
        };
    try {
      Subscription sub =
          new Subscription(
              WsFrames.CHANNEL_LOGS, "ctx", ns, null,
              Map.of("source", "pods", "name", "p"));
      service.retain(ConnectionOwnerResolver.LOCAL, sub);
      await("stream opened", TIMEOUT, () -> service.openStreamCount() == 1);

      service.release(ConnectionOwnerResolver.LOCAL, sub);
      await("stream reader exited", TIMEOUT, () -> service.openStreamCount() == 0);
      verify(watch, timeout(5000).times(1)).close();
    } finally {
      writer.close();
      service.destroy();
    }
  }
}
