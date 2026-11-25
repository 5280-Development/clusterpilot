package io.github.fifty280.cluster.pilot.pf;

import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.model.ResourceDelta;
import io.fabric8.kubernetes.api.model.EndpointAddress;
import io.fabric8.kubernetes.api.model.EndpointSubset;
import io.fabric8.kubernetes.api.model.Endpoints;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectReference;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.discovery.v1.Endpoint;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointSlice;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * REQ-207.1 — per-tunnel ready-pod-set watch: subscribes to informer deltas
 * for the target's endpoint source and recomputes the ready-pod set on
 * demand. The informer is the session's shared, demand-started one — the
 * delta listener only signals "recompute now" ({@code onChange}, fired on the
 * informer thread — it must just hand off to an executor); the set itself is
 * read from the informer store (ConOps cache-first), falling back to a direct
 * client read while the informer is still seeding.
 *
 * <p><b>Watch source.</b> Service targets watch {@code EndpointSlice}
 * (slices labelled {@code kubernetes.io/service-name=<svc>} — the ready set
 * is the union of ready endpoints' pod targetRefs) and fall back to
 * {@code Endpoints} when the discovery API isn't served. Workload targets
 * have no service to key slices by, so they watch the pods matching the
 * workload's selector directly.
 *
 * <p>Relevance is namespace-wide for slices and pods: labels and readiness
 * ride inside the object, so an update that removes a pod/slice from the set
 * still fires the recompute (the collector filters anyway).
 */
final class TunnelRetargeter implements AutoCloseable {

  /** Longest a {@link #readyPods()} call waits for the informer's initial list before reading directly. */
  private static final Duration SYNC_WAIT = Duration.ofSeconds(3);

  private static final String SERVICE_NAME_LABEL = "kubernetes.io/service-name";

  private final ClusterSession session;
  private final SharedIndexInformer<? extends HasMetadata> informer;
  private final Runnable detach;
  private final Supplier<List<? extends HasMetadata>> directRead;
  private final Function<List<? extends HasMetadata>, Set<String>> readyCollector;

  private TunnelRetargeter(
      ClusterSession session,
      SharedIndexInformer<? extends HasMetadata> informer,
      Runnable detach,
      Supplier<List<? extends HasMetadata>> directRead,
      Function<List<? extends HasMetadata>, Set<String>> readyCollector) {
    this.session = session;
    this.informer = informer;
    this.detach = detach;
    this.directRead = directRead;
    this.readyCollector = readyCollector;
  }

  /**
   * Watches the target service's endpoints. {@code endpointSlices} selects
   * the discovery.v1 informer — the caller probes
   * {@code client.supports(EndpointSlice.class)} once per tunnel create; a
   * {@code false} lands on the {@code Endpoints} fallback.
   */
  static TunnelRetargeter serviceWatch(
      ClusterSession session,
      String namespace,
      String serviceName,
      boolean endpointSlices,
      Runnable onChange) {
    if (endpointSlices) {
      Runnable detach =
          session.addDeltaListener(
              "endpointslices",
              d -> {
                if (namespace.equals(d.namespace())) {
                  onChange.run();
                }
              });
      SharedIndexInformer<EndpointSlice> informer =
          startOrDetach(session, EndpointSlice.class, detach);
      return new TunnelRetargeter(
          session,
          informer,
          detach,
          () ->
              session
                  .client()
                  .discovery()
                  .v1()
                  .endpointSlices()
                  .inNamespace(namespace)
                  .withLabel(SERVICE_NAME_LABEL, serviceName)
                  .list()
                  .getItems(),
          items -> readyPodsFromSlices(items, namespace, serviceName));
    }
    Runnable detach =
        session.addDeltaListener(
            "endpoints",
            d -> {
              if (namespace.equals(d.namespace()) && serviceName.equals(d.name())) {
                onChange.run();
              }
            });
    SharedIndexInformer<Endpoints> informer = startOrDetach(session, Endpoints.class, detach);
    return new TunnelRetargeter(
        session,
        informer,
        detach,
        () -> {
          Endpoints endpoints =
              session.client().endpoints().inNamespace(namespace).withName(serviceName).get();
          return endpoints == null ? List.of() : List.of(endpoints);
        },
        items -> readyPodsFromEndpoints(items, namespace, serviceName));
  }

  /** Watches the pods matching a workload's selector — the workload-tunnel ready set. */
  static TunnelRetargeter podSelectorWatch(
      ClusterSession session,
      String namespace,
      Map<String, String> selector,
      Runnable onChange) {
    Runnable detach =
        session.addDeltaListener(
            "pods",
            d -> {
              if (namespace.equals(d.namespace())) {
                onChange.run();
              }
            });
    SharedIndexInformer<Pod> informer = startOrDetach(session, Pod.class, detach);
    return new TunnelRetargeter(
        session,
        informer,
        detach,
        () -> session.client().pods().inNamespace(namespace).list().getItems(),
        items -> readyPodsMatchingSelector(items, namespace, selector));
  }

  /**
   * Demand-starts the shared informer; a session that dies between listener
   * registration and start must not leak the listener (deltas for a kind
   * with no informer simply never fire, but the listener would still sit in
   * the session's map until close).
   */
  private static <T extends HasMetadata> SharedIndexInformer<T> startOrDetach(
      ClusterSession session, Class<T> type, Runnable detach) {
    try {
      return session.informer(type);
    } catch (RuntimeException e) {
      detach.run();
      throw e;
    }
  }

  /**
   * The target's current ready pod names. Waits (bounded) for the informer's
   * initial list so the store isn't read half-seeded; if it never syncs —
   * the API stopped serving the kind mid-watch — reads the source directly
   * instead.
   */
  Set<String> readyPods() {
    long deadline = System.nanoTime() + SYNC_WAIT.toNanos();
    while (!informer.hasSynced() && System.nanoTime() < deadline) {
      try {
        Thread.sleep(25);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    List<? extends HasMetadata> items =
        informer.hasSynced() ? informer.getStore().list() : directRead.get();
    return readyCollector.apply(items);
  }

  /** Detaches the delta listener. The shared informer stays up — other consumers may use it. */
  @Override
  public void close() {
    detach.run();
  }

  // ---- ready-set collectors -------------------------------------------------

  /**
   * Ready pods across the service's slices: an endpoint counts when
   * {@code conditions.ready} isn't explicitly {@code false} (a nil ready is
   * treated as ready — the API contract) and its {@code targetRef} names a
   * Pod.
   */
  private static Set<String> readyPodsFromSlices(
      List<? extends HasMetadata> items, String namespace, String serviceName) {
    Set<String> pods = new TreeSet<>();
    for (HasMetadata item : items) {
      if (!(item instanceof EndpointSlice slice)
          || slice.getMetadata() == null
          || !namespace.equals(slice.getMetadata().getNamespace())) {
        continue;
      }
      Map<String, String> labels = slice.getMetadata().getLabels();
      if (labels == null || !serviceName.equals(labels.get(SERVICE_NAME_LABEL))) {
        continue;
      }
      for (Endpoint endpoint : nullSafe(slice.getEndpoints())) {
        if (endpoint.getConditions() != null
            && Boolean.FALSE.equals(endpoint.getConditions().getReady())) {
          continue;
        }
        addIfPodRef(pods, endpoint.getTargetRef());
      }
    }
    return pods;
  }

  /** Ready pods from an {@code Endpoints} object's subset {@code addresses} (notReadyAddresses excluded). */
  private static Set<String> readyPodsFromEndpoints(
      List<? extends HasMetadata> items, String namespace, String serviceName) {
    Set<String> pods = new TreeSet<>();
    for (HasMetadata item : items) {
      if (!(item instanceof Endpoints endpoints)
          || endpoints.getMetadata() == null
          || !namespace.equals(endpoints.getMetadata().getNamespace())
          || !serviceName.equals(endpoints.getMetadata().getName())) {
        continue;
      }
      for (EndpointSubset subset : nullSafe(endpoints.getSubsets())) {
        for (EndpointAddress address : nullSafe(subset.getAddresses())) {
          addIfPodRef(pods, address.getTargetRef());
        }
      }
    }
    return pods;
  }

  /** Ready pods matching the workload's selector. */
  private static Set<String> readyPodsMatchingSelector(
      List<? extends HasMetadata> items, String namespace, Map<String, String> selector) {
    Set<String> pods = new TreeSet<>();
    for (HasMetadata item : items) {
      if (item instanceof Pod pod
          && pod.getMetadata() != null
          && namespace.equals(pod.getMetadata().getNamespace())
          && ServiceTargetResolver.matchesSelector(pod, selector)
          && ServiceTargetResolver.isReady(pod)) {
        pods.add(pod.getMetadata().getName());
      }
    }
    return pods;
  }

  private static void addIfPodRef(Set<String> pods, ObjectReference ref) {
    if (ref != null && ref.getName() != null && "Pod".equals(ref.getKind())) {
      pods.add(ref.getName());
    }
  }

  private static <T> List<T> nullSafe(List<T> items) {
    return items == null ? List.of() : items;
  }
}
