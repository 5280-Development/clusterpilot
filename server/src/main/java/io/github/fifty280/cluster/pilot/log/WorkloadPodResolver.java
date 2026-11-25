package io.github.fifty280.cluster.pilot.log;

import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.LabelSelector;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodCondition;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.ReplicaSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * REQ-204.1 — resolves a log source {@code {namespace, source, name}} to its
 * ready {@link Pod} set entirely from {@link ClusterSession} informer caches
 * ({@code session.list(...)}) — never a {@code client.*.list()} fan-out, so
 * resolution carries no per-subscribe API round-trip.
 *
 * <p><b>Sources.</b> {@code "pods"} keeps pod semantics: the named pod
 * resolves when it can have logs — Ready or a terminal phase (a Pending
 * pod's spec exists but nothing has run). Workload sources
 * ({@code "deployments"|"replicasets"|"statefulsets"|"daemonsets"|"jobs"})
 * resolve to the namespace's <i>ready</i> pods matching the workload's
 * {@code spec.selector.matchLabels}, falling back to owner-reference chains
 * (pod → ReplicaSet → controller) for selector-less workloads such as Jobs.
 *
 * <p><b>Cold caches.</b> Reads demand-start informers; a fresh session's
 * store is empty until the initial list lands, so each informer this
 * resolution touches gets the same bounded {@link #SYNC_WAIT} wait
 * {@code NamespaceOverviewService} uses. The wait must run on a caller
 * thread (subscription starter, request thread) — never inside a delta
 * listener callback, where blocking could deadlock the informer mid-sync.
 *
 * <p>Shared with IMPL-log-histogram-server, which reuses this seam read-only
 * for workload targets.
 */
@Component
public class WorkloadPodResolver {

  private static final Logger log = LoggerFactory.getLogger(WorkloadPodResolver.class);

  /** Max wait for an informer's initial list before resolving with what the store has. */
  private static final Duration SYNC_WAIT = Duration.ofSeconds(10);

  /** The log-source spelling a direct pod subscription uses. */
  public static final String POD_SOURCE = "pods";

  /** The workload kinds the {@code source} spellings resolve to. */
  private static final Map<String, Class<? extends HasMetadata>> WORKLOAD_TYPES =
      Map.of(
          "deployments", Deployment.class,
          "replicasets", ReplicaSet.class,
          "statefulsets", StatefulSet.class,
          "daemonsets", DaemonSet.class,
          "jobs", Job.class);

  /**
   * Whether {@code source} names one of the workload spellings {@link
   * #resolve} fans out on (any case) — lets callers fail fast before
   * doing attach work a failed resolve would have to unwind.
   */
  public static boolean isWorkloadSource(String source) {
    return source != null && WORKLOAD_TYPES.containsKey(source.toLowerCase(Locale.ROOT));
  }

  /**
   * The current ready pod set for {@code source}/{@code name} in
   * {@code namespace}, read from {@code session}'s informer caches. An
   * unknown source is rejected; a missing workload or an empty ready set
   * resolves to {@code List.of()}.
   *
   * @throws IllegalArgumentException {@code source} is null or names no
   *     supported kind
   */
  public List<Pod> resolve(
      ClusterSession session, String namespace, String source, String name) {
    String src = source == null ? null : source.toLowerCase(Locale.ROOT);
    if (src == null || (!POD_SOURCE.equals(src) && !WORKLOAD_TYPES.containsKey(src))) {
      throw new IllegalArgumentException("unknown source: " + source);
    }
    awaitSync(session.informer(Pod.class));
    if (POD_SOURCE.equals(src)) {
      return session.list(Pod.class).stream()
          .filter(
              pod ->
                  isNamed(pod, namespace, name) && (isReady(pod) || isTerminal(pod)))
          .toList();
    }
    HasMetadata workload = findWorkload(session, namespace, src, name);
    if (workload == null) {
      return List.of();
    }
    Map<String, String> selector = selectorOf(workload);
    List<Pod> ready =
        session.list(Pod.class).stream()
            .filter(pod -> namespace.equals(namespaceOf(pod)) && isReady(pod))
            .toList();
    if (selector != null && !selector.isEmpty()) {
      return ready.stream().filter(pod -> labelMatches(selector, pod)).toList();
    }
    // Selector-less workloads (Jobs, un-labeled fixtures) resolve by owner
    // chain — the ReplicaSet hop needs its own informer synced.
    awaitSync(session.informer(ReplicaSet.class));
    List<ReplicaSet> replicaSets = session.list(ReplicaSet.class);
    return ready.stream()
        .filter(pod -> ownedBy(replicaSets, pod, workload))
        .toList();
  }

  // ---- workloads --------------------------------------------------------------

  private static HasMetadata findWorkload(
      ClusterSession session, String namespace, String source, String name) {
    Class<? extends HasMetadata> type = workloadType(source);
    awaitSync(session.informer(type));
    return session.list(type).stream()
        .filter(w -> isNamed(w, namespace, name))
        .findFirst()
        .orElse(null);
  }

  private static Class<? extends HasMetadata> workloadType(String source) {
    Class<? extends HasMetadata> type = WORKLOAD_TYPES.get(source);
    if (type == null) {
      throw new IllegalArgumentException("unknown source: " + source);
    }
    return type;
  }

  private static Map<String, String> selectorOf(HasMetadata workload) {
    return switch (workload) {
      case Deployment d -> matchLabels(d.getSpec() != null ? d.getSpec().getSelector() : null);
      case ReplicaSet r -> matchLabels(r.getSpec() != null ? r.getSpec().getSelector() : null);
      case StatefulSet s -> matchLabels(s.getSpec() != null ? s.getSpec().getSelector() : null);
      case DaemonSet d -> matchLabels(d.getSpec() != null ? d.getSpec().getSelector() : null);
      case Job j -> matchLabels(j.getSpec() != null ? j.getSpec().getSelector() : null);
      default -> Map.of();
    };
  }

  /**
   * {@code selector.matchLabels} when both are present — a missing spec
   * or selector means selector-less (owner-chain fallback), never an
   * exception that could mask a real NPE elsewhere in the switch.
   */
  private static Map<String, String> matchLabels(LabelSelector selector) {
    return selector != null ? selector.getMatchLabels() : Map.of();
  }

  private static boolean labelMatches(Map<String, String> selector, Pod pod) {
    Map<String, String> labels =
        pod.getMetadata() != null ? pod.getMetadata().getLabels() : null;
    return labels != null
        && selector.entrySet().stream()
            .allMatch(e -> e.getValue().equals(labels.get(e.getKey())));
  }

  // ---- owner chains -------------------------------------------------------------

  /** Owner-reference resolution for selector-less workloads (e.g. Jobs). */
  private static boolean ownedBy(
      List<ReplicaSet> replicaSets, Pod pod, HasMetadata workload) {
    List<OwnerReference> owners =
        pod.getMetadata() != null && pod.getMetadata().getOwnerReferences() != null
            ? pod.getMetadata().getOwnerReferences()
            : List.of();
    for (OwnerReference ref : owners) {
      if (isRef(ref, workload)) {
        return true;
      }
      // Pod → ReplicaSet → Deployment: one intermediate hop.
      if ("ReplicaSet".equals(ref.getKind())) {
        ReplicaSet rs = findByName(replicaSets, namespaceOf(pod), ref.getName());
        if (rs != null
            && rs.getMetadata() != null
            && rs.getMetadata().getOwnerReferences() != null
            && rs.getMetadata().getOwnerReferences().stream()
                .anyMatch(r -> isRef(r, workload))) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean isRef(OwnerReference ref, HasMetadata workload) {
    return workload.getMetadata().getName().equals(ref.getName())
        && HasMetadata.getKind(workload.getClass()).equals(ref.getKind());
  }

  private static ReplicaSet findByName(
      List<ReplicaSet> replicaSets, String namespace, String name) {
    return replicaSets.stream()
        .filter(rs -> isNamed(rs, namespace, name))
        .findFirst()
        .orElse(null);
  }

  // ---- pod readiness --------------------------------------------------------------
  // Shared semantics: the pods source and workload resolution must agree
  // on what counts as ready — LogService delegates here so there is one
  // definition (FIX-review-workload-logs-server minor-5).

  static boolean isReady(Pod pod) {
    if (pod.getStatus() == null) {
      return false;
    }
    if (pod.getStatus().getConditions() != null) {
      for (PodCondition c : pod.getStatus().getConditions()) {
        if ("Ready".equals(c.getType())) {
          return "True".equals(c.getStatus());
        }
      }
    }
    // No Ready condition — fall back to all containers reporting ready.
    var statuses = pod.getStatus().getContainerStatuses();
    return statuses != null
        && !statuses.isEmpty()
        && statuses.stream().allMatch(s -> Boolean.TRUE.equals(s.getReady()));
  }

  static boolean isTerminal(Pod pod) {
    String phase = pod.getStatus() != null ? pod.getStatus().getPhase() : null;
    return "Succeeded".equals(phase) || "Failed".equals(phase);
  }

  // ---- plumbing --------------------------------------------------------------

  private static boolean isNamed(HasMetadata resource, String namespace, String name) {
    return resource.getMetadata() != null
        && name.equals(resource.getMetadata().getName())
        && namespace.equals(resource.getMetadata().getNamespace());
  }

  private static String namespaceOf(HasMetadata resource) {
    return resource.getMetadata() != null ? resource.getMetadata().getNamespace() : null;
  }

  /** Bounded wait for the informer's initial list — never blocks past SYNC_WAIT. */
  private static void awaitSync(SharedIndexInformer<?> informer) {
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
