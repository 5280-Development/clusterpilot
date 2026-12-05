package io.github.fifty280.cluster.pilot.cluster;

import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.timeout;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.await;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.shutdownQuietly;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.sourceOf;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.startMockServer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.fifty280.cluster.pilot.cluster.model.ClusterConnection;
import io.github.fifty280.cluster.pilot.cluster.model.ClusterConnection.Status;
import io.github.fifty280.cluster.pilot.cluster.model.ConnectRequest;
import io.github.fifty280.cluster.pilot.cluster.model.ConnectionEvent;
import io.github.fifty280.cluster.pilot.cluster.model.ProtectionState;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import io.fabric8.kubernetes.client.informers.SharedInformerFactory;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Regression tests for the two concurrency defects found in
 * REVIEW-cluster-connections:
 *
 * <ol>
 *   <li>{@code ClusterSession.informer()} could start an informer on the
 *       doomed client mid-{@code attachClient} swap → permanently stale cache.
 *   <li>{@code ClusterConnectionManager.connect()} could publish CONNECTED for
 *       a connection a concurrent {@code disconnect()} already removed and
 *       closed.
 * </ol>
 *
 * Both tests coordinate the interleaving deterministically with latches
 * (a stop-gated informer proxy / a start-gated scheduler proxy) instead of
 * relying on unlucky thread scheduling. A third test covers the minor
 * finding that {@code attemptReconnect} must tolerate unexpected failures
 * instead of wedging the connection in RECONNECTING.
 */
class ClusterLifecycleRaceIT {

  private static final Duration TIMEOUT = Duration.ofSeconds(15);

  private KubernetesMockServer server;
  private KubernetesClient adminClient;
  private ExecutorService executor;

  @BeforeEach
  void setUp() {
    server = startMockServer();
    adminClient = server.createClient();
    executor = Executors.newCachedThreadPool();
  }

  @AfterEach
  void tearDown() {
    executor.shutdownNow();
    adminClient.close();
    shutdownQuietly(server);
  }

  // ---- finding 1: informer() racing attachClient -----------------------------

