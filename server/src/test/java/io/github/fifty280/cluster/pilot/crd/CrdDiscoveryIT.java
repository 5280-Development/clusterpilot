package io.github.fifty280.cluster.pilot.crd;

import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.timeout;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.await;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.shutdownQuietly;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.sourceOf;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.startMockServer;
import static io.github.fifty280.cluster.pilot.crd.CrdFixtures.widgetCr;
import static io.github.fifty280.cluster.pilot.crd.CrdFixtures.widgetCrdWithColumns;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import io.github.fifty280.cluster.pilot.cluster.TcpProxy;
import io.github.fifty280.cluster.pilot.cluster.model.ClusterConnection.Status;
import io.github.fifty280.cluster.pilot.cluster.model.ConnectRequest;
import io.github.fifty280.cluster.pilot.cluster.model.ConnectionEvent;
import io.github.fifty280.cluster.pilot.cluster.model.ProtectionState;
import io.github.fifty280.cluster.pilot.cluster.model.ResourceDelta;
import io.github.fifty280.cluster.pilot.resource.KindRegistry;
import io.github.fifty280.cluster.pilot.resource.KindRegistry.KindDef;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionVersion;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionVersionBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * REQ-104.1 — {@link CrdDiscoveryService} watches {@code apiextensions.k8s.io/v1}
 * CustomResourceDefinitions on each connected cluster: add registers a dynamic
 * {@link KindDef}, delete deregisters it and tears the CR informer down, and a
 * disconnect→connect cycle resyncs the discovered set from the informer's
 * initial list.
 */
class CrdDiscoveryIT {

  private static final Duration TIMEOUT = Duration.ofSeconds(15);

  private KubernetesMockServer cluster;
  private ClusterConnectionManager manager;
  private KindRegistry registry;
  private CrdDiscoveryService discovery;
  private KubernetesClient admin;

  @BeforeEach
  void setUp() {
    cluster = startMockServer();
    manager =
        new ClusterConnectionManager(
            sourceOf(Map.of("ctx", cluster.url("/"))),
            () -> ConnectionOwnerResolver.LOCAL,
            Duration.ofMinutes(5),
            Duration.ofMillis(100),
            Duration.ofMillis(200));
    registry = new KindRegistry();
    // Constructed before connect so the CONNECTED event attaches the CRD watch.
    discovery = new CrdDiscoveryService(manager, registry, 64);
    admin = cluster.createClient();
    manager.connect(new ConnectRequest("ctx", ProtectionState.OPEN));
  }

  @AfterEach
  void tearDown() {
    discovery.destroy();
    manager.destroy();
    admin.close();
    shutdownQuietly(cluster);
  }

  private void createCrd(CustomResourceDefinition crd) {
    admin.apiextensions().v1().customResourceDefinitions().resource(crd).create();
  }

  private void deleteCrd(String name) {
    admin.apiextensions().v1().customResourceDefinitions().withName(name).delete();
  }

  private void awaitRegistered(String key) {
    await("KindDef for " + key + " registered", TIMEOUT, () -> registry.resolve(key).isPresent());
  }

  private void awaitDeregistered(String key) {
    await("KindDef for " + key + " deregistered", TIMEOUT, () -> registry.resolve(key).isEmpty());
  }

  private static ConnectionEvent pollEvent(
      LinkedBlockingQueue<ConnectionEvent> events, String description)
      throws InterruptedException {
    ConnectionEvent event = events.poll(timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS);
    assertThat(event).as("expected event: %s", description).isNotNull();
    return event;
  }

  @Test
  void crd_add_registers_kinddef() {
    createCrd(widgetCrdWithColumns());

    awaitRegistered("widgets.example.com");

    KindDef def = registry.resolve("widgets.example.com").orElseThrow();
    assertThat(def.kindName()).isEqualTo("Widget");
    assertThat(def.type())
        .isEqualTo(io.fabric8.kubernetes.api.model.GenericKubernetesResource.class);
    assertThat(def.namespaced()).isTrue();
    assertThat(def.rdc()).isNotNull();
    // resolution aliases — bare plural, singular and kind name all resolve
    assertThat(registry.resolve("widgets")).containsSame(def);
    assertThat(registry.resolve("widget")).containsSame(def);
    assertThat(registry.resolve("Widget")).containsSame(def);
    // printer columns were derived from the CRD
    assertThat(def.columns().stream().map(c -> c.key()).toList())
        .contains("replicas", "phase", "ready", "since");
  }

