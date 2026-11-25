package io.github.fifty280.cluster.pilot.rollout;

import io.github.fifty280.cluster.pilot.action.dto.ActionResult;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.resource.KindRegistry;
import io.github.fifty280.cluster.pilot.resource.KindRegistry.KindDef;
import io.github.fifty280.cluster.pilot.resource.ResourceService.UnknownKindException;
import io.github.fifty280.cluster.pilot.rollout.dto.RolloutRevision;
import io.github.fifty280.cluster.pilot.rollout.dto.RolloutStatus;
import io.github.fifty280.cluster.pilot.rollout.dto.RolloutStatus.RolloutCondition;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.api.model.apps.ControllerRevision;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.DaemonSetStatus;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentStatus;
import io.fabric8.kubernetes.api.model.apps.ReplicaSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSetStatus;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import io.fabric8.kubernetes.client.utils.Serialization;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.stereotype.Service;

/**
 * REQ-904 — the {@code kubectl rollout} verbs (ConOps §2#4): {@code status},
 * {@code history}, {@code pause}, {@code resume} and {@code undo} against the
 * three pod-template workload kinds — deployments, daemonsets, statefulsets.
 *
 * <p>Resolution mirrors {@link io.github.fifty280.cluster.pilot.action.ActionService}: kinds go
 * through {@link KindRegistry} (plural, singular or API kind name), sessions
 * through {@link ClusterConnectionManager#session}. An unregistered kind is a
 * 404 ({@link UnknownKindException}); a registered kind outside the rollout
 * set is a 400 ({@link RolloutNotSupportedException}) — so {@code
 * .../rollout/pods/...} is rejected while {@code .../rollout/frobnitzes/...}
 * is "not found".
 *
 * <p><b>status</b> reports kubectl's convergence check: the controller has
 * observed the latest generation, every desired replica runs the current pod
 * template, old replicas have drained, and all of them are ready. <b>history</b>
 * reads a deployment's owned ReplicaSets ({@code
 * deployment.kubernetes.io/revision}) or a statefulset's/daemonset's owned
 * ControllerRevisions. <b>pause</b>/<b>resume</b> merge-patch {@code
 * spec.paused} — deployments only, like kubectl. <b>undo</b> — also
 * deployments only — merge-patches {@code spec.template} with the pod
 * template recorded on the target (or previous) revision's ReplicaSet.
 *
 * <p>Protected/read-only enforcement is not here — {@code
 * MutationPolicyInterceptor} already denies POSTs under {@code
 * /api/clusters/**} before a handler runs. Upstream {@link
 * io.fabric8.kubernetes.client.KubernetesClientException}s propagate to the
 * controller, which mirrors API-server 4xx and turns anything else into 502.
 */
@Service
public class RolloutService {

  /** kubectl's revision bookkeeping — stamped on the workload and on each history ReplicaSet. */
  static final String DEPLOYMENT_REVISION_ANNOTATION = "deployment.kubernetes.io/revision";

  /** kubectl --record's change bookkeeping; absent when never recorded. */
  static final String CHANGE_CAUSE_ANNOTATION = "kubernetes.io/change-cause";

  /** Path-segment placeholder for "no namespace". */
  static final String CLUSTER_SCOPE = "-";

  /** The kinds any rollout verb applies to. */
  private static final Set<Class<? extends HasMetadata>> ROLLOUTABLE =
      Set.of(Deployment.class, DaemonSet.class, StatefulSet.class);

  /** pause/resume/undo exist for deployments only (kubectl parity). */
  private static final Set<Class<? extends HasMetadata>> DEPLOYMENT_ONLY =
      Set.of(Deployment.class);

  private final ClusterConnectionManager connections;
  private final KindRegistry registry;

  public RolloutService(ClusterConnectionManager connections, KindRegistry registry) {
    this.connections = connections;
    this.registry = registry;
  }