  /**
   * The swap parks inside the second informer's {@code stop()} — after the
   * first watch's informer was nulled but before {@code client = newClient} is
   * written. A reader calling {@code informer()} for the already-stopped kind
   * in that window must end up on the post-swap client, never the doomed one.
   */
  @Test
  void informerStartedDuringAttachBindsToNewClient() throws Exception {
    BlockingInformerSource oldClient = new BlockingInformerSource(server.createClient());
    ClusterSession session =
        new ClusterSession("race", ProtectionState.OPEN, oldClient.proxy());
    KubernetesClient newClient = server.createClient();
    try {
      // Two registered kinds: attach stops them one watch lock at a time.
      await("configmap informer sync", TIMEOUT,
          session.informer(ConfigMap.class)::hasSynced);
      await("secret informer sync", TIMEOUT,
          session.informer(Secret.class)::hasSynced);

      Thread attach = new Thread(() -> session.attachClient(newClient), "attach");
      attach.start();

      // attach() is parked inside the FIRST informer's stop() — release it so
      // it parks again in the SECOND informer's stop(). At that point the
      // first watch's informer is null and `client` is still the old client.
      InformerRecord firstStopped = oldClient.awaitStopped(0);
      firstStopped.releaseStop();
      InformerRecord secondStopped = oldClient.awaitStopped(1);

      // A reader racing in for the already-stopped kind.
      Class<? extends HasMetadata> racyType = firstStopped.type;
      Future<SharedIndexInformer<? extends HasMetadata>> readerCall =
          executor.submit(() -> session.informer(racyType));

      // Bounded window for the reader to reach informer creation: on the
      // broken code it builds one on the doomed client right now; on the
      // fixed code it is serialized behind the swap on lifecycleLock and
      // never creates one.
      oldClient.awaitCreatedQuietly(3, Duration.ofSeconds(3));
      secondStopped.releaseStop();

      attach.join(TIMEOUT.toMillis());
      assertThat(attach.getState()).isEqualTo(Thread.State.TERMINATED);
      SharedIndexInformer<? extends HasMetadata> surviving =
          readerCall.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);

      SharedIndexInformer<? extends HasMetadata> current = session.informer(racyType);
      assertThat(current).isSameAs(surviving);
      assertThat(oldClient.wasBoundToDoomedClient(current))
          .as("the surviving informer must not be bound to the pre-swap client")
          .isFalse();

      // And the watch is actually live: a post-swap write reaches the cache.
      createResource(racyType, "post-swap");
      await(
          "post-swap write reaches the resynced cache",
          TIMEOUT,
          () -> cacheHas(session, racyType, "post-swap"));
    } finally {
      oldClient.releaseAllStops();
      session.close();
      newClient.close();
    }
  }

  // ---- finding 2: disconnect() racing connect() -------------------------------

  /**
   * The connect thread parks inside the health-check scheduling call — after
   * {@code connections.put} but before the CONNECTED transition. The
   * concurrent disconnect must win: no CONNECTED event may be published for
   * the already-removed session and the returned DTO must not claim CONNECTED.
   */
  @Test
  void disconnectDuringConnectCannotPublishConnectedForDeadSession() throws Exception {
    CountDownLatch healthCheckReached = new CountDownLatch(1);
    CountDownLatch releaseHealthCheck = new CountDownLatch(1);
    ScheduledExecutorService realScheduler = Executors.newScheduledThreadPool(1);
    ScheduledExecutorService gatedScheduler =
        gatedScheduler(realScheduler, healthCheckReached, releaseHealthCheck);
    ClusterConnectionManager manager =
        new ClusterConnectionManager(
            sourceOf(Map.of("ctx", server.url("/"))),
            Duration.ofMinutes(5),
            Duration.ofMillis(50),
            Duration.ofMillis(100),
            gatedScheduler);

    List<ConnectionEvent> events = new CopyOnWriteArrayList<>();
    AtomicBoolean connectedPublishedForUnmapped = new AtomicBoolean();
    manager.addConnectionListener(
        event -> {
          events.add(event);
          if (event.status() == Status.CONNECTED
              && manager.session(event.context()).isEmpty()) {
            connectedPublishedForUnmapped.set(true);
          }
        });

    try {
      Future<ClusterConnection> connectCall =
          executor.submit(() -> manager.connect(new ConnectRequest("ctx", ProtectionState.OPEN)));
      // The connection is registered but the CONNECTED transition is still
      // blocked inside the gated scheduler.
      assertThat(healthCheckReached.await(timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS))
          .as("connect parked between registration and CONNECTED transition")
          .isTrue();

      Thread disconnect = new Thread(() -> manager.disconnect("ctx"), "disconnect");
      disconnect.start();
      // Wait until disconnect is serialized inside the connection/session
      // monitors — its removal and DISCONNECTED mutation are in flight before
      // connect is allowed to finish.
      await(
          "disconnect parked inside the connection monitors",
          TIMEOUT,
          () -> disconnect.getState() == Thread.State.BLOCKED);
      releaseHealthCheck.countDown();

      ClusterConnection result =
          connectCall.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
      disconnect.join(TIMEOUT.toMillis());
      assertThat(disconnect.getState()).isEqualTo(Thread.State.TERMINATED);

      assertThat(result.status())
          .as("connect must not return CONNECTED for a session disconnect already closed")
          .isEqualTo(Status.DISCONNECTED);
      assertThat(connectedPublishedForUnmapped)
          .as("no CONNECTED event may be published once the connection is unmapped")
          .isFalse();
      assertThat(events)
          .extracting(ConnectionEvent::status)
          .containsExactly(Status.DISCONNECTED);
      assertThat(manager.connections()).isEmpty();
    } finally {
      releaseHealthCheck.countDown();
      manager.destroy();
      realScheduler.shutdownNow();
    }
  }

  // ---- minor: attemptReconnect must tolerate unexpected failures --------------

  /**
   * While the connection is in RECONNECTING, make the next health-check
   * scheduling call throw {@link java.util.concurrent.RejectedExecutionException}
   * — an unexpected {@code RuntimeException} out of {@code startHealthCheck}.
   * The failed attempt must close out and reschedule, not propagate out of
   * the scheduled task and wedge the connection in RECONNECTING forever.
   */
  @Test
  void reconnectRetriesSurviveUnexpectedAttemptFailure() throws Exception {
    TcpProxy proxy = new TcpProxy("127.0.0.1", server.getPort());
    AtomicBoolean rejectHealthChecks = new AtomicBoolean();
    ScheduledExecutorService realScheduler = Executors.newScheduledThreadPool(2);
    ScheduledExecutorService flakyScheduler =
        (ScheduledExecutorService)
            Proxy.newProxyInstance(
                ClusterLifecycleRaceIT.class.getClassLoader(),
                new Class<?>[] {ScheduledExecutorService.class},
                (p, method, args) -> {
                  if ("scheduleWithFixedDelay".equals(method.getName())
                      && rejectHealthChecks.getAndSet(false)) {
                    throw new java.util.concurrent.RejectedExecutionException(
                        "injected scheduler failure");
                  }
                  return invokeDelegate(method, realScheduler, args);
                });
    ClusterConnectionManager manager =
        new ClusterConnectionManager(
            sourceOf(Map.of("ctx", proxy.url())),
            Duration.ofMillis(50),
            Duration.ofMillis(50),
            Duration.ofMillis(200),
            flakyScheduler);
    LinkedBlockingQueue<ConnectionEvent> events = new LinkedBlockingQueue<>();
    manager.addConnectionListener(events::add);

    try {
      manager.connect(new ConnectRequest("ctx", ProtectionState.OPEN));
      assertThat(pollEvent(events, "CONNECTED").status()).isEqualTo(Status.CONNECTED);

      proxy.kill();
      assertThat(pollEvent(events, "DISCONNECTED").status())
          .isEqualTo(Status.DISCONNECTED);
      assertThat(pollEvent(events, "RECONNECTING").status())
          .isEqualTo(Status.RECONNECTING);

      // The next attempt that gets as far as restarting the health check dies
      // with an unexpected RuntimeException mid-transition.
      rejectHealthChecks.set(true);
      proxy.restore();

      assertThat(pollEvent(events, "re-CONNECTED after the injected failure").status())
          .isEqualTo(Status.CONNECTED);
      assertThat(manager.connections().get(0).status()).isEqualTo(Status.CONNECTED);
    } finally {
      manager.destroy();
      proxy.close();
      realScheduler.shutdownNow();
    }
  }

  // ---- helpers ----------------------------------------------------------------

  private void createResource(Class<? extends HasMetadata> type, String name) {
    HasMetadata resource;
    if (type == ConfigMap.class) {
      resource =
          new ConfigMapBuilder()
              .withNewMetadata()
              .withName(name)
              .withNamespace("team-a")
              .endMetadata()
              .build();
    } else if (type == Secret.class) {
      resource =
          new SecretBuilder()
              .withNewMetadata()
              .withName(name)
              .withNamespace("team-a")
              .endMetadata()
              .build();
    } else {
      throw new IllegalArgumentException("unsupported test type " + type);
    }
    adminClient.resource(resource).inNamespace("team-a").create();
  }

  private boolean cacheHas(
      ClusterSession session, Class<? extends HasMetadata> type, String name) {
    return session.list(type).stream()
        .anyMatch(item -> name.equals(item.getMetadata().getName()));
  }

  private ConnectionEvent pollEvent(
      LinkedBlockingQueue<ConnectionEvent> events, String description)
      throws InterruptedException {
    ConnectionEvent event = events.poll(timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS);
    assertThat(event).as("expected event: %s", description).isNotNull();
    return event;
  }

  /**
   * A {@link ScheduledExecutorService} proxy whose
   * {@code scheduleWithFixedDelay} counts down {@code reached} and then parks
   * until {@code release} opens — used to hold {@code connect()} between
   * registration and the CONNECTED transition.
   */
  private static ScheduledExecutorService gatedScheduler(
      ScheduledExecutorService real, CountDownLatch reached, CountDownLatch release) {
    return (ScheduledExecutorService)
        Proxy.newProxyInstance(
            ClusterLifecycleRaceIT.class.getClassLoader(),
            new Class<?>[] {ScheduledExecutorService.class},
            (proxy, method, args) -> {
              if ("scheduleWithFixedDelay".equals(method.getName())) {
                reached.countDown();
                try {
                  release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              }
              return invokeDelegate(method, real, args);
            });
  }

  private static Object invokeDelegate(Method method, Object target, Object[] args)
      throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
  }

  /** One informer created through a {@link BlockingInformerSource}. */
  private static final class InformerRecord {
    final Class<? extends HasMetadata> type;
    final CountDownLatch stopEntered = new CountDownLatch(1);
    private final CountDownLatch stopGate = new CountDownLatch(1);
    volatile SharedIndexInformer<?> informer;

    @SuppressWarnings("unchecked")
    InformerRecord(Class<?> type) {
      this.type = (Class<? extends HasMetadata>) type;
    }

    void releaseStop() {
      stopGate.countDown();
    }
  }

  /**
   * A {@link KubernetesClient} proxy whose informer factory wraps every
   * created informer so that {@code stop()} announces itself and then blocks
   * on a per-informer gate. That lets a test freeze {@code attachClient}
   * deterministically at a chosen stop() in its first loop — after an earlier
   * watch's informer was nulled but before the client reference is swapped.
   */
  private static final class BlockingInformerSource implements InvocationHandler {

    private final KubernetesClient delegate;
    private final List<InformerRecord> created = new CopyOnWriteArrayList<>();
    private final List<InformerRecord> stopped = new CopyOnWriteArrayList<>();

    BlockingInformerSource(KubernetesClient delegate) {
      this.delegate = delegate;
    }

    KubernetesClient proxy() {
      return (KubernetesClient)
          Proxy.newProxyInstance(
              ClusterLifecycleRaceIT.class.getClassLoader(),
              new Class<?>[] {KubernetesClient.class},
              this);
    }

    /** Identity check — informer proxies delegate {@code equals}. */
    boolean wasBoundToDoomedClient(Object informer) {
      return created.stream().anyMatch(r -> r.informer == informer);
    }

    InformerRecord awaitStopped(int index) {
      await(
          "informer #" + index + " stop() entered",
          TIMEOUT,
          () -> stopped.size() > index);
      return stopped.get(index);
    }

    /** Bounded, non-failing wait — the fixed code never creates informer #n. */
    void awaitCreatedQuietly(int count, Duration timeout) {
      long deadline = System.nanoTime() + timeout.toNanos();
      while (created.size() < count && System.nanoTime() < deadline) {
        try {
          Thread.sleep(10);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }

    void releaseAllStops() {
      created.forEach(InformerRecord::releaseStop);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args)
        throws Throwable {
      if ("informers".equals(method.getName()) && method.getParameterCount() == 0) {
        return wrapFactory(delegate.informers());
      }
      return invokeDelegate(method, delegate, args);
    }

    private SharedInformerFactory wrapFactory(SharedInformerFactory real) {
      return (SharedInformerFactory)
          Proxy.newProxyInstance(
              ClusterLifecycleRaceIT.class.getClassLoader(),
              new Class<?>[] {SharedInformerFactory.class},
              (proxy, method, args) -> {
                if ("sharedIndexInformerFor".equals(method.getName())
                    && args != null
                    && args.length > 0
                    && args[0] instanceof Class) {
                  SharedIndexInformer<?> informer =
                      (SharedIndexInformer<?>) invokeDelegate(method, real, args);
                  InformerRecord record = new InformerRecord((Class<?>) args[0]);
                  record.informer = wrapInformer(informer, record);
                  created.add(record);
                  return record.informer;
                }
                return invokeDelegate(method, real, args);
              });
    }

    private SharedIndexInformer<?> wrapInformer(
        SharedIndexInformer<?> real, InformerRecord record) {
      return (SharedIndexInformer<?>)
          Proxy.newProxyInstance(
              ClusterLifecycleRaceIT.class.getClassLoader(),
              new Class<?>[] {SharedIndexInformer.class},
              (proxy, method, args) -> {
                if ("stop".equals(method.getName()) && method.getParameterCount() == 0) {
                  stopped.add(record);
                  record.stopEntered.countDown();
                  try {
                    // Bounded so a missed release can never hang teardown.
                    record.stopGate.await(30, TimeUnit.SECONDS);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                }
                return invokeDelegate(method, real, args);
              });
    }
  }
}
