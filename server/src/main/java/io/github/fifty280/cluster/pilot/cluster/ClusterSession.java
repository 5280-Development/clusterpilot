package io.github.fifty280.cluster.pilot.cluster;

import io.github.fifty280.cluster.pilot.cluster.model.ProtectionState;
import io.github.fifty280.cluster.pilot.cluster.model.ResourceDelta;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.http.HttpClient;
import io.fabric8.kubernetes.client.http.HttpRequest;
import io.fabric8.kubernetes.client.informers.ExceptionHandler;
import io.fabric8.kubernetes.client.informers.ResourceEventHandler;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * REQ-002.3 — one connected cluster: its {@link KubernetesClient}, the shared
 * informer registry (one informer per watched kind, lazily created), the
 * informer-backed cache, and the {@link ResourceDelta} / health hooks consumed
 * by the connection manager and (later) the WebSocket plumbing.
 *
 * <p>The session survives reconnects: {@link #attachClient(KubernetesClient)}
 * swaps in a recovered client and re-establishes every registered informer,
 * whose initial list resyncs the cache. Delta listeners registered via
 * {@link #addDeltaListener} are re-attached automatically.
 */
public class ClusterSession implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(ClusterSession.class);

  /** Connectivity probe deadline for one health check. */
  private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(2);

  private final String context;
  private volatile ProtectionState protection;
  private volatile KubernetesClient client;

  private final Map<String, KindWatch<?>> watches = new ConcurrentHashMap<>();
  private final Map<String, List<Consumer<ResourceDelta>>> deltaListeners =
      new ConcurrentHashMap<>();
  private final Object lifecycleLock = new Object();
  private ScheduledFuture<?> healthTask;
  private volatile boolean closed;

  public ClusterSession(String context, ProtectionState protection, KubernetesClient client) {
    this.context = context;
    this.protection = protection;
    this.client = client;
  }

  public String context() {
    return context;
  }

  public ProtectionState protection() {
    return protection;
  }

  void protection(ProtectionState protection) {
    this.protection = protection;
  }

  /** The live client. Replaced on reconnect — do not cache the reference. */
  public KubernetesClient client() {
    return client;
  }

  /**
   * Returns the shared informer for a resource kind, starting it on first use.
   * The informer keeps the cache current from watch events — no re-list is
   * issued for subsequent reads.
   */
  public <T extends HasMetadata> SharedIndexInformer<T> informer(Class<T> type) {
    String key = kindKey(type);
    SharedIndexInformer<T> informer;
    do {
      @SuppressWarnings("unchecked")
      KindWatch<T> watch =
          (KindWatch<T>) watches.computeIfAbsent(key, k -> new KindWatch<>(key, type));
      // null → dropInformer unmapped the watch between lookup and start;
      // re-resolve so the caller lands on the watch now owning the key.
      informer = start(key, watch);
    } while (informer == null);
    return informer;
  }

  /**
   * The shared informer for a CRD-described resource (REQ-104.1/REQ-104.3).
   * Every CRD watches {@link GenericKubernetesResource}, so a {@code Class}
   * key can't tell them apart — dynamic watches are keyed by
   * {@link #kindKey(ResourceDefinitionContext) group/version/plural} while
   * their deltas carry the wire kind {@code <plural>.<group>} (matching the
   * dynamic {@code KindDef.kind()}), so delta subscribers address them exactly
   * like static kinds.
   */
  public SharedIndexInformer<GenericKubernetesResource> informer(
      ResourceDefinitionContext rdc) {
    String key = kindKey(rdc);
    SharedIndexInformer<GenericKubernetesResource> informer;
    do {
      @SuppressWarnings("unchecked")
      KindWatch<GenericKubernetesResource> watch =
          (KindWatch<GenericKubernetesResource>)
              watches.computeIfAbsent(
                  key,
                  k ->
                      new KindWatch<>(
                          dynamicKind(rdc), GenericKubernetesResource.class, rdc));
      informer = start(key, watch);
    } while (informer == null);
    return informer;
  }

  /**
   * Stops and forgets the <b>dynamic</b> watch registered under {@code
   * kindKey} — either the {@code group/version/plural} watch key from
   * {@link #kindKey(ResourceDefinitionContext)} or the wire/delta kind
   * ({@code <plural>.<group>}). Used to tear a CR informer down when its CRD
   * disappears; static (core-type) watches are never dropped here — a bare
   * plural like {@code "pods"} is a no-op rather than killing the shared
   * informer. A later {@link #informer} call for the same resource starts a
   * fresh watch.
   */
  public void dropInformer(String kindKey) {
    if (kindKey == null) {
      return;
    }
    synchronized (lifecycleLock) {
      String mapKey = kindKey;
      KindWatch<?> watch = watches.get(mapKey);
      if (watch == null && kindKey.indexOf('.') >= 0) {
        // Wire-kind spelling (<plural>.<group>) — find the g/v/p watch whose
        // deltas carry it. A dot-less key can't spell a wire kind, so static
        // plurals never reach this scan either.
        for (Map.Entry<String, KindWatch<?>> e : watches.entrySet()) {
          if (kindKey.equals(e.getValue().kind)) {
            mapKey = e.getKey();
            watch = e.getValue();
            break;
          }
        }
      }
      if (watch != null && watch.rdc != null) {
        watches.remove(mapKey, watch);
        synchronized (watch) {
          stopInformer(watch);
        }
        log.debug("dropped informer for {} on context {}", kindKey, context);
      }
    }
  }

  /**
   * The watch-map key for a dynamic resource: {@code group/version/plural}
   * (e.g. {@code "example.com/v1/widgets"}) — the only form that distinguishes
   * CRDs sharing {@link GenericKubernetesResource} as their type.
   */
  public static String kindKey(ResourceDefinitionContext rdc) {
    return rdc.getGroup() + "/" + rdc.getVersion() + "/" + rdc.getPlural();
  }

  private <T extends HasMetadata> SharedIndexInformer<T> start(String key, KindWatch<T> watch) {
    // lifecycleLock before the watch lock — the same order attachClient() and
    // close() take them — so the closed-check + informer start is serialized
    // against the client swap. Without it a caller landing mid-attachClient
    // could start an informer on the about-to-be-closed client and leave this
    // watch permanently stale.
    synchronized (lifecycleLock) {
      synchronized (watch) {
        if (closed) {
          throw new IllegalStateException("session for context " + context + " is closed");
        }
        if (watches.get(key) != watch) {
          // dropInformer removed this watch between the caller's map lookup
          // and the lock — starting it now would orphan an informer nothing
          // tracks (close/attachClient/dropInformer iterate the map). null
          // tells the caller to re-resolve the watch owning the key.
          return null;
        }
        if (watch.informer == null) {
          watch.informer = startInformer(watch);
        }
        return watch.informer;
      }
    }
  }

  /** Cache read — served entirely from the informer store, never an API call. */
  public <T extends HasMetadata> List<T> list(Class<T> type) {
    return List.copyOf(informer(type).getStore().list());
  }

  /** Cache read for a CRD-described resource — the informer store, never a re-list. */
  public List<GenericKubernetesResource> list(ResourceDefinitionContext rdc) {
    return List.copyOf(informer(rdc).getStore().list());
  }

  /**
   * Subscribes to informer deltas for a kind. {@code kind} is the lowercase
   * plural resource name (e.g. {@code "configmaps"}, {@code "pods"}), matching
   * {@link ResourceDelta#kind()}. Listeners may be registered before the
   * informer exists and survive reconnects.
   *
   * <p>Deltas flow only once an informer for {@code kind} is actually running
   * — subscribing for a kind nobody watches never fires. The kind→{@code
   * Class} resolution that starts those informers comes from the resource
   * KindRegistry (IMPL-resource-table-dto). Listeners run on the informer
   * thread and must be non-blocking.
   *
   * @return detach handle — run it to remove this listener (idempotent)
   */
  public Runnable addDeltaListener(String kind, Consumer<ResourceDelta> listener) {
    List<Consumer<ResourceDelta>> listeners =
        deltaListeners.computeIfAbsent(
            kind.toLowerCase(), k -> new CopyOnWriteArrayList<>());
    listeners.add(listener);
    return () -> listeners.remove(listener);
  }

  /** Typed convenience overload of {@link #addDeltaListener(String, Consumer)}. */
  public <T extends HasMetadata> Runnable addDeltaListener(
      Class<T> type, Consumer<ResourceDelta> listener) {
    return addDeltaListener(kindKey(type), listener);
  }

  /**
   * Whether at least one delta listener is currently attached for {@code
   * kind} (the same lowercase-plural spelling {@link #addDeltaListener}
   * keys). Listeners outlive the informers that feed them — a dropped
   * dynamic informer leaves its listeners behind — so this is the demand
   * signal for restarting a CR watch when its kind re-registers
   * (FIX-review-crd-list-watch minor-2).
   */
  public boolean hasDeltaListeners(String kind) {
    List<Consumer<ResourceDelta>> listeners = deltaListeners.get(kind.toLowerCase());
    return listeners != null && !listeners.isEmpty();
  }

  /**
   * Periodic connectivity probe (GET {@code /version}); any HTTP response —
   * even an error status — proves reachability. Invokes {@code onUnhealthy}
   * once a probe fails; the caller is expected to stop the task and start
   * recovery.
   */
  public void startHealthCheck(
      ScheduledExecutorService scheduler, Duration interval, Runnable onUnhealthy) {
    synchronized (lifecycleLock) {
      stopHealthCheckLocked();
      healthTask =
          scheduler.scheduleWithFixedDelay(
              () -> {
                if (!closed && !probe()) {
                  onUnhealthy.run();
                }
              },
              interval.toMillis(),
              interval.toMillis(),
              TimeUnit.MILLISECONDS);
    }
  }

  public void stopHealthCheck() {
    synchronized (lifecycleLock) {
      stopHealthCheckLocked();
    }
  }

  /**
   * Swaps in a recovered client after a reconnect: old informers are stopped,
   * the old client closed, and every registered kind's informer is
   * re-established on the new client (its initial list resyncs the cache).
   */
  public void attachClient(KubernetesClient newClient) {
    synchronized (lifecycleLock) {
      if (closed) {
        newClient.close();
        return;
      }
      for (KindWatch<?> watch : watches.values()) {
        synchronized (watch) {
          stopInformer(watch);
        }
      }
      KubernetesClient old = client;
      client = newClient;
      if (old != null) {
        old.close();
      }
      for (KindWatch<?> watch : watches.values()) {
        restartInformer(watch);
      }
    }
  }

  private <T extends HasMetadata> void restartInformer(KindWatch<T> watch) {
    synchronized (watch) {
      if (watch.informer == null && !closed) {
        watch.informer = startInformer(watch);
      }
    }
  }

  private <T extends HasMetadata> SharedIndexInformer<T> startInformer(KindWatch<T> watch) {
    SharedIndexInformer<T> informer;
    if (watch.rdc != null) {
      // CRD-described resource: the shared informer factory can't key on
      // GenericKubernetesResource alone, so the informer comes from the
      // generic resource operation bound to the CRD's group/version/plural.
      @SuppressWarnings("unchecked")
      SharedIndexInformer<T> dynamic =
          (SharedIndexInformer<T>)
              client
                  .genericKubernetesResources(watch.rdc)
                  .inAnyNamespace()
                  .runnableInformer(0L);
      informer = dynamic;
    } else {
      informer = client.informers().sharedIndexInformerFor(watch.type, 0L);
    }
    informer.addEventHandler(
        new ResourceEventHandler<>() {
          @Override
          public void onAdd(T item) {
            fireDelta(watch, ResourceDelta.Type.ADD, item);
          }

          @Override
          public void onUpdate(T oldItem, T newItem) {
            fireDelta(watch, ResourceDelta.Type.UPDATE, newItem);
          }

          @Override
          public void onDelete(T item, boolean deletedFinalStateUnknown) {
            fireDelta(watch, ResourceDelta.Type.DELETE, item);
          }
        });
    // fabric8's default ExceptionHandler declines to retry after a terminal
    // watch failure (WatcherException) once the initial list has completed —
    // e.g. a persistently undecodable event exhausting the watch manager's
    // internal reconnect limit — which stops the reflector permanently:
    // every later event for this kind silently drops until the session
    // reconnects. Always retry instead: reconnect() relists (a fresh
    // resourceVersion skips the poisoned event) and re-watches. Must be set
    // before start().
    informer.exceptionHandler(
        (synced, failure) -> {
          log.warn(
              "watch for {} on {} failed{} - relisting and rewatching",
              watch.kind,
              context,
              ExceptionHandler.isDeserializationException(failure)
                  ? " (undecodable watch event)"
                  : "",
              failure);
          return true;
        });
    // Async start on both paths — informer.run() would block on the initial
    // LIST while this method holds lifecycleLock (and the watch lock),
    // stalling close()/attachClient()/unrelated informer starts behind a
    // network round-trip when the API server is slow or half-dead.
    informer.start();
    log.debug("started informer for {} on context {}", watch.kind, context);
    return informer;
  }

  private void fireDelta(KindWatch<?> watch, ResourceDelta.Type type, HasMetadata item) {
    HasMetadata meta = item;
    ResourceDelta delta =
        new ResourceDelta(
            type,
            watch.kind,
            meta.getMetadata() != null ? meta.getMetadata().getNamespace() : null,
            meta.getMetadata() != null ? meta.getMetadata().getName() : null,
            meta.getMetadata() != null ? meta.getMetadata().getUid() : null,
            item);
    for (Consumer<ResourceDelta> listener :
        deltaListeners.getOrDefault(watch.kind, List.of())) {
      try {
        listener.accept(delta);
      } catch (RuntimeException e) {
        log.warn("delta listener failed for {} on {}", watch.kind, context, e);
      }
    }
  }

  private void stopInformer(KindWatch<?> watch) {
    if (watch.informer != null) {
      try {
        watch.informer.stop();
      } catch (RuntimeException e) {
        log.debug("informer stop failed for {} on {}", watch.kind, context, e);
      }
      watch.informer = null;
    }
  }

  /** Connectivity probe against this session's current client. */
  public boolean probe() {
    return probe(client);
  }

  /**
   * GET {@code /version} through the client's HTTP stack. Any HTTP response
   * means the API server is reachable; an I/O failure or timeout means it is
   * not.
   */
  public static boolean probe(KubernetesClient client) {
    try {
      HttpClient http = client.getHttpClient();
      String url = client.getConfiguration().getMasterUrl() + "version";
      HttpRequest request = http.newHttpRequestBuilder().uri(url).build();
      http.sendAsync(request, String.class)
          .get(PROBE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    } catch (Exception e) {
      return false;
    }
  }

  @Override
  public void close() {
    synchronized (lifecycleLock) {
      closed = true;
      stopHealthCheckLocked();
      for (KindWatch<?> watch : watches.values()) {
        synchronized (watch) {
          stopInformer(watch);
        }
      }
      KubernetesClient c = client;
      if (c != null) {
        c.close();
      }
    }
  }

  public boolean isClosed() {
    return closed;
  }

  /**
   * The watch-map keys currently held ({@code group/version/plural} for
   * dynamic kinds, the lowercase plural for static ones) — asserted by tests.
   */
  public Set<String> informerKeys() {
    return Set.copyOf(watches.keySet());
  }

  private void stopHealthCheckLocked() {
    if (healthTask != null) {
      healthTask.cancel(false);
      healthTask = null;
    }
  }

  private static <T extends HasMetadata> String kindKey(Class<T> type) {
    return HasMetadata.getPlural(type).toLowerCase();
  }

  /**
   * The wire/delta kind for a dynamic resource: {@code <plural>.<group>} —
   * the same spelling {@code KindRegistry.dynamicKey} gives the KindDef, so
   * delta subscribers and registry consumers share one key space.
   */
  private static String dynamicKind(ResourceDefinitionContext rdc) {
    String plural = rdc.getPlural().toLowerCase();
    return rdc.getGroup() == null || rdc.getGroup().isEmpty()
        ? plural
        : plural + "." + rdc.getGroup();
  }

  private static final class KindWatch<T extends HasMetadata> {
    final String kind;
    final Class<T> type;
    final ResourceDefinitionContext rdc;
    volatile SharedIndexInformer<T> informer;

    KindWatch(String kind, Class<T> type) {
      this(kind, type, null);
    }

    KindWatch(String kind, Class<T> type, ResourceDefinitionContext rdc) {
      this.kind = kind;
      this.type = type;
      this.rdc = rdc;
    }
  }
}