  /** The kind exists but the verb doesn't apply to it — 400. */
  public static class RolloutNotSupportedException extends RuntimeException {
    public RolloutNotSupportedException(String action, String kind) {
      super("rollout " + action + " is not supported on kind '" + kind + "'");
    }
  }

  /** The request itself is malformed — 400. */
  public static class InvalidRolloutException extends RuntimeException {
    public InvalidRolloutException(String message) {
      super(message);
    }
  }

  /** The named object doesn't exist — 404. */
  public static class RolloutNotFoundException extends RuntimeException {
    public RolloutNotFoundException(String kind, String namespace, String name) {
      super("no " + kind + " '" + name + "' in namespace '" + namespace + "'");
    }
  }

  /** There is no revision history to serve or roll back to — 404. */
  public static class NoHistoryException extends RuntimeException {
    public NoHistoryException(String message) {
      super(message);
    }
  }

  /**
   * {@code kubectl rollout status}: the workload's convergence flag, its
   * status conditions, and the updated-vs-desired replica counters.
   */
  public RolloutStatus status(String context, String kind, String namespace, String name) {
    Resolved target = resolve(context, kind, namespace, name, "status", ROLLOUTABLE);
    HasMetadata obj = target.get();
    if (obj instanceof Deployment deployment) {
      return deploymentStatus(deployment);
    }
    if (obj instanceof DaemonSet daemonSet) {
      return daemonSetStatus(daemonSet);
    }
    return statefulSetStatus((StatefulSet) obj);
  }

  /**
   * {@code kubectl rollout history}: the workload's revisions, ordered by
   * revision number ascending. Deployments read their owned ReplicaSets'
   * {@code deployment.kubernetes.io/revision} annotation; statefulsets and
   * daemonsets read their owned ControllerRevisions.
   */
  public List<RolloutRevision> history(
      String context, String kind, String namespace, String name) {
    Resolved target = resolve(context, kind, namespace, name, "history", ROLLOUTABLE);
    HasMetadata obj = target.get();
    if (obj instanceof Deployment deployment) {
      return deploymentHistory(target.client(), deployment);
    }
    return controllerRevisionHistory(target.client(), obj);
  }

  /**
   * {@code kubectl rollout pause|resume}: merge-patches {@code spec.paused} —
   * deployments only, like kubectl.
   */
  public ActionResult setPaused(
      String context, String kind, String namespace, String name, boolean paused) {
    String action = paused ? "pause" : "resume";
    Resolved target = resolve(context, kind, namespace, name, action, DEPLOYMENT_ONLY);
    String patch = "{\"spec\":{\"paused\":" + paused + "}}";
    target.resource().patch(PatchContext.of(PatchType.JSON_MERGE), patch);
    return ActionResult.success(
        action,
        target.def().kind(),
        target.namespace(),
        name,
        (paused ? "paused " : "resumed ") + "Deployment " + name);
  }

