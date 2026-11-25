package io.github.fifty280.cluster.pilot.crd;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.model.ClusterConnection.Status;
import io.github.fifty280.cluster.pilot.cluster.model.ConnectionEvent;
import io.github.fifty280.cluster.pilot.cluster.model.ResourceDelta;
import io.github.fifty280.cluster.pilot.resource.KindRegistry;
import io.github.fifty280.cluster.pilot.resource.KindRegistry.KindDef;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * REQ-104.1 — per-session CRD discovery: watches
 * {@code apiextensions.k8s.io/v1} CustomResourceDefinitions on every connected
 * cluster and registers/deregisters a dynamic {@code KindDef} in
 * {@link KindRegistry} as CRDs come and go (ConOps §5 CrdDiscoveryService →
 * KindRegistry).
 *
 * <p>Like {@code InformerDeltaBridge}, the service learns of connections
 * through {@link ClusterConnectionManager#addConnectionListener}: on
 * {@code CONNECTED} it attaches a delta listener to the session and starts a
 * CRD informer, whose initial list replays the cluster's existing CRDs as
 * ADDs — so first-connect and reconnect resync share one code path.
 *
 * <p>Dynamic kind registrations are bounded per session
 * ({@code clusterpilot.crd.max-kinds}, default 64 — ConOps §4 bounded dynamic
 * informers): over-cap CRDs are skipped with a warning and are not
 * retro-registered when capacity frees up. On CRD delete the kind's CR
 * informer is torn down via {@link ClusterSession#dropInformer}. On explicit
 * disconnect (session gone) the session's dynamic kinds are deregistered; a
 * lost-contact disconnect keeps them — the retained session's resync
 * reconciles the set on recovery.
 */
@Component
public class CrdDiscoveryService implements DisposableBean {

  private static final Logger log = LoggerFactory.getLogger(CrdDiscoveryService.class);

  /** Max wait for a restarted CRD informer's initial sync during resync. */
  private static final Duration RESYNC_TIMEOUT = Duration.ofSeconds(30);

  /** The (owner, context) pair a session belongs to. */
  private record SessionKey(String owner, String context) {}

  /** Per-session discovery state: detach handle + registered kind keys. */
  private static final class SessionDiscovery {
    final ClusterSession session;
    volatile Runnable detach;
    /** Canonical kind keys ({@code <plural>.<group>}) registered for this session. */
    final Set<String> registered = new HashSet<>();
    /** Set once the discovery is torn down — late deltas must not re-register. */
    volatile boolean retired;

    SessionDiscovery(ClusterSession session) {
      this.session = session;
    }
  }

  private final ClusterConnectionManager connections;
  private final KindRegistry registry;
  private final int maxKinds;
  private final Runnable connectionListenerDetach;
  private final Map<SessionKey, SessionDiscovery> sessions = new ConcurrentHashMap<>();
  /**
   * Serializes kind claims ({@link #register}) against releases (the
   * reconcile sweep, {@link #onCrdDelete}, {@link #teardown}) service-wide:
   * the {@code claimedElsewhere} scan and the deregister it guards must be
   * atomic with respect to another discovery's first-claim, or a claim
   * completing inside the scan→deregister gap ends as
   * {@code registered ∋ key} with {@code byPlural ∌ key} — a live claim whose
   * KindDef nothing re-adds until a new delta lands
   * (FIX-review-crd-discovery-r4 R4-2). Lock order is uniformly
   * {@code claimLock} → {@code mon(discovery)} — nothing acquires
   * {@code claimLock} while holding a discovery monitor — and
   * {@code dropInformer} never runs under either lock (its
   * {@code informer.stop()} joins the informer thread, whose deltas re-enter
   * {@link #register}).
   */
  private final Object claimLock = new Object();
  /** Daemon pool for post-reconnect reconciliations — one task per resync. */
  private final ExecutorService resyncPool =
      Executors.newCachedThreadPool(
          runnable -> {
            Thread t = new Thread(runnable, "crd-discovery-resync");
            t.setDaemon(true);
            return t;
          });

  public CrdDiscoveryService(
      ClusterConnectionManager connections,
      KindRegistry registry,
      @Value("${clusterpilot.crd.max-kinds:64}") int maxKinds) {
    this.connections = connections;
    this.registry = registry;
    this.maxKinds = maxKinds;
    this.connectionListenerDetach =
        connections.addConnectionListener(this::onConnectionEvent);
  }

  // ---- connection lifecycle ---------------------------------------------------

  private void onConnectionEvent(ConnectionEvent event) {
    SessionKey key = new SessionKey(event.owner(), event.context());
    if (event.status() == Status.CONNECTED) {
      connections.session(event.owner(), event.context()).ifPresent(s -> attach(key, s));
    } else if (event.status() == Status.DISCONNECTED
        && connections.session(event.owner(), event.context()).isEmpty()) {
      // Explicit disconnect — the session is gone for good; drop its state and
      // deregister the kinds it discovered (a lost-contact DISCONNECTED keeps
      // its session, which resyncs on recovery).
      SessionDiscovery discovery = sessions.remove(key);
      if (discovery != null) {
        teardown(discovery);
      }
    }
  }

  private void attach(SessionKey key, ClusterSession session) {
    for (;;) {
      SessionDiscovery existing = sessions.get(key);
      if (existing != null && existing.session == session) {
        // Reconnect on the retained session — the restarted CRD informer's
        // initial list replays only ADDs for the live set, so kinds deleted
        // during the outage are swept once the store re-syncs (REQ-104.1).
        reconcileAfterSync(existing);
        return;
      }
      if (existing == null) {
        SessionDiscovery discovery = new SessionDiscovery(session);
        // Publish BEFORE wiring the listener/informer: the CHM bin stays a
        // ReservationNode for the whole computeIfAbsent mapping function, so
        // claims made inside it (the back-fill loop, early deltas) were
        // invisible to a concurrent teardown's claimedElsewhere scan — it
        // could deregister keys this discovery already held
        // (FIX-review-crd-discovery-r2 R2-1).
        if (sessions.putIfAbsent(key, discovery) != null) {
          continue; // a racing attach won — re-resolve against the winner
        }
        try {
          populate(discovery);
        } catch (RuntimeException e) {
          sessions.remove(key, discovery);
          teardown(discovery);
          throw e;
        }
        return;
      }
      // Stale discovery bound to a previous session instance — replace it.
      if (sessions.remove(key, existing)) {
        teardown(existing);
      }
    }
  }

  /** Wires a published discovery: delta listener, CRD informer, store back-fill. */
  private void populate(SessionDiscovery discovery) {
    ClusterSession session = discovery.session;
    // Listener first so no CRD delta is missed, then the informer —
    // its initial list replays existing CRDs as ADDs.
    discovery.detach =
        session.addDeltaListener(
            CustomResourceDefinition.class, delta -> onCrdDelta(discovery, delta));
    if (discovery.retired) {
      // Torn down concurrently (disconnect/destroy) before the listener
      // attached — detach it now or it leaks.
      discovery.detach.run();
      return;
    }
    try {
      SharedIndexInformer<CustomResourceDefinition> informer =
          session.informer(CustomResourceDefinition.class);
      // If the CRD informer predates this listener, register what the
      // store already holds — its ADDs were never delivered to us.
      for (CustomResourceDefinition crd : List.copyOf(informer.getStore().list())) {
        beforeBackfillClaim(informer, crd);
        register(discovery, informer, crd);
      }
    } catch (RuntimeException e) {
      discovery.detach.run();
      log.warn("CRD discovery could not start on {}", session.context(), e);
      throw e;
    }
  }

  private void teardown(SessionDiscovery discovery) {
    Runnable detach;
    Set<String> released;
    synchronized (discovery) {
      // Retire BEFORE reading detach: populate assigns detach then checks
      // retired. Reading detach first let a listener attach after our read
      // but before we retired — neither side would detach it
      // (FIX-review-crd-discovery-r3). With the flags in this order, either
      // populate's check sees retired and self-detaches, or its assignment
      // happened first and we see the handle here.
      discovery.retired = true;
      detach = discovery.detach;
      released = new HashSet<>(discovery.registered);
      discovery.registered.clear();
    }
    if (detach != null) {
      try {
        detach.run();
      } catch (RuntimeException e) {
        log.debug("CRD delta listener detach failed on {}", discovery.session.context(), e);
      }
    }
    // The registry is global — another owner's session on the same cluster
    // claims the same canonical keys. Only the last session holding a key
    // deregisters its KindDef — and the scan→deregister must be atomic
    // against a racing first-claim on another discovery (claimLock,
    // FIX-review-crd-discovery-r4 R4-2).
    for (String key : released) {
      synchronized (claimLock) {
        if (!claimedElsewhere(discovery, key)) {
          registry.deregister(key);
        }
      }
    }
  }

  /** Whether a live session other than {@code dropping} still claims {@code key}. */
  private boolean claimedElsewhere(SessionDiscovery dropping, String key) {
    for (SessionDiscovery other : sessions.values()) {
      if (other == dropping) {
        continue;
      }
      synchronized (other) {
        if (other.registered.contains(key)) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Reconciles a reconnected session's registered set against the restarted
   * CRD informer's store: the initial list delivers ADDs only for CRDs that
   * exist now, so a CRD deleted during the lost-contact window produces no
   * DELETE delta and must be swept here (REQ-104.1 — reconnect resyncs the
   * CRD set, removals included). Runs off the connection-listener thread —
   * it waits for the informer's initial sync.
   */
  private void reconcileAfterSync(SessionDiscovery discovery) {
    resyncPool.submit(() -> reconcile(discovery));
  }

  private void reconcile(SessionDiscovery discovery) {
    SharedIndexInformer<CustomResourceDefinition> informer;
    try {
      informer = discovery.session.informer(CustomResourceDefinition.class);
    } catch (RuntimeException e) {
      return; // session closed while the reconnect settled
    }
    long deadline = System.nanoTime() + RESYNC_TIMEOUT.toNanos();
    try {
      while (!informer.hasSynced()) {
        if (discovery.retired
            || discovery.session.isClosed()
            || System.nanoTime() > deadline) {
          return;
        }
        Thread.sleep(20);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return;
    }
    List<String> stale;
    beforeReconcileSweep();
    synchronized (discovery) {
      // (registered, live) must be read atomically: the informer thread's
      // store.add(X) happens-before its delta's register(X), so a key held
      // in registered at lock entry already made its store update — a live
      // ADD landing mid-read can no longer be swept
      // (FIX-review-crd-discovery-r2 R2-2).
      Set<String> live =
          informer.getStore().list().stream()
              .map(KindRegistry::dynamicKey)
              .filter(Objects::nonNull)
              .collect(Collectors.toSet());
      stale =
          discovery.registered.stream().filter(key -> !live.contains(key)).toList();
      stale.forEach(discovery.registered::remove);
    }
    for (String key : stale) {
      beforeReconcileRelease(key);
      // claimLock makes the whole release atomic against claims service-wide,
      // self and cross-session alike (FIX-review-crd-discovery-r4 R4-2):
      // register() claims under the same lock, so a first-claim on another
      // discovery either completes before the release (claimedElsewhere sees
      // it) or after it (its registerDynamic re-adds the def we dropped).
      // claimedElsewhere still sits outside mon(discovery): it locks every
      // other discovery's monitor one at a time.
      synchronized (claimLock) {
        synchronized (discovery) {
          if (discovery.registered.contains(key)) {
            continue; // re-claimed after the sweep — keep def + informer
          }
        }
        if (!claimedElsewhere(discovery, key)) {
          beforeReleaseDeregister(key);
          registry.deregister(key);
        }
      }
      // The CR informer for a vanished kind belongs to THIS session — the CRD
      // was swept from THIS cluster's store, so the watch is dead weight no
      // matter who claims the KindDef elsewhere; with the key already gone
      // from `registered`, skipping the drop here would leave a zombie watch
      // nothing revisits until close() (FIX-review-crd-discovery-r4 R4-1).
      // dropInformer stays outside every lock: its informer.stop() joins the
      // informer thread, whose fireDelta → register needs claimLock →
      // mon(discovery). A re-claim racing the drop loses its informer, but
      // dynamic informers are lazily restarted by the next
      // informer(rdc)/list call, so the blip is self-healing.
      try {
        discovery.session.dropInformer(key);
      } catch (RuntimeException e) {
        log.debug(
            "dropping stale informer for {} failed on {}", key, discovery.session.context(), e);
      }
    }
  }

  /**
   * Test seam — invoked inside {@link #reconcile} between the resync wait and
   * the stale-sweep's claim/live snapshot so tests can interpose a CRD ADD
   * deterministically (FIX-review-crd-discovery-r2 R2-2). No-op in production.
   */
  void beforeReconcileSweep() {}

  /**
   * Test seam — invoked inside {@link #reconcile} once per swept key, between
   * the (claim, live) snapshot and that key's release, so tests can interpose
   * a CRD ADD re-claiming the key deterministically
   * (FIX-review-crd-discovery-r3 R3-1). No-op in production.
   */
  void beforeReconcileRelease(String key) {}

  /**
   * Test seam — invoked inside the release critical section once the
   * {@code claimedElsewhere} scan has passed and just before
   * {@code registry.deregister}, so tests can land another session's claim
   * inside the check-then-act gap deterministically
   * (FIX-review-crd-discovery-r4 R4-2). No-op in production.
   */
  void beforeReleaseDeregister(String key) {}

  /**
   * Test seam — invoked inside {@link #populate}'s back-fill loop once per
   * snapshot item, before its claim, so tests can delete the CRD between the
   * store snapshot and the claim deterministically
   * (FIX-review-crd-discovery-r4 minor-1). No-op in production.
   */
  void beforeBackfillClaim(
      SharedIndexInformer<CustomResourceDefinition> informer,
      CustomResourceDefinition crd) {}

  // ---- CRD deltas -----------------------------------------------------------

  private void onCrdDelta(SessionDiscovery discovery, ResourceDelta delta) {
    if (!(delta.payload() instanceof CustomResourceDefinition crd)) {
      return;
    }
    if (delta.type() == ResourceDelta.Type.DELETE) {
      onCrdDelete(discovery, crd);
    } else {
      register(discovery, crd);
    }
  }

  private void register(SessionDiscovery discovery, CustomResourceDefinition crd) {
    register(discovery, null, crd);
  }

  /**
   * The claim half of claim-vs-release: {@link #claimLock} serializes every
   * claim against every release site (the reconcile sweep, {@link
   * #onCrdDelete}, {@link #teardown}) service-wide
   * (FIX-review-crd-discovery-r4 R4-2). Lock order is uniformly
   * {@code claimLock} → {@code mon(discovery)}.
   *
   * @param store when non-null (the {@link #populate} back-fill), the CRD
   *     must still be present in the informer store at claim time — the
   *     snapshot was copied outside the monitor, and {@code store.remove}
   *     happens-before the DELETE delta reaches {@link #onCrdDelete} on this
   *     same monitor, so an item absent here means its delete was already
   *     handled (or is blocked behind us and will find no claim)
   *     (FIX-review-crd-discovery-r4 minor-1)
   */
  private void register(
      SessionDiscovery discovery,
      SharedIndexInformer<CustomResourceDefinition> store,
      CustomResourceDefinition crd) {
    String key = KindRegistry.dynamicKey(crd);
    if (key == null) {
      return;
    }
    String supersededWatchKey = null;
    KindDef registered = null;
    synchronized (claimLock) {
      synchronized (discovery) {
        if (discovery.retired) {
          return; // session torn down mid-delta — do not resurrect its kinds
        }
        if (store != null
            && (storeKey(crd) == null || store.getStore().getByKey(storeKey(crd)) == null)) {
          return; // deleted between the back-fill snapshot and this claim
        }
        if (!discovery.registered.contains(key) && discovery.registered.size() >= maxKinds) {
          log.warn(
              "dynamic kind cap {} reached for {}; skipping {}",
              maxKinds,
              discovery.session.context(),
              key);
          return;
        }
        // A storage-version flip re-registers the def against a different
        // group/version/plural — the superseded version's CR informer must be
        // dropped or it lingers as a second watch on the same wire kind,
        // feeding duplicate deltas to wire-kind listeners
        // (FIX-review-crd-discovery-r4 minor-2). The drop runs after the
        // locks: informer.stop() joins the informer thread, whose
        // fireDelta → register needs claimLock.
        ResourceDefinitionContext previousRdc =
            registry.resolve(key).map(KindDef::rdc).orElse(null);
        Optional<KindDef> def = registry.registerDynamic(crd);
        if (def.isEmpty()) {
          return;
        }
        registered = def.get();
        discovery.registered.add(registered.kind());
        if (previousRdc != null
            && registered.rdc() != null
            && !ClusterSession.kindKey(previousRdc)
                .equals(ClusterSession.kindKey(registered.rdc()))) {
          supersededWatchKey = ClusterSession.kindKey(previousRdc);
        }
      }
    }
    if (supersededWatchKey != null) {
      try {
        discovery.session.dropInformer(supersededWatchKey);
      } catch (RuntimeException e) {
        log.debug(
            "dropping superseded informer {} failed on {}",
            supersededWatchKey,
            discovery.session.context(),
            e);
      }
    }
    // FIX-review-crd-list-watch minor-2: a delta listener for this kind can
    // outlive its informer — a WS subscription stays attached across a CRD
    // delete→recreate (dropInformer removes the watch, not the listener) or
    // may have subscribed before the CRD existed at all. A live listener is
    // itself demand: demand-start the informer so the subscription resumes
    // without waiting for a resubscribe or table read. Without a listener
    // this stays lazy — registered kinds do not get eager watches.
    // informer() is idempotent and runs outside every lock, like the
    // dropInformer calls above.
    if (registered != null && discovery.session.hasDeltaListeners(registered.kind())) {
      try {
        registered.informer(discovery.session);
      } catch (RuntimeException e) {
        log.debug(
            "demand-starting informer for {} failed on {}",
            registered.kind(),
            discovery.session.context(),
            e);
      }
    }
  }

  /** The informer-store key for a CRD — cluster-scoped, so the bare name. */
  private static String storeKey(CustomResourceDefinition crd) {
    if (crd.getMetadata() == null || crd.getMetadata().getName() == null) {
      return null;
    }
    String namespace = crd.getMetadata().getNamespace();
    return namespace == null || namespace.isEmpty()
        ? crd.getMetadata().getName()
        : namespace + "/" + crd.getMetadata().getName();
  }

  private void onCrdDelete(SessionDiscovery discovery, CustomResourceDefinition crd) {
    String key = KindRegistry.dynamicKey(crd);
    if (key == null) {
      return;
    }
    synchronized (discovery) {
      discovery.registered.remove(key);
    }
    // Registry keys are cluster-agnostic (<plural>.<group>): a session on
    // another owner — or on a cluster where this CRD still exists — may hold
    // the same key. Only the last claimant deregisters the KindDef. claimLock
    // makes the scan + re-check + deregister atomic against claims
    // service-wide (FIX-review-crd-discovery-r4 R4-2): a claim landing before
    // the section is seen (claimedElsewhere for other discoveries, the
    // monitor re-check for a re-claim here), one landing after re-adds the
    // def via registerDynamic.
    synchronized (claimLock) {
      if (!claimedElsewhere(discovery, key)) {
        synchronized (discovery) {
          if (!discovery.registered.contains(key)) {
            registry.deregister(key);
          }
        }
      }
    }
    // Tear down any informer watching this kind's CRs (REQ-104.3 teardown seam).
    ResourceDefinitionContext rdc = KindRegistry.rdcFor(crd);
    if (rdc != null) {
      try {
        discovery.session.dropInformer(ClusterSession.kindKey(rdc));
      } catch (RuntimeException e) {
        log.debug("dropping informer for {} failed on {}", key, discovery.session.context(), e);
      }
    }
  }

  // ---- diagnostics/teardown ----------------------------------------------------

  /** Sessions currently under CRD discovery — asserted by tests. */
  int discoveredSessionCount() {
    return sessions.size();
  }

  /**
   * Whether the (owner, context) session currently claims {@code kindKey} —
   * i.e. this session's discovery registered it. The {@link KindRegistry} is
   * global, so this is the scoping signal for consumers that must only
   * advertise kinds actually present on the caller's own cluster
   * ({@code KindsController}, FIX-review-crd-list-watch minor-1); also
   * asserted by tests.
   */
  public boolean claims(String owner, String context, String kindKey) {
    SessionDiscovery discovery = sessions.get(new SessionKey(owner, context));
    if (discovery == null) {
      return false;
    }
    synchronized (discovery) {
      return discovery.registered.contains(kindKey);
    }
  }

  @Override
  public void destroy() {
    connectionListenerDetach.run();
    resyncPool.shutdownNow();
    sessions.values().forEach(this::teardown);
    sessions.clear();
  }
}
