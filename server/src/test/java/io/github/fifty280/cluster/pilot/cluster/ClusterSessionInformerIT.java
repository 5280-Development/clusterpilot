package io.github.fifty280.cluster.pilot.cluster;

import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.await;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.shutdownQuietly;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.kubeconfigYaml;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.startMockServer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.fifty280.cluster.pilot.cluster.model.ProtectionState;
import io.github.fifty280.cluster.pilot.cluster.model.ResourceDelta;
import io.github.fifty280.cluster.pilot.crd.CrdFixtures;
import io.github.fifty280.cluster.pilot.resource.KindRegistry;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.internal.KubeConfigUtils;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import io.fabric8.kubernetes.client.server.mock.KubernetesCrudDispatcher;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.Context;
import io.fabric8.mockwebserver.MockWebServer;
import io.fabric8.mockwebserver.http.MockResponse;
import io.fabric8.mockwebserver.http.RecordedRequest;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * REQ-002.3 — a shared informer keeps the session cache current from watch
 * events: add/update/delete are reflected without issuing another list call,
 * and {@code addDeltaListener} subscribers see every delta.
 */
class ClusterSessionInformerIT {

  private static final Duration TIMEOUT = Duration.ofSeconds(15);

  private KubernetesMockServer server;
  private KubernetesClient adminClient;
  private ClusterSession session;
  private final List<ResourceDelta> deltas = new CopyOnWriteArrayList<>();

  /** Every request the mock received, drained in the background. */
  private final ConcurrentLinkedQueue<RecordedRequest> requests =
      new ConcurrentLinkedQueue<>();
  private Thread requestDrainer;

  @BeforeEach
  void setUp() {
    server = startMockServer();
    adminClient = server.createClient();
    session = new ClusterSession("ctx", ProtectionState.OPEN, server.createClient());
    session.addDeltaListener("configmaps", deltas::add);
    requestDrainer = new Thread(this::drainRequests, "request-drainer");
    requestDrainer.setDaemon(true);
    requestDrainer.start();
  }

  @AfterEach
  void tearDown() {
    session.close();
    adminClient.close();
    shutdownQuietly(server);
  }