  /**
   * {@code kubectl rollout undo}: merge-patches {@code spec.template} back to
   * the pod template recorded on the target revision's ReplicaSet.
   *
   * <p>With no {@code toRevision}, the previous revision is the target — the
   * highest recorded revision that isn't the deployment's current one (the
   * deployment's own {@code deployment.kubernetes.io/revision} annotation).
   * No history, or a {@code toRevision} that isn't recorded, is a 404.
   */
  public ActionResult undo(
      String context, String kind, String namespace, String name, Integer toRevision) {
    Resolved target = resolve(context, kind, namespace, name, "undo", DEPLOYMENT_ONLY);
    Deployment deployment = (Deployment) target.get();
    Map<Long, ReplicaSet> byRevision = replicaSetsByRevision(target.client(), deployment);
    if (byRevision.isEmpty()) {
      throw new NoHistoryException("deployment '" + name + "' has no rollout history");
    }
    ReplicaSet rollbackTo;
    long targetRevision;
    if (toRevision != null) {
      if (toRevision < 0) {
        throw new InvalidRolloutException("toRevision must be >= 0");
      }
      rollbackTo = byRevision.get((long) toRevision);
      if (rollbackTo == null) {
        throw new NoHistoryException(
            "deployment '" + name + "' has no revision " + toRevision + " in its history");
      }
      targetRevision = toRevision;
    } else {
      Long current = revisionOf(deployment.getMetadata() != null
          ? deployment.getMetadata().getAnnotations()
          : null);
      Long previous = null;
      for (Long revision : byRevision.keySet()) { // ascending — last non-current wins
        if (!revision.equals(current)) {
          previous = revision;
        }
      }
      if (previous == null) {
        throw new NoHistoryException(
            "deployment '" + name + "' has no previous revision to roll back to");
      }
      rollbackTo = byRevision.get(previous);
      targetRevision = previous;
    }
    PodTemplateSpec template =
        rollbackTo.getSpec() != null ? rollbackTo.getSpec().getTemplate() : null;
    if (template == null) {
      throw new NoHistoryException(
          "revision " + targetRevision + " of '" + name + "' carries no pod template");
    }
    // kubectl doesn't restamp the revision bookkeeping from history — strip it.
    if (template.getMetadata() != null && template.getMetadata().getAnnotations() != null) {
      template.getMetadata().getAnnotations().remove(DEPLOYMENT_REVISION_ANNOTATION);
    }
    String patch = "{\"spec\":{\"template\":" + Serialization.asJson(template) + "}}";
    target.resource().patch(PatchContext.of(PatchType.JSON_MERGE), patch);
    return ActionResult.success(
        "undo",
        target.def().kind(),
        target.namespace(),
        name,
        "rolled back Deployment " + name + " to revision " + targetRevision);
  }

  // ------------------------------------------------------------------ status

  /** kubectl rollout status for a Deployment. */
  private static RolloutStatus deploymentStatus(Deployment deployment) {
    DeploymentStatus status = deployment.getStatus();
    int desired =
        deployment.getSpec() != null && deployment.getSpec().getReplicas() != null
            ? deployment.getSpec().getReplicas()
            : 0;
    int updated = status != null && status.getUpdatedReplicas() != null
        ? status.getUpdatedReplicas()
        : 0;
    int total = status != null && status.getReplicas() != null ? status.getReplicas() : 0;
    int available =
        status != null && status.getAvailableReplicas() != null
            ? status.getAvailableReplicas()
            : 0;
    long generation = generation(deployment);
    long observed = status != null && status.getObservedGeneration() != null
        ? status.getObservedGeneration()
        : 0L;
    // kubectl: observed the latest spec, all replicas run the new template,
    // old ReplicaSets drained, and every updated replica is available.
    boolean complete =
        observed >= generation && updated == desired && total <= updated && available >= updated;
    List<RolloutCondition> conditions =
        status == null || status.getConditions() == null
            ? List.of()
            : status.getConditions().stream()
                .map(
                    c ->
                        new RolloutCondition(
                            c.getType(),
                            c.getStatus(),
                            c.getReason(),
                            c.getMessage(),
                            c.getLastUpdateTime(),
                            c.getLastTransitionTime()))
                .toList();
    return new RolloutStatus(complete, conditions, updated, desired);
  }

