package io.github.fifty280.cluster.pilot.namespace;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.health.HealthService;
import io.github.fifty280.cluster.pilot.health.dto.HealthSummary;
import io.github.fifty280.cluster.pilot.namespace.dto.NamespaceOverview;
import io.github.fifty280.cluster.pilot.namespace.dto.NamespaceOverview.Counts;
import io.github.fifty280.cluster.pilot.namespace.dto.NamespaceOverview.Health;
import io.github.fifty280.cluster.pilot.namespace.dto.NamespaceOverview.LimitRangeEntry;
import io.github.fifty280.cluster.pilot.namespace.dto.NamespaceOverview.PvcCounts;
import io.github.fifty280.cluster.pilot.namespace.dto.NamespaceOverview.QuotaUsage;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ContainerState;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.LimitRange;
import io.fabric8.kubernetes.api.model.LimitRangeItem;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceQuota;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.networking.v1.Ingress;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * REQ-006.1 — per-selected-namespace overview aggregation over the {@link
 * ClusterSession} informer cache (SRS §3.1.4.2).
 *
 * <p>{@link #overview} answers one {@link NamespaceOverview} per requested
 * (context, namespace) pair — the UI's multi-namespace selection is fanned
 * out per context by the caller. Every read hits the informer store: the
 * first request for a context starts the informers it needs, and a bounded
 * wait for the initial sync keeps a cold-cache answer meaningful.
 *
 * <p>Failing-pod and warning-event detection is <em>reused</em> from {@link
 * HealthService} — the same findings the Health page reports, counted per
 * namespace. {@code recentRestarts} sums {@code restartCount} over container
 * statuses whose last termination finished inside {@link #RESTART_WINDOW};
 * a restart from longer ago (or with no recorded finish time) does not count.
 *
 * <p>A requested namespace absent from the cache still produces an entry —
 * with {@link NamespaceOverview#NOT_FOUND} status and empty/zero fields —
 * so a just-deleted selection renders explicitly rather than vanishing.
 */
@org.springframework.stereotype.Service
public class NamespaceOverviewService {

  private static final Logger log = LoggerFactory.getLogger(NamespaceOverviewService.class);

  /** Max wait for an informer's initial list before answering with what we have. */
  private static final Duration SYNC_WAIT = Duration.ofSeconds(10);

  /** A termination inside this window counts as a "recent" restart. */
  private static final Duration RESTART_WINDOW = Duration.ofHours(24);

  /** Kinds whose informers this aggregation needs, in sync order. */
  private static final List<Class<? extends HasMetadata>> KINDS =
      List.of(
          Namespace.class,
          ResourceQuota.class,
          LimitRange.class,
          PersistentVolumeClaim.class,
          Pod.class,
          Event.class,
          Service.class,
          Ingress.class,
          ConfigMap.class,
          Secret.class);

  private final ClusterConnectionManager connections;
  private final HealthService health;

  public NamespaceOverviewService(ClusterConnectionManager connections, HealthService health) {
    this.connections = connections;
    this.health = health;
  }

  /**
   * One overview entry per namespace in {@code namespaces} on {@code context},
   * in request order (duplicates collapsed).
   *
   * @throws UnknownConnectionException no managed connection for the context
   */
  public List<NamespaceOverview> overview(String context, List<String> namespaces) {
    ClusterSession session =
        connections
            .session(context)
            .orElseThrow(() -> new UnknownConnectionException(context));

    // Two-phase: start every informer first (the lazy starts then proceed
    // concurrently), then run the bounded sync waits — the cold-start cost is
    // the max individual sync time, not the ~10x serialized sum.
    var informers = KINDS.stream().map(session::informer).toList();
    informers.forEach(this::awaitSync);

    Map<String, Namespace> byName = new LinkedHashMap<>();
    for (Namespace ns : session.list(Namespace.class)) {
      if (ns.getMetadata() != null && ns.getMetadata().getName() != null) {
        byName.put(ns.getMetadata().getName(), ns);
      }
    }

    // One cluster-wide health scan, bucketed per namespace — a per-namespace
    // call would rescan the whole pod/deployment/event cache N times.
    HealthSummary summary = health.summary(context, null);
    Map<String, Long> failing = countsByNamespace(summary, HealthSummary.FAILING_PODS);
    Map<String, Long> warnings = countsByNamespace(summary, HealthSummary.WARNING_EVENTS);

    // Filter before dedup: List.copyOf would NPE on a null element before
    // the defensive filter could run. distinct() preserves request order.
    return namespaces.stream()
        .filter(ns -> ns != null && !ns.isBlank())
        .distinct()
        .map(ns -> aggregate(session, context, ns, byName.get(ns), failing, warnings))
        .toList();
  }

  // ------------------------------------------------------------------ per-namespace aggregation

  private NamespaceOverview aggregate(
      ClusterSession session,
      String context,
      String name,
      Namespace namespace,
      Map<String, Long> failingPods,
      Map<String, Long> warningEvents) {
    if (namespace == null) {
      return new NamespaceOverview(
          context,
          name,
          NamespaceOverview.NOT_FOUND,
          null,
          Map.of(),
          Map.of(),
          List.of(),
          List.of(),
          new PvcCounts(0, 0, 0, 0, 0),
          new Health(0, 0, 0),
          new Counts(0, 0, 0, 0));
    }

    var meta = namespace.getMetadata();
    return new NamespaceOverview(
        context,
        name,
        namespace.getStatus() != null ? namespace.getStatus().getPhase() : null,
        meta != null ? meta.getCreationTimestamp() : null,
        meta != null && meta.getLabels() != null ? meta.getLabels() : Map.of(),
        meta != null && meta.getAnnotations() != null ? meta.getAnnotations() : Map.of(),
        quotas(session, name),
        limitRanges(session, name),
        pvcCounts(session, name),
        health(session, name, failingPods, warningEvents),
        counts(session, name));
  }

  /** One row per (quota, resource): hard limit from spec/status, current usage. */
  private List<QuotaUsage> quotas(ClusterSession session, String namespace) {
    List<QuotaUsage> rows = new java.util.ArrayList<>();
    for (ResourceQuota quota : inNamespace(session.list(ResourceQuota.class), namespace)) {
      String quotaName = quota.getMetadata() != null ? quota.getMetadata().getName() : null;
      Map<String, Quantity> hard = new LinkedHashMap<>();
      if (quota.getSpec() != null && quota.getSpec().getHard() != null) {
        hard.putAll(quota.getSpec().getHard());
      }
      if (quota.getStatus() != null && quota.getStatus().getHard() != null) {
        hard.putAll(quota.getStatus().getHard()); // status.hard is authoritative
      }
      Map<String, Quantity> used =
          quota.getStatus() != null && quota.getStatus().getUsed() != null
              ? quota.getStatus().getUsed()
              : Map.of();
      for (String resource : new TreeMap<>(hard).keySet()) {
        rows.add(
            new QuotaUsage(
                quotaName,
                resource,
                quantity(used.get(resource)),
                quantity(hard.get(resource))));
      }
    }
    rows.sort(Comparator.comparing(QuotaUsage::quota, Comparator.nullsLast(String::compareTo)));
    return List.copyOf(rows);
  }

  /** One row per spec.limits[] item of each LimitRange in the namespace. */
  private List<LimitRangeEntry> limitRanges(ClusterSession session, String namespace) {
    List<LimitRangeEntry> rows = new java.util.ArrayList<>();
    for (LimitRange lr : inNamespace(session.list(LimitRange.class), namespace)) {
      String lrName = lr.getMetadata() != null ? lr.getMetadata().getName() : null;
      List<LimitRangeItem> items =
          lr.getSpec() != null && lr.getSpec().getLimits() != null
              ? lr.getSpec().getLimits()
              : List.of();
      for (LimitRangeItem item : items) {
        rows.add(
            new LimitRangeEntry(
                lrName,
                item.getType(),
                quantities(item.getMin()),
                quantities(item.getMax()),
                quantities(item.getDefaultRequest()),
                quantities(item.getDefault())));
      }
    }
    rows.sort(
        Comparator.comparing(LimitRangeEntry::limitRange, Comparator.nullsLast(String::compareTo)));
    return List.copyOf(rows);
  }

  /** PVC counts by status phase. */
  private PvcCounts pvcCounts(ClusterSession session, String namespace) {
    long bound = 0;
    long pending = 0;
    long lost = 0;
    long other = 0;
    long total = 0;
    for (PersistentVolumeClaim pvc :
        inNamespace(session.list(PersistentVolumeClaim.class), namespace)) {
      total++;
      String phase = pvc.getStatus() != null ? pvc.getStatus().getPhase() : null;
      switch (phase == null ? "" : phase) {
        case "Bound" -> bound++;
        case "Pending" -> pending++;
        case "Lost" -> lost++;
        default -> other++;
      }
    }
    return new PvcCounts(bound, pending, lost, other, total);
  }

  /**
   * Failing pods + warning events (pre-bucketed from the request's single
   * {@link HealthService#summary} call) + recent restarts.
   */
  private Health health(
      ClusterSession session,
      String namespace,
      Map<String, Long> failingPods,
      Map<String, Long> warningEvents) {
    return new Health(
        failingPods.getOrDefault(namespace, 0L),
        warningEvents.getOrDefault(namespace, 0L),
        recentRestarts(session, namespace));
  }

  /** Item counts of one summary category, keyed by owning namespace. */
  private static Map<String, Long> countsByNamespace(HealthSummary summary, String category) {
    return summary.sections().stream()
        .filter(s -> category.equals(s.category()))
        .flatMap(s -> s.items().stream())
        .filter(i -> i.namespace() != null)
        .collect(
            Collectors.groupingBy(HealthSummary.Item::namespace, Collectors.counting()));
  }

  /**
   * Restart totals over every container status list (app, init, ephemeral —
   * the same set {@link HealthService} inspects) whose latest recorded
   * termination finished inside {@link #RESTART_WINDOW}. The latest
   * termination lives in {@code state.terminated} while a container is
   * currently stopped, otherwise in {@code lastState.terminated}; both are
   * considered. A status with restarts but no recorded finish can't be
   * dated, so it doesn't count.
   */
  private long recentRestarts(ClusterSession session, String namespace) {
    Instant cutoff = Instant.now().minus(RESTART_WINDOW);
    long restarts = 0;
    for (Pod pod : inNamespace(session.list(Pod.class), namespace)) {
      if (pod.getStatus() == null) {
        continue;
      }
      for (ContainerStatus cs : allContainerStatuses(pod.getStatus())) {
        if (terminatedRecently(cs, cutoff)) {
          restarts += cs.getRestartCount() != null ? cs.getRestartCount() : 0;
        }
      }
    }
    return restarts;
  }

  /** App + init + ephemeral container statuses — mirrors HealthService's coverage. */
  private static List<ContainerStatus> allContainerStatuses(PodStatus status) {
    List<ContainerStatus> all = new ArrayList<>();
    if (status.getContainerStatuses() != null) {
      all.addAll(status.getContainerStatuses());
    }
    if (status.getInitContainerStatuses() != null) {
      all.addAll(status.getInitContainerStatuses());
    }
    if (status.getEphemeralContainerStatuses() != null) {
      all.addAll(status.getEphemeralContainerStatuses());
    }
    return all;
  }

  /** True when the status records a termination — current or last — inside {@code cutoff}. */
  private static boolean terminatedRecently(ContainerStatus cs, Instant cutoff) {
    for (ContainerState state : new ContainerState[] {cs.getLastState(), cs.getState()}) {
      var terminated = state != null ? state.getTerminated() : null;
      String finishedAt = terminated != null ? terminated.getFinishedAt() : null;
      if (finishedAt == null) {
        continue;
      }
      try {
        if (!Instant.parse(finishedAt).isBefore(cutoff)) {
          return true;
        }
      } catch (RuntimeException e) {
        // unparseable timestamp — ignore this state slot
      }
    }
    return false;
  }

  /** Namespace-scoped network/config object counts. */
  private Counts counts(ClusterSession session, String namespace) {
    return new Counts(
        inNamespace(session.list(Service.class), namespace).size(),
        inNamespace(session.list(Ingress.class), namespace).size(),
        inNamespace(session.list(ConfigMap.class), namespace).size(),
        inNamespace(session.list(Secret.class), namespace).size());
  }

  // ------------------------------------------------------------------ helpers

  private static <T extends HasMetadata> List<T> inNamespace(List<T> all, String namespace) {
    return all.stream().filter(r -> namespace.equals(namespaceOf(r))).toList();
  }

  private static String namespaceOf(HasMetadata resource) {
    return resource.getMetadata() != null ? resource.getMetadata().getNamespace() : null;
  }

  private static String quantity(Quantity q) {
    return q != null ? q.toString() : null;
  }

  private static Map<String, String> quantities(Map<String, Quantity> map) {
    if (map == null || map.isEmpty()) {
      return Map.of();
    }
    // Skip null keys/values rather than emitting them — Map.copyOf would
    // NPE, and one null Quantity must not 500 the whole endpoint.
    Map<String, String> out = new LinkedHashMap<>();
    map.forEach(
        (k, v) -> {
          if (k != null && v != null) {
            out.put(k, v.toString());
          }
        });
    return Collections.unmodifiableMap(out);
  }

  /** Bounded wait for the informer's initial list — never blocks past SYNC_WAIT. */
  private void awaitSync(SharedIndexInformer<?> informer) {
    long deadline = System.nanoTime() + SYNC_WAIT.toNanos();
    while (!informer.hasSynced() && System.nanoTime() < deadline) {
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
    if (!informer.hasSynced()) {
      log.warn(
          "informer for {} did not sync within {}",
          informer.getApiTypeClass().getSimpleName(),
          SYNC_WAIT);
    }
  }
}