  private void drainRequests() {
    try {
      while (true) {
        // takeRequest returns null on timeout — skip it instead of dying on
        // ConcurrentLinkedQueue.add(null), which would silently stop recording.
        RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
        if (request != null) {
          requests.add(request);
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private long configMapListCalls() {
    return requests.stream()
        .filter(
            r ->
                "GET".equalsIgnoreCase(r.getMethod())
                    && r.getPath() != null
                    && r.getPath().startsWith("/api/v1/configmaps")
                    && !r.getPath().contains("watch=true"))
        .count();
  }

  @Test
  void watchDeltasKeepCacheCurrentWithoutRelist() {
    SharedIndexInformer<ConfigMap> informer = session.informer(ConfigMap.class);
    await("informer initial sync", Duration.ofSeconds(10), informer::hasSynced);
    assertThat(session.list(ConfigMap.class)).isEmpty();

    long listsAfterSync = configMapListCalls();
    assertThat(listsAfterSync)
        .as("exactly one initial LIST establishes the cache")
        .isEqualTo(1);

    // ADD
    adminClient
        .configMaps()
        .inNamespace("team-a")
        .resource(
            new ConfigMapBuilder()
                .withNewMetadata()
                .withName("settings")
                .withNamespace("team-a")
                .endMetadata()
                .addToData("k", "v1")
                .build())
        .create();
    await(
        "cache reflects ADD",
        Duration.ofSeconds(10),
        () -> session.list(ConfigMap.class).size() == 1);
    assertThat(session.list(ConfigMap.class).get(0).getData()).containsEntry("k", "v1");

    // UPDATE
    ConfigMap updated =
        new ConfigMapBuilder()
            .withNewMetadata()
            .withName("settings")
            .withNamespace("team-a")
            .endMetadata()
            .addToData("k", "v2")
            .build();
    adminClient.configMaps().inNamespace("team-a").resource(updated).update();
    await(
        "cache reflects UPDATE",
        Duration.ofSeconds(10),
        () ->
            session.list(ConfigMap.class).stream()
                .anyMatch(cm -> "v2".equals(cm.getData().get("k"))));

    // DELETE
    adminClient.configMaps().inNamespace("team-a").withName("settings").delete();
    await(
        "cache reflects DELETE",
        Duration.ofSeconds(10),
        () -> session.list(ConfigMap.class).isEmpty());

    // Gate: everything above arrived over the watch — no second LIST.
    assertThat(configMapListCalls())
        .as("no re-list issued after the initial sync")
        .isEqualTo(listsAfterSync);

    // The store empties before the DELETE delta reaches listeners — wait
    // for the listener side, not just the cache side.
    await("deltas observed ADD/UPDATE/DELETE", Duration.ofSeconds(10), () -> deltas.size() == 3);
    assertThat(deltas)
        .extracting(ResourceDelta::type)
        .containsExactly(
            ResourceDelta.Type.ADD, ResourceDelta.Type.UPDATE, ResourceDelta.Type.DELETE);
    assertThat(deltas)
        .allSatisfy(
            d -> {
              assertThat(d.kind()).isEqualTo("configmaps");
              assertThat(d.name()).isEqualTo("settings");
              assertThat(d.namespace()).isEqualTo("team-a");
              assertThat(d.payload()).isNotNull();
            });
  }

  @Test
  void informerRacingDropInformerCannotOrphanInformer() throws Exception {
    // FIX-review-crd-discovery I3 — informer(rdc) resolves its KindWatch via
    // computeIfAbsent outside lifecycleLock. If dropInformer runs between the
    // lookup and the start, the broken code started an informer on a watch
    // already unmapped: untracked, unstoppable, firing deltas forever.
    adminClient
        .apiextensions()
        .v1()
        .customResourceDefinitions()
        .resource(CrdFixtures.widgetCrd())
        .create();
    ResourceDefinitionContext rdc = KindRegistry.rdcFor(CrdFixtures.widgetCrd());
    String wireKind = "widgets.example.com";

    List<ResourceDelta> leaked = new CopyOnWriteArrayList<>();
    session.addDeltaListener(wireKind, leaked::add);

    for (int i = 0; i < 50; i++) {
      CountDownLatch go = new CountDownLatch(1);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread racer =
          new Thread(
              () -> {
                try {
                  go.await();
                  session.informer(rdc);
                } catch (Throwable t) {
                  failure.set(t);
                }
              },
              "informer-racer-" + i);
      Thread dropper =
          new Thread(
              () -> {
                try {
                  go.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                session.dropInformer(wireKind);
              },
              "informer-dropper-" + i);
      racer.start();
      dropper.start();
      go.countDown();
      racer.join(TIMEOUT.toMillis());
      dropper.join(TIMEOUT.toMillis());
      assertThat(racer.isAlive()).as("informer() did not return").isFalse();
      assertThat(failure.get()).as("informer() threw mid-race").isNull();
    }
    // Whatever the last racer left mapped, this drop returns to a clean state.
    session.dropInformer(wireKind);
    leaked.clear();

    // A leaked informer is still watching — a new CR fires a delta for a kind
    // that was dropped. On the fixed code nothing is left to fire.
    adminClient
        .genericKubernetesResources(rdc)
        .inNamespace("default")
        .resource(CrdFixtures.widgetCr("orphan-probe", "default"))
        .create();
    Thread.sleep(600);
    assertThat(leaked).as("no informer may outlive the final dropInformer").isEmpty();
  }

  @Test
  void dynamicInformerStartDoesNotBlockOnInitialList() throws Exception {
    // FIX-review-crd-discovery I4 — informer.run() blocks until the initial
    // LIST round-trips while the caller holds lifecycleLock; a hung endpoint
    // must not stall the informer() call. The fixed code starts async like
    // the static path.
    ServerSocket blackHole = new ServerSocket(0);
    List<Socket> held = new CopyOnWriteArrayList<>();
    Thread acceptor =
        new Thread(
            () -> {
              try {
                while (true) {
                  held.add(blackHole.accept()); // accept, never answer
                }
              } catch (IOException ignored) {
                // listener closed — exit
              }
            },
            "black-hole-acceptor");
    acceptor.setDaemon(true);
    acceptor.start();

    KubernetesClient hungClient =
        new KubernetesClientBuilder()
            .withConfig(configFromKubeconfig("hung", "http://127.0.0.1:" + blackHole.getLocalPort()))
            .build();
    ClusterSession hung = new ClusterSession("hung", ProtectionState.OPEN, hungClient);
    try {
      CompletableFuture<SharedIndexInformer<GenericKubernetesResource>> call =
          CompletableFuture.supplyAsync(
              () -> hung.informer(KindRegistry.rdcFor(CrdFixtures.widgetCrd())));
      // run() blocks inside waitUntilReady on the hung LIST — this times out
      // on the broken code and returns instantly once start() is async.
      assertThat(call.get(5, TimeUnit.SECONDS)).isNotNull();
    } finally {
      // close() on the buggy code would park on lifecycleLock (held by the
      // blocked run()) — close on a daemon thread and bound the wait.
      Thread closer = new Thread(hung::close, "hung-session-close");
      closer.setDaemon(true);
      closer.start();
      closer.join(2000);
      hungClient.close();
      for (Socket socket : held) {
        try {
          socket.close();
        } catch (IOException ignored) {
        }
      }
      blackHole.close();
    }
  }

  @Test
  void dropInformerLeavesStaticWatchesUntouched() {
    // FIX-review-crd-discovery minor 2 — dropInformer exists to tear down
    // CRD-described watches; a bare static plural must not kill the shared
    // core-kind informer.
    SharedIndexInformer<ConfigMap> informer = session.informer(ConfigMap.class);
    await("static informer sync", Duration.ofSeconds(10), informer::hasSynced);

    session.dropInformer("configmaps");

    assertThat(session.informer(ConfigMap.class))
        .as("static watch must survive dropInformer — same informer, still running")
        .isSameAs(informer);
  }

  @Test
  void poisonedWatchEventRetriesInsteadOfKillingInformer() throws Exception {
    // A watch event the deserializer can't map — an object-shaped
    // resourceVersion — fails fabric8's strict ConfigMap conversion on both
    // passes, so the watch manager closes with a WatcherException and keeps
    // replaying the same event on each reconnect until its reconnect limit
    // ends the watch. Fabric8's default informer ExceptionHandler then stops
    // the reflector permanently: every later event silently drops until the
    // session reconnects. The session must instead keep retrying
    // (relist + rewatch) so deltas resume once the stream is healthy.
    AtomicBoolean poison = new AtomicBoolean(true);
    KubernetesCrudDispatcher dispatcher =
        new KubernetesCrudDispatcher() {
          @Override
          public MockResponse dispatch(RecordedRequest request) {
            String path = request.getPath();
            if (poison.get()
                && path != null
                && path.startsWith("/api/v1/configmaps")
                && path.contains("watch=true")) {
              return new MockResponse()
                  .setResponseCode(200)
                  .setChunkedBody(
                      "{\"type\":\"ADDED\",\"object\":{\"kind\":\"ConfigMap\","
                          + "\"apiVersion\":\"v1\",\"metadata\":{\"name\":\"bad\","
                          + "\"resourceVersion\":{\"oops\":true}}}}\n",
                      4096);
            }
            return super.dispatch(request);
          }
        };
    KubernetesMockServer flaky =
        new KubernetesMockServer(
            new Context(), new MockWebServer(), new LinkedHashMap<>(), dispatcher, false);
    flaky.start();
    try {
      // HTTP streaming watches let the dispatcher feed raw event bytes;
      // shrunk reconnect settings make the terminal failure arrive fast.
      KubernetesClient probe = flaky.createClient();
      Config fast = probe.getConfiguration();
      fast.setOnlyHttpWatches(true);
      fast.setWatchReconnectLimit(1);
      fast.setWatchReconnectInterval(50);
      probe.close();
      KubernetesClient flakyClient = new KubernetesClientBuilder().withConfig(fast).build();
      ClusterSession flakySession =
          new ClusterSession("flaky", ProtectionState.OPEN, flakyClient);
      List<ResourceDelta> seen = new CopyOnWriteArrayList<>();
      try {
        flakySession.addDeltaListener("configmaps", seen::add);
        flakySession.informer(ConfigMap.class);

        // The poison event replays on every reconnect: the watch manager
        // burns its limit and the reflector reaches its terminal decision.
        // On fabric8's default ExceptionHandler it stops permanently here —
        // no more relists, nothing is ever delivered again.
        Thread.sleep(1500);

        // Created while the stream is still poisoned: a permanently dead
        // reflector can never discover it; a retrying one picks it up on its
        // next relist. (The mock serves only websocket upgrades, so the
        // HTTP watch itself cannot heal — recovery here means the reflector
        // keeps relisting.)
        flaky
            .createClient()
            .configMaps()
            .inNamespace("default")
            .resource(
                new ConfigMapBuilder()
                    .withNewMetadata()
                    .withName("after-recovery")
                    .withNamespace("default")
                    .endMetadata()
                    .build())
            .create();

        poison.set(false);
        await(
            "delta arrives via post-failure relist",
            Duration.ofSeconds(20),
            () -> seen.stream().anyMatch(d -> "after-recovery".equals(d.name())));
      } finally {
        flakySession.close();
      }
    } finally {
      shutdownQuietly(flaky);
    }
  }

  @Test
  void listenersRegisteredBeforeInformerStartsStillReceiveDeltas() {
    List<ResourceDelta> early = new CopyOnWriteArrayList<>();
    ClusterSession fresh =
        new ClusterSession("ctx-2", ProtectionState.PROTECTED, server.createClient());
    try {
      fresh.addDeltaListener(ConfigMap.class, early::add); // before any informer exists
      SharedIndexInformer<ConfigMap> informer = fresh.informer(ConfigMap.class);
      await("informer sync", Duration.ofSeconds(10), informer::hasSynced);

      adminClient
          .configMaps()
          .inNamespace("default")
          .resource(
              new ConfigMapBuilder()
                  .withNewMetadata()
                  .withName("cm")
                  .withNamespace("default")
                  .endMetadata()
                  .build())
          .create();

      await("early listener sees ADD", Duration.ofSeconds(10), () -> !early.isEmpty());
      assertThat(early.get(0).type()).isEqualTo(ResourceDelta.Type.ADD);
      assertThat(early.get(0).kind()).isEqualTo("configmaps");
      assertThat(fresh.protection()).isEqualTo(ProtectionState.PROTECTED);
    } finally {
      fresh.close();
    }
  }

  private static Config configFromKubeconfig(String context, String server) {
    Config config = Config.empty();
    KubeConfigUtils.merge(config, context, KubeConfigUtils.parseConfigFromString(
        kubeconfigYaml(context, server)));
    return config;
  }
}