  /** kubectl rollout status for a DaemonSet. */
  private static RolloutStatus daemonSetStatus(DaemonSet daemonSet) {
    DaemonSetStatus status = daemonSet.getStatus();
    int desired =
        status != null && status.getDesiredNumberScheduled() != null
            ? status.getDesiredNumberScheduled()
            : 0;
    int updated =
        status != null && status.getUpdatedNumberScheduled() != null
            ? status.getUpdatedNumberScheduled()
            : 0;
    int ready = status != null && status.getNumberReady() != null ? status.getNumberReady() : 0;
    long generation = generation(daemonSet);
    long observed = status != null && status.getObservedGeneration() != null
        ? status.getObservedGeneration()
        : 0L;
    boolean complete = observed >= generation && updated == desired && ready >= desired;
    List<RolloutCondition> conditions =
        status == null || status.getConditions() == null
            ? List.of()
            : status.getConditions().stream()
                .map(
                    c ->
                        new RolloutCondition(
                            c.getType(),
                            c.getStatus(),
                            c.getReason(),
                            c.getMessage(),
                            null,
                            c.getLastTransitionTime()))
                .toList();
    return new RolloutStatus(complete, conditions, updated, desired);
  }

  /** kubectl rollout status for a StatefulSet. */
  private static RolloutStatus statefulSetStatus(StatefulSet statefulSet) {
    StatefulSetStatus status = statefulSet.getStatus();
    int desired =
        statefulSet.getSpec() != null && statefulSet.getSpec().getReplicas() != null
            ? statefulSet.getSpec().getReplicas()
            : 0;
    int updated = status != null && status.getUpdatedReplicas() != null
        ? status.getUpdatedReplicas()
        : 0;
    int ready = status != null && status.getReadyReplicas() != null
        ? status.getReadyReplicas()
        : 0;
    long generation = generation(statefulSet);
    long observed = status != null && status.getObservedGeneration() != null
        ? status.getObservedGeneration()
        : 0L;
    // A partitioned rolling update legitimately leaves currentRevision !=
    // updateRevision — treat that as still rolling only when desired pods
    // aren't all updated; kubectl reports done once updated == partition goal.
    String updateRevision = status != null ? status.getUpdateRevision() : null;
    String currentRevision = status != null ? status.getCurrentRevision() : null;
    boolean revisionSettled = updateRevision == null || updateRevision.equals(currentRevision);
    boolean complete =
        observed >= generation && updated == desired && ready >= desired && revisionSettled;
    List<RolloutCondition> conditions =
        status == null || status.getConditions() == null
            ? List.of()
            : status.getConditions().stream()
                .map(
                    c ->
                        new RolloutCondition(
                            c.getType(),
                            c.getStatus(),
                            c.getReason(),
                            c.getMessage(),
                            null,
                            c.getLastTransitionTime()))
                .toList();
    return new RolloutStatus(complete, conditions, updated, desired);
  }

  // ------------------------------------------------------------------ history

  /** Owned ReplicaSets carrying a parseable revision annotation, keyed by it. */
  private static Map<Long, ReplicaSet> replicaSetsByRevision(
      KubernetesClient client, Deployment deployment) {
    String uid = deployment.getMetadata() != null ? deployment.getMetadata().getUid() : null;
    String namespace =
        deployment.getMetadata() != null ? deployment.getMetadata().getNamespace() : null;
    Map<Long, ReplicaSet> byRevision = new TreeMap<>();
    for (ReplicaSet rs :
        client.apps().replicaSets().inNamespace(namespace).list().getItems()) {
      if (!ownedBy(rs, uid)) {
        continue;
      }
      Long revision =
          revisionOf(rs.getMetadata() != null ? rs.getMetadata().getAnnotations() : null);
      if (revision != null) {
        byRevision.put(revision, rs);
      }
    }
    return byRevision;
  }

  /** Deployment history — owned ReplicaSets, revision-annotation ordered. */
  private static List<RolloutRevision> deploymentHistory(
      KubernetesClient client, Deployment deployment) {
    return replicaSetsByRevision(client, deployment).values().stream()
        .map(
            rs ->
                new RolloutRevision(
                    revisionOf(rs.getMetadata().getAnnotations()),
                    rs.getMetadata().getName(),
                    annotation(rs.getMetadata().getAnnotations(), CHANGE_CAUSE_ANNOTATION),
                    rs.getMetadata().getCreationTimestamp()))
        .toList();
  }

