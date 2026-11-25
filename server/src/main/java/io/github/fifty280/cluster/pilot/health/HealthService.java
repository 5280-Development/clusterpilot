package io.github.fifty280.cluster.pilot.health;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.health.dto.HealthSummary;
import io.github.fifty280.cluster.pilot.health.dto.HealthSummary.Item;
import io.github.fifty280.cluster.pilot.health.dto.HealthSummary.KindHealth;
import io.github.fifty280.cluster.pilot.health.dto.HealthSummary.Section;
import io.fabric8.kubernetes.api.model.ContainerState;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentCondition;
import io.fabric8.kubernetes.api.model.apps.DeploymentStatus;
import io.fabric8.kubernetes.api.model.apps.ReplicaSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.batch.v1.CronJob;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * REQ-013.1 — per-cluster health aggregation over the {@link ClusterSession}
 * informer cache (ConOps §5 {@code HealthService}).
 *
 * <p>Each {@link #summary} starts the pod/deployment/event informers on first
 * use, waits a bounded time for their initial sync, then scans the cached
 * objects — O(cache), never a direct API call per request:
 *
 * <ul>
 *   <li><b>failing-pods</b> — phase {@code Failed}, a container waiting on a
 *       known-bad reason (CrashLoopBackOff, image-pull errors, …), or a
 *       container terminated non-zero → {@code critical}.
 *   <li><b>broken-deployments</b> — desired replicas &gt; 0 with fewer
 *       available than desired, or an explicit {@code Available=False} /
 *       {@code Progressing=False} condition → {@code critical} when nothing
 *       is available, {@code warning} when partially available.
 *   <li><b>warning-events</b> — core v1 Events of type {@code Warning} →
 *       {@code warning}.
 * </ul>
 *
 * Every item is attributed to its cluster ({@code context}) and namespace;
 * a healthy cluster produces three sections with empty item lists.
 */
@Service
public class HealthService {

  private static final Logger log = LoggerFactory.getLogger(HealthService.class);

  /** Max wait for an informer's initial list before answering with what we have. */
  private static final Duration SYNC_WAIT = Duration.ofSeconds(10);

  /** Container waiting reasons that mark a pod as failing. */
  private static final Set<String> BAD_WAITING_REASONS =
      Set.of(
          "CrashLoopBackOff",
          "ImagePullBackOff",
          "ErrImagePull",
          "InvalidImageName",
          "CreateContainerConfigError",
          "CreateContainerError",
          "RunContainerError");

  /** Terminated reasons that mark a pod as failing even at exit code 0. */
  private static final Set<String> BAD_TERMINATED_REASONS =
      Set.of("Error", "OOMKilled", "ContainerCannotRun", "DeadlineExceeded");

  /** Kinds scanned for health cards (informers started + awaited together). */
  private static final List<Class<? extends HasMetadata>> SCANNED_KINDS =
      List.of(
          Pod.class,
          Deployment.class,
          StatefulSet.class,
          DaemonSet.class,
          ReplicaSet.class,
          Job.class,
          CronJob.class,
          PersistentVolumeClaim.class,
          Event.class);

  /** Event involvedObject kind → card kind (lowercase plural). */
  private static final Map<String, String> INVOLVED_TO_PLURAL =
      Map.ofEntries(
          Map.entry("Pod", "pods"),
          Map.entry("Deployment", "deployments"),
          Map.entry("StatefulSet", "statefulsets"),
          Map.entry("DaemonSet", "daemonsets"),
          Map.entry("ReplicaSet", "replicasets"),
          Map.entry("Job", "jobs"),
          Map.entry("CronJob", "cronjobs"),
          Map.entry("PersistentVolumeClaim", "persistentvolumeclaims"));

  /** Critical findings first, then namespace/name for stable ordering. */
  private static final Comparator<Item> ITEM_ORDER =
      Comparator.comparing((Item i) -> HealthSummary.CRITICAL.equals(i.severity()) ? 0 : 1)
          .thenComparing(Item::namespace, Comparator.nullsLast(String::compareTo))
          .thenComparing(Item::name, Comparator.nullsLast(String::compareTo));

  private final ClusterConnectionManager connections;

  public HealthService(ClusterConnectionManager connections) {
    this.connections = connections;
  }

  /**
   * The health summary for {@code context}, optionally restricted to one
   * {@code namespace}.
   *
   * @throws UnknownConnectionException no managed connection for the context
   */
  public HealthSummary summary(String context, String namespace) {
    ClusterSession session =
        connections
            .session(context)
            .orElseThrow(() -> new UnknownConnectionException(context));

    // Start every informer before awaiting any — the initial lists run
    // concurrently, so one slow kind never serialises the sync wait.
    SCANNED_KINDS.forEach(session::informer);
    SCANNED_KINDS.stream().map(session::informer).forEach(this::awaitSync);

    List<Pod> pods = inNamespace(session.list(Pod.class), namespace);
    List<Deployment> deployments = inNamespace(session.list(Deployment.class), namespace);
    List<StatefulSet> statefulsets = inNamespace(session.list(StatefulSet.class), namespace);
    List<DaemonSet> daemonsets = inNamespace(session.list(DaemonSet.class), namespace);
    List<ReplicaSet> replicasets = inNamespace(session.list(ReplicaSet.class), namespace);
    List<Job> jobs = inNamespace(session.list(Job.class), namespace);
    List<CronJob> cronjobs = inNamespace(session.list(CronJob.class), namespace);
    List<PersistentVolumeClaim> pvcs =
        inNamespace(session.list(PersistentVolumeClaim.class), namespace);
    List<Event> events = inNamespace(session.list(Event.class), namespace);

    Map<String, Map<String, Long>> eventsByKind = eventsByInvolvedKind(events);

    return new HealthSummary(
        context,
        List.of(
            new Section(
                HealthSummary.FAILING_PODS,
                items(pods, HealthService::podFinding, "pods", context)),
            new Section(
                HealthSummary.BROKEN_DEPLOYMENTS,
                items(
                    deployments,
                    HealthService::deploymentFinding,
                    "deployments",
                    context)),
            new Section(
                HealthSummary.WARNING_EVENTS,
                items(events, HealthService::eventFinding, "events", context))),
        List.of(
            card("pods", pods, p -> podFinding(p).isPresent(), eventsByKind),
            card(
                "deployments",
                deployments,
                d -> deploymentFinding(d).isPresent(),
                eventsByKind),
            card(
                "statefulsets",
                statefulsets,
                HealthService::statefulsetUnhealthy,
                eventsByKind),
            card("daemonsets", daemonsets, HealthService::daemonsetUnhealthy, eventsByKind),
            card("replicasets", replicasets, HealthService::replicasetUnhealthy, eventsByKind),
            card("jobs", jobs, HealthService::jobUnhealthy, eventsByKind),
            card("cronjobs", cronjobs, c -> false, eventsByKind),
            card(
                "persistentvolumeclaims",
                pvcs,
                HealthService::pvcUnhealthy,
                eventsByKind),
            eventsCard(events)));
  }

  /** Snapshotted health items for one kind — sorted, attributed findings. */
  private static <T extends HasMetadata> List<Item> items(
      List<T> resources, FindingExtractor<T> extractor, String kind, String context) {
    return resources.stream()
        .map(extractor::find)
        .flatMap(Optional::stream)
        .map(f -> new Item(context, f.namespace(), f.name(), kind, f.severity(), f.reason(), f.message()))
        .sorted(ITEM_ORDER)
        .toList();
  }

  /** One kind card: total split by the unhealthy predicate, plus its events. */
  private static <T extends HasMetadata> KindHealth card(
      String kind,
      List<T> resources,
      Predicate<T> unhealthy,
      Map<String, Map<String, Long>> eventsByKind) {
    long bad = resources.stream().filter(unhealthy).count();
    return new KindHealth(
        kind,
        resources.size(),
        resources.size() - bad,
        bad,
        eventsByKind.getOrDefault(kind, Map.of()));
  }

  /**
   * The events card — total events with Warning counting as unhealthy and
   * the full type histogram as its own severity breakdown.
   */
  private static KindHealth eventsCard(List<Event> events) {
    Map<String, Long> byType = new TreeMap<>();
    for (Event e : events) {
      byType.merge(e.getType() != null ? e.getType() : "Normal", 1L, Long::sum);
    }
    long warnings = byType.getOrDefault("Warning", 0L);
    return new KindHealth("events", events.size(), events.size() - warnings, warnings, byType);
  }

  /** Buckets event type counts by the card kind of each involvedObject. */
  private static Map<String, Map<String, Long>> eventsByInvolvedKind(List<Event> events) {
    Map<String, Map<String, Long>> byKind = new HashMap<>();
    for (Event e : events) {
      if (e.getInvolvedObject() == null) {
        continue;
      }
      String plural = INVOLVED_TO_PLURAL.get(e.getInvolvedObject().getKind());
      if (plural == null) {
        continue;
      }
      byKind
          .computeIfAbsent(plural, k -> new TreeMap<>())
          .merge(e.getType() != null ? e.getType() : "Normal", 1L, Long::sum);
    }
    return byKind;
  }

  private static <T extends HasMetadata> List<T> inNamespace(
      List<T> resources, String namespace) {
    return resources.stream()
        .filter(r -> namespace == null || namespace.equals(namespaceOf(r)))
        .toList();
  }

  // ---- per-kind health predicates ------------------------------------------------

  private static boolean statefulsetUnhealthy(StatefulSet sts) {
    int desired =
        sts.getSpec() != null && sts.getSpec().getReplicas() != null
            ? sts.getSpec().getReplicas()
            : 1;
    int ready =
        sts.getStatus() != null && sts.getStatus().getReadyReplicas() != null
            ? sts.getStatus().getReadyReplicas()
            : 0;
    return desired > 0 && ready < desired;
  }

  private static boolean daemonsetUnhealthy(DaemonSet ds) {
    int desired =
        ds.getStatus() != null && ds.getStatus().getDesiredNumberScheduled() != null
            ? ds.getStatus().getDesiredNumberScheduled()
            : 0;
    int ready =
        ds.getStatus() != null && ds.getStatus().getNumberReady() != null
            ? ds.getStatus().getNumberReady()
            : 0;
    return ready < desired;
  }

  private static boolean replicasetUnhealthy(ReplicaSet rs) {
    int desired =
        rs.getSpec() != null && rs.getSpec().getReplicas() != null
            ? rs.getSpec().getReplicas()
            : 1;
    int ready =
        rs.getStatus() != null && rs.getStatus().getReadyReplicas() != null
            ? rs.getStatus().getReadyReplicas()
            : 0;
    return desired > 0 && ready < desired;
  }

  private static boolean jobUnhealthy(Job job) {
    return job.getStatus() != null
        && job.getStatus().getFailed() != null
        && job.getStatus().getFailed() > 0;
  }

  private static boolean pvcUnhealthy(PersistentVolumeClaim pvc) {
    return pvc.getStatus() != null && "Lost".equals(pvc.getStatus().getPhase());
  }

  private interface FindingExtractor<T extends HasMetadata> {
    Optional<Finding> find(T resource);
  }

  /** One raw finding before cluster attribution / kind stamping. */
  private record Finding(
      String namespace, String name, String severity, String reason, String message) {
    static Finding of(HasMetadata r, String severity, String reason, String message) {
      ObjectMeta meta = r.getMetadata();
      return new Finding(
          meta != null ? meta.getNamespace() : null,
          meta != null ? meta.getName() : null,
          severity,
          reason,
          message);
    }
  }

  // ---- pod failures -----------------------------------------------------------

  private static Optional<Finding> podFinding(Pod pod) {
    PodStatus status = pod.getStatus();
    if (status == null) {
      return Optional.empty();
    }
    if ("Failed".equals(status.getPhase())) {
      return Optional.of(
          Finding.of(
              pod,
              HealthSummary.CRITICAL,
              "Failed",
              firstNonBlank(status.getMessage(), status.getReason())));
    }
    for (ContainerStatus cs : allContainerStatuses(status)) {
      ContainerState state = cs.getState();
      if (state == null) {
        continue;
      }
      if (state.getWaiting() != null) {
        String reason = state.getWaiting().getReason();
        if (reason != null && BAD_WAITING_REASONS.contains(reason)) {
          return Optional.of(
              Finding.of(pod, HealthSummary.CRITICAL, reason, state.getWaiting().getMessage()));
        }
      }
      if (state.getTerminated() != null) {
        var terminated = state.getTerminated();
        boolean badReason =
            terminated.getReason() != null
                && BAD_TERMINATED_REASONS.contains(terminated.getReason());
        boolean badExit = terminated.getExitCode() != null && terminated.getExitCode() != 0;
        if (badReason || badExit) {
          String reason =
              terminated.getReason() != null
                  ? terminated.getReason()
                  : "ExitCode " + terminated.getExitCode();
          return Optional.of(
              Finding.of(pod, HealthSummary.CRITICAL, reason, terminated.getMessage()));
        }
      }
    }
    return Optional.empty();
  }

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

  // ---- broken deployments -------------------------------------------------------

  private static Optional<Finding> deploymentFinding(Deployment deployment) {
    int desired =
        deployment.getSpec() != null && deployment.getSpec().getReplicas() != null
            ? deployment.getSpec().getReplicas()
            : 1;
    if (desired <= 0) {
      return Optional.empty(); // scaled to zero is intentional, not broken
    }
    DeploymentStatus status = deployment.getStatus();
    int available =
        status != null && status.getAvailableReplicas() != null
            ? status.getAvailableReplicas()
            : 0;

    boolean broken = available < desired;
    String reason = "Unavailable";
    String message = available + "/" + desired + " replicas available";
    if (status != null && status.getConditions() != null) {
      for (DeploymentCondition condition : status.getConditions()) {
        if ("False".equals(condition.getStatus())
            && ("Available".equals(condition.getType())
                || "Progressing".equals(condition.getType()))) {
          broken = true;
          reason = firstNonBlank(condition.getReason(), condition.getType() + "=False");
          message = firstNonBlank(condition.getMessage(), message);
        }
      }
    }
    if (!broken) {
      return Optional.empty();
    }
    String severity = available == 0 ? HealthSummary.CRITICAL : HealthSummary.WARNING;
    return Optional.of(Finding.of(deployment, severity, reason, message));
  }

  // ---- warning events ------------------------------------------------------------

  private static Optional<Finding> eventFinding(Event event) {
    if (!"Warning".equals(event.getType())) {
      return Optional.empty();
    }
    return Optional.of(
        Finding.of(event, HealthSummary.WARNING, event.getReason(), event.getMessage()));
  }

  // ---- helpers -----------------------------------------------------------------

  private static String namespaceOf(HasMetadata resource) {
    return resource.getMetadata() != null ? resource.getMetadata().getNamespace() : null;
  }

  private static String firstNonBlank(String... candidates) {
    for (String c : candidates) {
      if (c != null && !c.isBlank()) {
        return c;
      }
    }
    return null;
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
