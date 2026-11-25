package io.github.fifty280.cluster.pilot.health;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.health.dto.HealthSummary;
import io.github.fifty280.cluster.pilot.health.dto.HealthSummary.Item;
import io.github.fifty280.cluster.pilot.health.dto.HealthSummary.Section;
import io.fabric8.kubernetes.api.model.ContainerState;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentCondition;
import io.fabric8.kubernetes.api.model.apps.DeploymentStatus;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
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

    return new HealthSummary(
        context,
        List.of(
            new Section(
                HealthSummary.FAILING_PODS,
                scan(session, Pod.class, namespace, HealthService::podFinding, "pods", context)),
            new Section(
                HealthSummary.BROKEN_DEPLOYMENTS,
                scan(
                    session,
                    Deployment.class,
                    namespace,
                    HealthService::deploymentFinding,
                    "deployments",
                    context)),
            new Section(
                HealthSummary.WARNING_EVENTS,
                scan(
                    session,
                    Event.class,
                    namespace,
                    HealthService::eventFinding,
                    "events",
                    context))));
  }

  /** Scan one kind's informer cache into sorted, attributed health items. */
  private <T extends HasMetadata> List<Item> scan(
      ClusterSession session,
      Class<T> type,
      String namespace,
      FindingExtractor<T> extractor,
      String kind,
      String context) {
    SharedIndexInformer<T> informer = session.informer(type);
    awaitSync(informer);
    return session.list(type).stream()
        .filter(r -> namespace == null || namespace.equals(namespaceOf(r)))
        .map(extractor::find)
        .flatMap(Optional::stream)
        .map(f -> new Item(context, f.namespace(), f.name(), kind, f.severity(), f.reason(), f.message()))
        .sorted(ITEM_ORDER)
        .toList();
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