  @Test
  void crd_delete_deregisters_kinddef_and_tears_down_informer() {
    createCrd(widgetCrdWithColumns());
    awaitRegistered("widgets.example.com");

    ClusterSession session = manager.session("ctx").orElseThrow();
    ResourceDefinitionContext rdc = KindRegistry.rdcFor(widgetCrdWithColumns());
    List<ResourceDelta> deltas = new CopyOnWriteArrayList<>();
    session.addDeltaListener("widgets.example.com", deltas::add);
    session.informer(rdc); // dynamic watch keyed by group/version/plural

    admin.genericKubernetesResources(rdc).inNamespace("default").resource(widgetCr("w-1", "default")).create();
    await(
        "widget w-1 delta",
        TIMEOUT,
        () ->
            deltas.stream()
                .anyMatch(d -> d.type() == ResourceDelta.Type.ADD && "w-1".equals(d.name())));

    deleteCrd("widgets.example.com");
    awaitDeregistered("widgets.example.com");

    // The CR informer was dropped on CRD delete — a new CR fires no delta.
    deltas.clear();
    admin.genericKubernetesResources(rdc).inNamespace("default").resource(widgetCr("w-2", "default")).create();
    try {
      Thread.sleep(500);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    assertThat(deltas).as("no deltas after informer teardown").isEmpty();
  }

  @Test
  void disconnect_deregisters_and_reconnect_resyncs() {
    createCrd(widgetCrdWithColumns());
    awaitRegistered("widgets.example.com");

    manager.disconnect("ctx");
    awaitDeregistered("widgets.example.com");

    manager.connect(new ConnectRequest("ctx", ProtectionState.OPEN));
    // The new session's CRD informer replays existing CRDs as ADDs — the set
    // resyncs without a reconnect-specific code path.
    awaitRegistered("widgets.example.com");
  }

  @Test
  void disconnect_of_one_owner_keeps_shared_kinddef() {
    // FIX-review-crd-discovery I1 — two principals hold sessions on the same
    // cluster under (owner, context) keys; both register the same canonical
    // KindDef. Disconnecting one must not deregister it out from under the
    // other.
    AtomicReference<String> owner = new AtomicReference<>("owner-a");
    ClusterConnectionManager shared =
        new ClusterConnectionManager(
            sourceOf(Map.of("ctx", cluster.url("/"))),
            owner::get,
            Duration.ofMinutes(5),
            Duration.ofMillis(100),
            Duration.ofMillis(200));
    KindRegistry sharedRegistry = new KindRegistry();
    CrdDiscoveryService sharedDiscovery = new CrdDiscoveryService(shared, sharedRegistry, 64);
    try {
      shared.connect(new ConnectRequest("ctx", ProtectionState.OPEN)); // owner-a
      owner.set("owner-b");
      shared.connect(new ConnectRequest("ctx", ProtectionState.OPEN)); // owner-b

      createCrd(CrdFixtures.widgetCrd());
      await(
          "both sessions claim widgets.example.com",
          TIMEOUT,
          () ->
              sharedDiscovery.claims("owner-a", "ctx", "widgets.example.com")
                  && sharedDiscovery.claims("owner-b", "ctx", "widgets.example.com"));

      shared.disconnect("owner-a", "ctx");

      // disconnect() runs teardown synchronously — if it deregistered
      // unconditionally, owner-b's def would be gone by now.
      assertThat(sharedRegistry.resolve("widgets.example.com"))
          .as("owner-b's surviving claim keeps the shared KindDef registered")
          .isPresent();
    } finally {
      sharedDiscovery.destroy();
      shared.destroy();
    }
  }

  @Test
  void crd_deleted_during_outage_deregisters_on_reconnect() throws Exception {
    // FIX-review-crd-discovery I2 — a CRD deleted while the session is cut
    // off produces no DELETE delta on the rebuilt informer; the reconnect
    // resync must sweep the stale registration rather than leave a ghost kind
    // resolving (and holding a maxKinds slot).
    try (TcpProxy proxy = new TcpProxy("127.0.0.1", cluster.getPort())) {
      ClusterConnectionManager reconnecting =
          new ClusterConnectionManager(
              sourceOf(Map.of("ctx-p", proxy.url())),
              () -> ConnectionOwnerResolver.LOCAL,
              Duration.ofMillis(50),
              Duration.ofMillis(50),
              Duration.ofMillis(200));
      KindRegistry reg = new KindRegistry();
      CrdDiscoveryService disc = new CrdDiscoveryService(reconnecting, reg, 64);
      LinkedBlockingQueue<ConnectionEvent> events = new LinkedBlockingQueue<>();
      reconnecting.addConnectionListener(events::add);
      try {
        reconnecting.connect(new ConnectRequest("ctx-p", ProtectionState.OPEN));
        assertThat(pollEvent(events, "CONNECTED").status()).isEqualTo(Status.CONNECTED);

        createCrd(CrdFixtures.widgetCrd());
        await(
            "widgets registered through proxied session",
            TIMEOUT,
            () -> reg.resolve("widgets.example.com").isPresent());

        proxy.kill();
        assertThat(pollEvent(events, "DISCONNECTED").status())
            .isEqualTo(Status.DISCONNECTED);
        assertThat(pollEvent(events, "RECONNECTING").status())
            .isEqualTo(Status.RECONNECTING);

        deleteCrd("widgets.example.com"); // admin is a direct client — still works

        proxy.restore();
        assertThat(pollEvent(events, "re-CONNECTED").status()).isEqualTo(Status.CONNECTED);

        await(
            "stale widgets.example.com swept by the resync",
            TIMEOUT,
            () -> reg.resolve("widgets.example.com").isEmpty());
      } finally {
        disc.destroy();
        reconnecting.destroy();
      }
    }
  }

  @Test
  void over_cap_crds_are_skipped() {
    // A second service bound to maxKinds=1 on its own manager+session.
    ClusterConnectionManager capped =
        new ClusterConnectionManager(
            sourceOf(Map.of("ctx2", cluster.url("/"))),
            () -> ConnectionOwnerResolver.LOCAL,
            Duration.ofMinutes(5),
            Duration.ofMillis(100),
            Duration.ofMillis(200));
    KindRegistry cappedRegistry = new KindRegistry();
    CrdDiscoveryService cappedDiscovery = new CrdDiscoveryService(capped, cappedRegistry, 1);
    try {
      capped.connect(new ConnectRequest("ctx2", ProtectionState.OPEN));

      createCrd(widgetCrdWithColumns());
      await("widgets registered", TIMEOUT,
          () -> cappedRegistry.resolve("widgets.example.com").isPresent());

      createCrd(CrdFixtures.clusterScopedCrd());
      // The gadget CRD reaching the informer store proves the delta listener
      // has had its chance to register it — then the cap must hold.
      await(
          "gadget CRD cached",
          TIMEOUT,
          () ->
              capped.session("ctx2").orElseThrow().list(CustomResourceDefinition.class).stream()
                  .anyMatch(c -> "gadgets.example.com".equals(c.getMetadata().getName())));
      assertThat(cappedRegistry.resolve("gadgets.example.com"))
          .as("over-cap CRD skipped")
          .isEmpty();
    } finally {
      cappedDiscovery.destroy();
      capped.destroy();
    }
  }

  /**
   * Parks the second armed {@code registerDynamic} so a test can observe a
   * mid-attach discovery whose first claim is already recorded in
   * {@code registered} — the moment R2-1 targets.
   */
  private static final class BlockingRegistry extends KindRegistry {
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<String> firstKey = new AtomicReference<>();
    private final CountDownLatch secondCallBlocked = new CountDownLatch(1);
    private final CountDownLatch releaseSecond = new CountDownLatch(1);
    private volatile boolean armed;

    void arm() {
      armed = true;
    }

    @Override
    public Optional<KindDef> registerDynamic(CustomResourceDefinition crd) {
      if (armed && calls.incrementAndGet() == 2) {
        secondCallBlocked.countDown();
        try {
          releaseSecond.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      Optional<KindDef> def = super.registerDynamic(crd);
      if (armed) {
        def.ifPresent(d -> firstKey.compareAndSet(null, d.kind()));
      }
      return def;
    }
  }

  @Test
  void attaching_discovery_shields_claimed_keys_from_teardown() throws Exception {
    // FIX-review-crd-discovery-r2 R2-1 — createDiscovery populated `registered`
    // inside computeIfAbsent's mapping function; while it ran, the CHM bin was
    // a ReservationNode and sessions.values() (the claimedElsewhere scan)
    // could not see the discovery. A teardown in that window deregistered keys
    // the attaching session already claimed.
    AtomicReference<String> owner = new AtomicReference<>("owner-a");
    ClusterConnectionManager shared =
        new ClusterConnectionManager(
            sourceOf(Map.of("ctx", cluster.url("/"))),
            owner::get,
            Duration.ofMinutes(5),
            Duration.ofMillis(100),
            Duration.ofMillis(200));
    // Pre-warm each session's CRD informer before discovery attaches — this
    // listener is registered before the service's, so the store is already
    // synced when createDiscovery back-fills it and the registrations run on
    // the attach thread, inside the computeIfAbsent window.
    shared.addConnectionListener(
        event -> {
          if (event.status() == Status.CONNECTED) {
            SharedIndexInformer<CustomResourceDefinition> informer =
                shared
                    .session(event.owner(), event.context())
                    .orElseThrow()
                    .informer(CustomResourceDefinition.class);
            await("CRD informer sync for " + event.owner(), TIMEOUT, informer::hasSynced);
          }
        });
    BlockingRegistry reg = new BlockingRegistry();
    CrdDiscoveryService disc = new CrdDiscoveryService(shared, reg, 64);
    try {
      createCrd(CrdFixtures.widgetCrd());
      createCrd(CrdFixtures.clusterScopedCrd()); // gadgets.example.com

      shared.connect(new ConnectRequest("ctx", ProtectionState.OPEN)); // owner-a
      await(
          "owner-a claims both kinds",
          TIMEOUT,
          () ->
              disc.claims("owner-a", "ctx", "widgets.example.com")
                  && disc.claims("owner-a", "ctx", "gadgets.example.com"));

      reg.arm();
      owner.set("owner-b");
      Thread attach =
          new Thread(
              () -> shared.connect(new ConnectRequest("ctx", ProtectionState.OPEN)),
              "owner-b-connect");
      attach.start();
      assertThat(reg.secondCallBlocked.await(timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS))
          .as("owner-b's attach parked inside its second registration")
          .isTrue();

      // owner-a disconnects while owner-b's discovery — already holding its
      // first claim but, on the broken code, not yet published — is invisible
      // to claimedElsewhere.
      Thread teardown =
          new Thread(() -> shared.disconnect("owner-a", "ctx"), "owner-a-disconnect");
      teardown.start();
      Thread.sleep(300); // let teardown reach the claimedElsewhere scan
      reg.releaseSecond.countDown();
      teardown.join(TIMEOUT.toMillis());
      attach.join(TIMEOUT.toMillis());

      String claimed = reg.firstKey.get();
      assertThat(claimed).as("a first kind was registered mid-attach").isNotNull();
      assertThat(reg.resolve(claimed))
          .as("a kind claimed by a mid-attach session must survive another owner's teardown")
          .isPresent();
    } finally {
      reg.releaseSecond.countDown(); // never strand the attach thread
      disc.destroy();
      shared.destroy();
    }
  }

  @Test
  void crd_added_during_resync_snapshot_is_not_swept() throws Exception {
    // FIX-review-crd-discovery-r2 R2-2 — reconcile read the informer store at
    // T1 and `registered` at T3; a CRD ADD completing between them was swept
    // though live. The beforeReconcileSweep seam parks the reconcile thread at
    // the moment before its snapshot so the test lands the ADD deterministically.
    try (TcpProxy proxy = new TcpProxy("127.0.0.1", cluster.getPort())) {
      ClusterConnectionManager reconnecting =
          new ClusterConnectionManager(
              sourceOf(Map.of("ctx-p", proxy.url())),
              () -> ConnectionOwnerResolver.LOCAL,
              Duration.ofMillis(50),
              Duration.ofMillis(50),
              Duration.ofMillis(200));
      KindRegistry reg = new KindRegistry();
      CountDownLatch atSweep = new CountDownLatch(1);
      CountDownLatch addDone = new CountDownLatch(1);
      CrdDiscoveryService disc =
          new CrdDiscoveryService(reconnecting, reg, 64) {
            @Override
            void beforeReconcileSweep() {
              atSweep.countDown();
              try {
                addDone.await(timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
          };
      LinkedBlockingQueue<ConnectionEvent> events = new LinkedBlockingQueue<>();
      reconnecting.addConnectionListener(events::add);
      try {
        reconnecting.connect(new ConnectRequest("ctx-p", ProtectionState.OPEN));
        assertThat(pollEvent(events, "CONNECTED").status()).isEqualTo(Status.CONNECTED);

        createCrd(CrdFixtures.widgetCrd());
        await(
            "widgets claimed through the proxied session",
            TIMEOUT,
            () -> disc.claims(ConnectionOwnerResolver.LOCAL, "ctx-p", "widgets.example.com"));

        proxy.kill();
        assertThat(pollEvent(events, "DISCONNECTED").status())
            .isEqualTo(Status.DISCONNECTED);
        assertThat(pollEvent(events, "RECONNECTING").status())
            .isEqualTo(Status.RECONNECTING);

        // Widgets is deleted during the outage: a stale claim the resync must
        // sweep — proves the sweep actually ran.
        deleteCrd("widgets.example.com");

        proxy.restore();
        assertThat(pollEvent(events, "re-CONNECTED").status()).isEqualTo(Status.CONNECTED);

        // Reconcile is parked just before its (live, registered) snapshot;
        // land a live ADD inside the window the two-phase read left open.
        assertThat(atSweep.await(timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS))
            .as("reconcile reached its snapshot point")
            .isTrue();
        createCrd(CrdFixtures.clusterScopedCrd());
        await(
            "gadgets claimed mid-sweep",
            TIMEOUT,
            () -> disc.claims(ConnectionOwnerResolver.LOCAL, "ctx-p", "gadgets.example.com"));
        addDone.countDown();

        await(
            "stale widgets.example.com swept by the resync",
            TIMEOUT,
            () -> reg.resolve("widgets.example.com").isEmpty());
        assertThat(reg.resolve("gadgets.example.com"))
            .as("a live ADD landing in the snapshot window must not be swept")
            .isPresent();
      } finally {
        disc.destroy();
        reconnecting.destroy();
      }
    }
  }

  @Test
  void crd_reclaimed_during_resync_release_keeps_kinddef() throws Exception {
    // FIX-review-crd-discovery-r3 R3-1 — the sweep dropped stale keys from
    // `registered` under the monitor but ran dropInformer + claimedElsewhere
    // + deregister after releasing it. A CRD ADD landing in that gap
    // re-claimed the key (registerDynamic + registered.add under the same
    // monitor), yet the release still deregistered the KindDef — a self-claim
    // can't protect itself because claimedElsewhere skips `dropping`.
    try (TcpProxy proxy = new TcpProxy("127.0.0.1", cluster.getPort())) {
      ClusterConnectionManager reconnecting =
          new ClusterConnectionManager(
              sourceOf(Map.of("ctx-p", proxy.url())),
              () -> ConnectionOwnerResolver.LOCAL,
              Duration.ofMillis(50),
              Duration.ofMillis(50),
              Duration.ofMillis(200));
      KindRegistry reg = new KindRegistry();
      CountDownLatch atRelease = new CountDownLatch(1);
      CountDownLatch addDone = new CountDownLatch(1);
      CrdDiscoveryService disc =
          new CrdDiscoveryService(reconnecting, reg, 64) {
            @Override
            void beforeReconcileRelease(String key) {
              atRelease.countDown();
              try {
                addDone.await(timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
          };
      LinkedBlockingQueue<ConnectionEvent> events = new LinkedBlockingQueue<>();
      reconnecting.addConnectionListener(events::add);
      try {
        reconnecting.connect(new ConnectRequest("ctx-p", ProtectionState.OPEN));
        assertThat(pollEvent(events, "CONNECTED").status()).isEqualTo(Status.CONNECTED);

        createCrd(CrdFixtures.widgetCrd());
        await(
            "widgets claimed through the proxied session",
            TIMEOUT,
            () -> disc.claims(ConnectionOwnerResolver.LOCAL, "ctx-p", "widgets.example.com"));

        proxy.kill();
        assertThat(pollEvent(events, "DISCONNECTED").status())
            .isEqualTo(Status.DISCONNECTED);
        assertThat(pollEvent(events, "RECONNECTING").status())
            .isEqualTo(Status.RECONNECTING);

        // Widgets deleted during the outage: the resync must sweep the claim —
        // the release seam then parks reconcile with the key already dropped
        // from `registered` but not yet deregistered.
        deleteCrd("widgets.example.com");

        proxy.restore();
        assertThat(pollEvent(events, "re-CONNECTED").status()).isEqualTo(Status.CONNECTED);
        assertThat(atRelease.await(timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS))
            .as("reconcile reached the release loop for the swept key")
            .isTrue();

        // Recreate the CRD inside the release gap: the ADD delta re-claims the
        // key on the same session — the very interleaving R3-1 targets.
        createCrd(CrdFixtures.widgetCrd());
        await(
            "widgets re-claimed mid-release",
            TIMEOUT,
            () -> disc.claims(ConnectionOwnerResolver.LOCAL, "ctx-p", "widgets.example.com"));
        addDone.countDown();

        await(
            "reconcile finished its release pass",
            TIMEOUT,
            () -> reg.resolve("widgets.example.com").isPresent()
                && disc.claims(
                    ConnectionOwnerResolver.LOCAL, "ctx-p", "widgets.example.com"));
        assertThat(reg.resolve("widgets.example.com"))
            .as(
                "a key re-claimed between the sweep and its release must keep"
                    + " its KindDef — claimedElsewhere can't protect a self-claim")
            .isPresent();
      } finally {
        addDone.countDown(); // never strand the reconcile thread
        disc.destroy();
        reconnecting.destroy();
      }
    }
  }

  @Test
  void swept_key_claimed_elsewhere_still_drops_local_informer() throws Exception {
    // FIX-review-crd-discovery-r4 R4-1 — the claimedElsewhere branch skipped
    // dropInformer entirely, so a swept key claimed by another session left
    // this session's CR watch running forever: the key is gone from
    // `registered`, nothing revisits it, attachClient restarts it, and only
    // close() reclaims it. The informer belongs to THIS session — the CRD is
    // dead on THIS cluster no matter who claims the KindDef elsewhere.
    KubernetesMockServer cluster2 = startMockServer();
    KubernetesClient admin2 = cluster2.createClient();
    try (TcpProxy proxy = new TcpProxy("127.0.0.1", cluster.getPort())) {
      ClusterConnectionManager twoClusters =
          new ClusterConnectionManager(
              sourceOf(Map.of("ctx-p", proxy.url(), "ctx-b", cluster2.url("/"))),
              () -> ConnectionOwnerResolver.LOCAL,
              Duration.ofMillis(50),
              Duration.ofMillis(50),
              Duration.ofMillis(200));
      KindRegistry reg = new KindRegistry();
      CrdDiscoveryService disc = new CrdDiscoveryService(twoClusters, reg, 64);
      LinkedBlockingQueue<ConnectionEvent> events = new LinkedBlockingQueue<>();
      twoClusters.addConnectionListener(events::add);
      try {
        twoClusters.connect(new ConnectRequest("ctx-p", ProtectionState.OPEN));
        assertThat(pollEvent(events, "ctx-p CONNECTED").status()).isEqualTo(Status.CONNECTED);
        twoClusters.connect(new ConnectRequest("ctx-b", ProtectionState.OPEN));
        assertThat(pollEvent(events, "ctx-b CONNECTED").status()).isEqualTo(Status.CONNECTED);

        createCrd(CrdFixtures.widgetCrd()); // cluster-1
        admin2
            .apiextensions()
            .v1()
            .customResourceDefinitions()
            .resource(CrdFixtures.widgetCrd())
            .create(); // cluster-2 — same canonical key, claimed by both
        await(
            "both sessions claim widgets.example.com",
            TIMEOUT,
            () ->
                disc.claims(ConnectionOwnerResolver.LOCAL, "ctx-p", "widgets.example.com")
                    && disc.claims(ConnectionOwnerResolver.LOCAL, "ctx-b", "widgets.example.com"));

        // Demand-start ctx-p's CR informer — the watch R4-1 leaves as a zombie.
        ClusterSession sessionP =
            twoClusters.session(ConnectionOwnerResolver.LOCAL, "ctx-p").orElseThrow();
        ResourceDefinitionContext rdc = KindRegistry.rdcFor(CrdFixtures.widgetCrd());
        String watchKey = ClusterSession.kindKey(rdc);
        sessionP.informer(rdc);
        await(
            "ctx-p CR informer started",
            TIMEOUT,
            () -> sessionP.informerKeys().contains(watchKey));

        proxy.kill();
        assertThat(pollEvent(events, "ctx-p DISCONNECTED").status())
            .isEqualTo(Status.DISCONNECTED);
        assertThat(pollEvent(events, "ctx-p RECONNECTING").status())
            .isEqualTo(Status.RECONNECTING);

        deleteCrd("widgets.example.com"); // cluster-1 only — ctx-b's CRD lives on

        proxy.restore();
        assertThat(pollEvent(events, "ctx-p re-CONNECTED").status())
            .isEqualTo(Status.CONNECTED);

        await(
            "ctx-p's stale claim swept by the resync",
            TIMEOUT,
            () -> !disc.claims(ConnectionOwnerResolver.LOCAL, "ctx-p", "widgets.example.com"));
        // ctx-b's claim keeps the shared KindDef — but ctx-p's own CR informer
        // is dead weight on this cluster and must be dropped anyway.
        assertThat(reg.resolve("widgets.example.com"))
            .as("ctx-b's surviving claim keeps the shared KindDef registered")
            .isPresent();
        await(
            "ctx-p's CR informer dropped despite ctx-b's claim",
            TIMEOUT,
            () -> !sessionP.informerKeys().contains(watchKey));
      } finally {
        disc.destroy();
        twoClusters.destroy();
        admin2.close();
        shutdownQuietly(cluster2);
      }
    }
  }

  @Test
  void cross_session_claim_during_release_gap_keeps_kinddef() throws Exception {
    // FIX-review-crd-discovery-r4 R4-2 — claimedElsewhere snapshots each other
    // discovery one monitor at a time, then releases it; another session's
    // first-claim register() can complete inside the scan→deregister gap,
    // leaving { other.registered ∋ key, byPlural ∌ key }: a live claim with
    // no KindDef, durable (resync=0L → nothing heals it). The release must be
    // serialized against claims service-wide (claimLock).
    KubernetesMockServer cluster2 = startMockServer();
    KubernetesClient admin2 = cluster2.createClient();
    try (TcpProxy proxy = new TcpProxy("127.0.0.1", cluster.getPort())) {
      ClusterConnectionManager twoClusters =
          new ClusterConnectionManager(
              sourceOf(Map.of("ctx-p", proxy.url(), "ctx-b", cluster2.url("/"))),
              () -> ConnectionOwnerResolver.LOCAL,
              Duration.ofMillis(50),
              Duration.ofMillis(50),
              Duration.ofMillis(200));
      KindRegistry reg = new KindRegistry();
      CountDownLatch inReleaseGap = new CountDownLatch(1);
      CountDownLatch finishRelease = new CountDownLatch(1);
      CrdDiscoveryService disc =
          new CrdDiscoveryService(twoClusters, reg, 64) {
            @Override
            void beforeReleaseDeregister(String key) {
              if ("widgets.example.com".equals(key)) {
                inReleaseGap.countDown();
                try {
                  finishRelease.await(timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              }
            }
          };
      LinkedBlockingQueue<ConnectionEvent> events = new LinkedBlockingQueue<>();
      twoClusters.addConnectionListener(events::add);
      try {
        twoClusters.connect(new ConnectRequest("ctx-p", ProtectionState.OPEN));
        assertThat(pollEvent(events, "ctx-p CONNECTED").status()).isEqualTo(Status.CONNECTED);
        twoClusters.connect(new ConnectRequest("ctx-b", ProtectionState.OPEN));
        assertThat(pollEvent(events, "ctx-b CONNECTED").status()).isEqualTo(Status.CONNECTED);

        createCrd(CrdFixtures.widgetCrd()); // cluster-1 only for now
        await(
            "ctx-p claims widgets.example.com",
            TIMEOUT,
            () -> disc.claims(ConnectionOwnerResolver.LOCAL, "ctx-p", "widgets.example.com"));

        proxy.kill();
        assertThat(pollEvent(events, "ctx-p DISCONNECTED").status())
            .isEqualTo(Status.DISCONNECTED);
        assertThat(pollEvent(events, "ctx-p RECONNECTING").status())
            .isEqualTo(Status.RECONNECTING);

        deleteCrd("widgets.example.com"); // cluster-1 — a stale claim to sweep

        proxy.restore();
        assertThat(pollEvent(events, "ctx-p re-CONNECTED").status())
            .isEqualTo(Status.CONNECTED);
        assertThat(inReleaseGap.await(timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS))
            .as("reconcile parked inside the claimedElsewhere→deregister gap")
            .isTrue();

        // Another session's first-claim lands inside the gap: the CRD appears
        // on cluster-2 while the release still holds the check's result.
        admin2
            .apiextensions()
            .v1()
            .customResourceDefinitions()
            .resource(CrdFixtures.widgetCrd())
            .create();
        Thread.sleep(500); // let ctx-b's claim attempt reach the claim path
        finishRelease.countDown();

        await(
            "ctx-b's claim completes once the release finishes",
            TIMEOUT,
            () -> disc.claims(ConnectionOwnerResolver.LOCAL, "ctx-b", "widgets.example.com"));
        Thread.sleep(300); // let the release pass settle to its end state
        assertThat(reg.resolve("widgets.example.com"))
            .as(
                "a claim landing inside the release gap must end consistent:"
                    + " either seen by claimedElsewhere (skip) or re-adding the def")
            .isPresent();
        assertThat(disc.claims(ConnectionOwnerResolver.LOCAL, "ctx-b", "widgets.example.com"))
            .isTrue();
      } finally {
        finishRelease.countDown(); // never strand the reconcile thread
        disc.destroy();
        twoClusters.destroy();
        admin2.close();
        shutdownQuietly(cluster2);
      }
    }
  }

  /** Latches the tail of {@code onCrdDelete}'s release — deregister being
   *  attempted for a key no session claims. */
  private static final class DeregisterSpy extends KindRegistry {
    private final String key;
    private final CountDownLatch attempted = new CountDownLatch(1);

    DeregisterSpy(String key) {
      this.key = key;
    }

    @Override
    public boolean deregister(String kind) {
      if (key.equals(kind)) {
        attempted.countDown();
      }
      return super.deregister(kind);
    }
  }

  @Test
  void backfill_skips_crd_deleted_between_snapshot_and_claim() throws Exception {
    // FIX-review-crd-discovery-r4 minor-1 — populate copies the store then
    // registers each item; a CRD deleted between the copy and its register()
    // leaves a phantom claim + KindDef (its DELETE already ran onCrdDelete as
    // a no-op on the unclaimed key). The claim must re-validate the item
    // against the store inside the monitor.
    ClusterConnectionManager mgr =
        new ClusterConnectionManager(
            sourceOf(Map.of("ctx-bf", cluster.url("/"))),
            () -> ConnectionOwnerResolver.LOCAL,
            Duration.ofMinutes(5),
            Duration.ofMillis(100),
            Duration.ofMillis(200));
    // Pre-warm the CRD informer before the service attaches so the store
    // back-fill is the only claim path (its ADD deltas fired before the
    // service's listener existed — same trick as the R2-1 test).
    AtomicReference<SharedIndexInformer<CustomResourceDefinition>> crdInformer =
        new AtomicReference<>();
    mgr.addConnectionListener(
        event -> {
          if (event.status() == Status.CONNECTED) {
            SharedIndexInformer<CustomResourceDefinition> informer =
                mgr.session(event.owner(), event.context())
                    .orElseThrow()
                    .informer(CustomResourceDefinition.class);
            crdInformer.set(informer);
            await("CRD informer sync for " + event.owner(), TIMEOUT, informer::hasSynced);
          }
        });
    DeregisterSpy reg = new DeregisterSpy("widgets.example.com");
    CountDownLatch atBackfillClaim = new CountDownLatch(1);
    CountDownLatch deleteDone = new CountDownLatch(1);
    CrdDiscoveryService disc =
        new CrdDiscoveryService(mgr, reg, 64) {
          @Override
          void beforeBackfillClaim(
              SharedIndexInformer<CustomResourceDefinition> informer,
              CustomResourceDefinition crd) {
            if ("widgets.example.com".equals(KindRegistry.dynamicKey(crd))) {
              atBackfillClaim.countDown();
              try {
                deleteDone.await(timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
          }
        };
    try {
      createCrd(CrdFixtures.widgetCrd());
      Thread connect =
          new Thread(
              () -> mgr.connect(new ConnectRequest("ctx-bf", ProtectionState.OPEN)),
              "ctx-bf-connect");
      connect.start();
      assertThat(atBackfillClaim.await(timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS))
          .as("populate parked over a snapshot item that is about to be deleted")
          .isTrue();

      // Delete the CRD while the back-fill holds a snapshot containing it. The
      // DELETE fires onCrdDelete — a no-op on the not-yet-claimed key — so the
      // spy's latch proves the release completed before the stale claim lands.
      deleteCrd("widgets.example.com");
      await(
          "delete reached the informer store",
          TIMEOUT,
          () -> crdInformer.get().getStore().getByKey("widgets.example.com") == null);
      assertThat(reg.attempted.await(timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS))
          .as("onCrdDelete ran its release against the unclaimed key")
          .isTrue();
      deleteDone.countDown();
      connect.join(TIMEOUT.toMillis());
      Thread.sleep(300);

      assertThat(disc.claims(ConnectionOwnerResolver.LOCAL, "ctx-bf", "widgets.example.com"))
          .as("a CRD deleted mid-back-fill must not leave a phantom claim")
          .isFalse();
      assertThat(reg.resolve("widgets.example.com"))
          .as("a CRD deleted mid-back-fill must not leave a phantom KindDef")
          .isEmpty();
    } finally {
      deleteDone.countDown(); // never strand the attach thread
      disc.destroy();
      mgr.destroy();
    }
  }

  private static CustomResourceDefinitionVersion version(String name, boolean storage) {
    return new CustomResourceDefinitionVersionBuilder()
        .withName(name)
        .withServed(true)
        .withStorage(storage)
        .build();
  }

  @Test
  void storage_version_flip_drops_superseded_watch() {
    // FIX-review-crd-discovery-r4 minor-2 — register() replaced the KindDef on
    // a CRD UPDATE but left the old g/v/p informer behind; a later
    // informer(newRdc) runs a second watch on the same wire kind (duplicate
    // deltas) and dropInformer's first-match scan removes only one of them.
    CustomResourceDefinition v1Storage =
        CrdFixtures.crd(
            "widgets", "widget", "Widget", "example.com", "Namespaced",
            version("v1", true), version("v2", false));
    createCrd(v1Storage);
    awaitRegistered("widgets.example.com");

    ClusterSession session = manager.session("ctx").orElseThrow();
    ResourceDefinitionContext rdcV1 = KindRegistry.rdcFor(v1Storage);
    String v1WatchKey = ClusterSession.kindKey(rdcV1);
    session.informer(rdcV1); // demand-start the v1 CR watch
    await(
        "v1 informer started",
        TIMEOUT,
        () -> session.informerKeys().contains(v1WatchKey));

    // Flip the storage version to v2 — the UPDATE delta re-registers the def
    // against the new rdc; the old version's watch must go with the old def.
    CustomResourceDefinition v2Storage =
        CrdFixtures.crd(
            "widgets", "widget", "Widget", "example.com", "Namespaced",
            version("v1", false), version("v2", true));
    admin.apiextensions().v1().customResourceDefinitions().resource(v2Storage).update();

    await(
        "KindDef re-registered against storage version v2",
        TIMEOUT,
        () ->
            registry
                .resolve("widgets.example.com")
                .map(d -> "v2".equals(d.rdc().getVersion()))
                .orElse(false));
    await(
        "superseded v1 watch dropped on the storage-version flip",
        TIMEOUT,
        () -> !session.informerKeys().contains(v1WatchKey));
  }

  @Test
  void crd_delete_on_one_cluster_keeps_kinddef_claimed_by_another() {
    // FIX-review-crd-discovery-r3 (minor) — onCrdDelete deregistered
    // unconditionally. Registry keys are cluster-agnostic (<plural>.<group>),
    // so a CRD deleted on cluster-1 yanked the shared KindDef while a session
    // on cluster-2 — where the CRD still exists — still claimed it.
    KubernetesMockServer cluster2 = startMockServer();
    ClusterConnectionManager twoClusters =
        new ClusterConnectionManager(
            sourceOf(Map.of("ctx-a", cluster.url("/"), "ctx-b", cluster2.url("/"))),
            () -> ConnectionOwnerResolver.LOCAL,
            Duration.ofMinutes(5),
            Duration.ofMillis(100),
            Duration.ofMillis(200));
    KindRegistry reg = new KindRegistry();
    CrdDiscoveryService disc = new CrdDiscoveryService(twoClusters, reg, 64);
    KubernetesClient admin2 = cluster2.createClient();
    try {
      twoClusters.connect(new ConnectRequest("ctx-a", ProtectionState.OPEN));
      twoClusters.connect(new ConnectRequest("ctx-b", ProtectionState.OPEN));

      createCrd(CrdFixtures.widgetCrd()); // cluster-1
      admin2
          .apiextensions()
          .v1()
          .customResourceDefinitions()
          .resource(CrdFixtures.widgetCrd())
          .create(); // cluster-2
      await(
          "both clusters claim widgets.example.com",
          TIMEOUT,
          () ->
              disc.claims(ConnectionOwnerResolver.LOCAL, "ctx-a", "widgets.example.com")
                  && disc.claims(ConnectionOwnerResolver.LOCAL, "ctx-b", "widgets.example.com"));

      deleteCrd("widgets.example.com"); // cluster-1 only — cluster-2's CRD lives on

      await(
          "ctx-a's claim released by the delete delta",
          TIMEOUT,
          () -> !disc.claims(ConnectionOwnerResolver.LOCAL, "ctx-a", "widgets.example.com"));
      assertThat(reg.resolve("widgets.example.com"))
          .as("cluster-2's surviving claim keeps the shared KindDef registered")
          .isPresent();
    } finally {
      disc.destroy();
      twoClusters.destroy();
      admin2.close();
      shutdownQuietly(cluster2);
    }
  }
}