  /** StatefulSet/DaemonSet history — owned ControllerRevisions, revision ordered. */
  private static List<RolloutRevision> controllerRevisionHistory(
      KubernetesClient client, HasMetadata owner) {
    String uid = owner.getMetadata() != null ? owner.getMetadata().getUid() : null;
    return client
        .apps()
        .controllerRevisions()
        .inNamespace(owner.getMetadata().getNamespace())
        .list()
        .getItems()
        .stream()
        .filter(revision -> ownedBy(revision, uid))
        .map(
            revision ->
                new RolloutRevision(
                    revision.getRevision() != null ? revision.getRevision() : 0L,
                    revision.getMetadata().getName(),
                    annotation(revision.getMetadata().getAnnotations(), CHANGE_CAUSE_ANNOTATION),
                    revision.getMetadata().getCreationTimestamp()))
        .sorted(Comparator.comparingLong(RolloutRevision::revision))
        .toList();
  }

  /** Whether {@code child} is owned (controller or plain) by the object with {@code uid}. */
  private static boolean ownedBy(HasMetadata child, String uid) {
    if (uid == null || child.getMetadata() == null) {
      return false;
    }
    List<OwnerReference> owners = child.getMetadata().getOwnerReferences();
    return owners != null && owners.stream().anyMatch(o -> uid.equals(o.getUid()));
  }

  /** The parsed {@code deployment.kubernetes.io/revision}, or null. */
  private static Long revisionOf(Map<String, String> annotations) {
    String raw = annotation(annotations, DEPLOYMENT_REVISION_ANNOTATION);
    if (raw == null) {
      return null;
    }
    try {
      return Long.parseLong(raw);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static String annotation(Map<String, String> annotations, String key) {
    return annotations != null ? annotations.get(key) : null;
  }

  private static long generation(HasMetadata obj) {
    return obj.getMetadata() != null && obj.getMetadata().getGeneration() != null
        ? obj.getMetadata().getGeneration()
        : 0L;
  }

  // ------------------------------------------------------------------ resolution

  /** A resolved rollout target: kind definition, session client, namespace, name. */
  private record Resolved(KindDef def, KubernetesClient client, String namespace, String name) {

    /** The live object — 404 ({@link RolloutNotFoundException}) when absent. */
    HasMetadata get() {
      HasMetadata found = def.operation(client).inNamespace(namespace).withName(name).get();
      if (found == null) {
        throw new RolloutNotFoundException(def.kind(), namespace, name);
      }
      return found;
    }

    /** The live resource handle for patch/update calls. */
    io.fabric8.kubernetes.client.dsl.Resource<? extends HasMetadata> resource() {
      return def.operation(client).inNamespace(namespace).withName(name);
    }
  }

  /**
   * Resolves the kind (registry → 404 unknown / 400 unsupported), the session
   * ({@code ctx} → 404 unknown), and the namespace ({@code -} → 400, every
   * rollout kind is namespaced).
   */
  private Resolved resolve(
      String context,
      String kind,
      String namespace,
      String name,
      String action,
      Set<Class<? extends HasMetadata>> supported) {
    KindDef def = registry.resolve(kind).orElseThrow(() -> new UnknownKindException(kind));
    if (!supported.contains(def.type())) {
      throw new RolloutNotSupportedException(action, def.kind());
    }
    ClusterSession session =
        connections
            .session(context)
            .orElseThrow(() -> new UnknownConnectionException(context));
    String ns = normalizeNamespace(namespace);
    if (ns == null) {
      throw new InvalidRolloutException("namespace is required for kind '" + def.kind() + "'");
    }
    return new Resolved(def, session.client(), ns, name);
  }

  /** The route's {@code {ns}} segment: {@code -} marks "no namespace". */
  private static String normalizeNamespace(String ns) {
    return ns == null || ns.isBlank() || CLUSTER_SCOPE.equals(ns) ? null : ns;
  }
}
