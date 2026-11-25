package io.github.fifty280.cluster.pilot.node;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.node.dto.DrainResult;
import io.github.fifty280.cluster.pilot.node.dto.NodeActionResult;
import io.github.fifty280.cluster.pilot.node.dto.TaintsRequest.TaintRef;
import io.github.fifty280.cluster.pilot.node.dto.TaintsRequest.TaintSpec;
import io.github.fifty280.cluster.pilot.resource.LabelSelectorMatcher;
import io.fabric8.kubernetes.api.model.DeleteOptionsBuilder;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Taint;
import io.fabric8.kubernetes.api.model.TaintBuilder;
import io.fabric8.kubernetes.api.model.policy.v1.Eviction;
import io.fabric8.kubernetes.api.model.policy.v1.EvictionBuilder;
import io.fabric8.kubernetes.api.model.policy.v1.PodDisruptionBudget;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import io.fabric8.kubernetes.client.extension.ExtensibleResource;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * REQ-901 — node lifecycle: cordon/uncordon (merge-patch {@code
 * spec.unschedulable}), drain (cordon then policy/v1 Eviction on every
 * non-DaemonSet pod), and taint management (merge-patch {@code spec.taints}).
 *
 * <p>Drain parity with {@code kubectl drain}:
 *
 * <ul>
 *   <li>The node is cordoned before any eviction is issued.
 *   <li>Mirror (static) pods are skipped — they cannot be evicted. Pods
 *       already terminating are not re-evicted but are awaited.
 *   <li>DaemonSet-managed pods refuse the drain (409) unless {@code
 *       ignoreDaemonSets} skips them.
 *   <li>Evictions rejected with {@code 429} or {@code 422} (a
 *       PodDisruptionBudget block) aggregate into a single 409 naming the
 *       blocking PDBs — resolved by matching each blocked pod against the
 *       PDB selectors in its namespace. {@code force=true} deletes those
 *       pods directly instead, honoring {@code gracePeriodSeconds}.
 *   <li>After issuing evictions the service waits for the evicted pods to
 *       disappear, bounded by {@code timeoutSeconds} (default {@value
 *       #DEFAULT_DRAIN_TIMEOUT_SECONDS}s; {@code 0} skips the wait).
 * </ul>
 *
 * <p>Protected/read-only enforcement is not done here —
 * {@code MutationPolicyInterceptor} guards every POST/PATCH under {@code
 * /api/clusters/**} before a handler runs. API-server errors are wrapped
 * in {@link UpstreamException} carrying the server's status and message
 * verbatim; the controller mirrors 4xx and maps anything else to 502.
 */
@Service
public class NodeLifecycleService {

  /** Effect values the Kubernetes taint API accepts. */
  private static final Set<String> VALID_EFFECTS =
      Set.of("NoSchedule", "PreferNoSchedule", "NoExecute");

  /** Annotation marking a mirror (static) pod — skipped by drain like kubectl. */
  private static final String MIRROR_POD_ANNOTATION = "kubernetes.io/config.mirror";

  /** Default cap on the post-eviction wait when {@code timeoutSeconds} is absent. */
  static final long DEFAULT_DRAIN_TIMEOUT_SECONDS = 120;

  /** Poll interval while waiting for evicted pods to terminate. */
  private static final Duration POLL_INTERVAL = Duration.ofMillis(200);

  private final ClusterConnectionManager connections;
  private final ObjectMapper json;

  public NodeLifecycleService(ClusterConnectionManager connections, ObjectMapper json) {
    this.connections = connections;
    this.json = json;
  }

  /** The named node does not exist on the cluster — 404. */
  public static class NodeNotFoundException extends RuntimeException {
    public NodeNotFoundException(String name) {
      super("unknown node: " + name);
    }
  }

  /** The request cannot be fulfilled as asked (bad input) — 400. */
  public static class InvalidNodeRequestException extends RuntimeException {
    public InvalidNodeRequestException(String message) {
      super(message);
    }
  }

  /** The drain cannot complete as asked — 409 (PDB block, DaemonSet refusal). */
  public static class DrainConflictException extends RuntimeException {
    public DrainConflictException(String message) {
      super(message);
    }
  }

  /** Evicted pods did not terminate within {@code timeoutSeconds} — 504. */
  public static class DrainTimeoutException extends RuntimeException {
    public DrainTimeoutException(String message) {
      super(message);
    }
  }

  /**
   * An upstream API-server failure, status and message preserved verbatim —
   * the controller mirrors 4xx onto the response, anything else → 502.
   */
  public static class UpstreamException extends RuntimeException {
    private final int status;

    public UpstreamException(int status, String message) {
      super(message);
      this.status = status;
    }

    public int status() {
      return status;
    }
  }

  /** Cordon: merge-patch {@code spec.unschedulable=true}. */
  public NodeActionResult cordon(String context, String name) {
    return setUnschedulable(context, name, true);
  }

  /** Uncordon: merge-patch {@code spec.unschedulable=false}. */
  public NodeActionResult uncordon(String context, String name) {
    return setUnschedulable(context, name, false);
  }

  private NodeActionResult setUnschedulable(String context, String name, boolean unschedulable) {
    KubernetesClient client = client(context);
    try {
      requireNode(client, name);
      client
          .nodes()
          .withName(name)
          .patch(
              PatchContext.of(PatchType.JSON_MERGE),
              "{\"spec\":{\"unschedulable\":" + unschedulable + "}}");
      String verb = unschedulable ? "cordoned" : "uncordoned";
      return new NodeActionResult(name, unschedulable ? "cordon" : "uncordon",
          "node " + name + " " + verb);
    } catch (KubernetesClientException e) {
      throw upstream(e);
    }
  }

  /**
   * Drains the node: cordons it, evicts every non-DaemonSet pod via
   * policy/v1 Eviction, then waits (bounded by {@code timeoutSeconds},
   * default {@value #DEFAULT_DRAIN_TIMEOUT_SECONDS}s, {@code 0} = no wait)
   * for the evicted pods to disappear.
   *
   * @throws DrainConflictException DaemonSet pods present without
   *     {@code ignoreDaemonSets}, or PDB-blocked evictions without
   *     {@code force} — the message names the blocking PDBs
   * @throws DrainTimeoutException evicted pods still present at the deadline
   */
  public DrainResult drain(
      String context,
      String name,
      Long gracePeriodSeconds,
      boolean ignoreDaemonSets,
      boolean force,
      Long timeoutSeconds) {
    if (gracePeriodSeconds != null && gracePeriodSeconds < 0) {
      throw new InvalidNodeRequestException("gracePeriodSeconds must be >= 0");
    }
    if (timeoutSeconds != null && timeoutSeconds < 0) {
      throw new InvalidNodeRequestException("timeoutSeconds must be >= 0");
    }
    KubernetesClient client = client(context);
    try {
      requireNode(client, name);
      // Cordon first — no new pods may land while the drain evicts.
      client
          .nodes()
          .withName(name)
          .patch(
              PatchContext.of(PatchType.JSON_MERGE),
              "{\"spec\":{\"unschedulable\":true}}");

      List<Pod> pods = podsOnNode(client, name);
      List<Pod> daemonSetPods =
          pods.stream().filter(NodeLifecycleService::isDaemonSetManaged).toList();
      if (!ignoreDaemonSets && !daemonSetPods.isEmpty()) {
        throw new DrainConflictException(
            "cannot drain DaemonSet-managed pods (retry with ignoreDaemonSets): "
                + pods.stream()
                    .filter(NodeLifecycleService::isDaemonSetManaged)
                    .map(NodeLifecycleService::podKey)
                    .sorted()
                    .collect(Collectors.joining(", ")));
      }

      List<Pod> evictable =
          pods.stream()
              .filter(p -> !isMirrorPod(p))
              .filter(p -> !isDaemonSetManaged(p))
              .filter(p -> !isTerminating(p))
              .toList();

      List<String> evicted = new ArrayList<>();
      List<String> forceDeleted = new ArrayList<>();
      List<BlockedPod> blocked = new ArrayList<>();
      for (Pod pod : evictable) {
        String ns = pod.getMetadata().getNamespace();
        String podName = pod.getMetadata().getName();
        try {
          if (client.pods().inNamespace(ns).withName(podName).evict(eviction(pod, gracePeriodSeconds))) {
            evicted.add(podKey(pod));
          } else {
            // fabric8 maps an eviction 429 to a false return — a PDB block.
            blocked.add(new BlockedPod(pod, blockingPdbs(client, pod), null));
          }
        } catch (KubernetesClientException e) {
          if (e.getCode() == 404) {
            evicted.add(podKey(pod)); // already gone — the goal state is reached
          } else if (e.getCode() == 429 || e.getCode() == 422) {
            blocked.add(new BlockedPod(pod, blockingPdbs(client, pod), message(e)));
          } else {
            throw upstream(e);
          }
        }
      }

      if (!blocked.isEmpty()) {
        if (!force) {
          throw new DrainConflictException(blockedMessage(blocked));
        }
        for (BlockedPod b : blocked) {
          forceDelete(client, b.pod(), gracePeriodSeconds);
          forceDeleted.add(podKey(b.pod()));
        }
      }

      Set<String> awaited =
          pods.stream()
              .filter(p -> !isMirrorPod(p))
              .filter(p -> !isDaemonSetManaged(p))
              .map(NodeLifecycleService::podKey)
              .collect(Collectors.toCollection(LinkedHashSet::new));
      awaitPods(client, name, awaited, timeoutSeconds);

      List<String> skipped =
          daemonSetPods.stream().map(NodeLifecycleService::podKey).sorted().toList();
      return new DrainResult(
          name,
          evicted,
          forceDeleted,
          skipped,
          "node " + name + " drained (evicted " + evicted.size()
              + (forceDeleted.isEmpty() ? "" : ", force-deleted " + forceDeleted.size())
              + (skipped.isEmpty() ? "" : ", skipped " + skipped.size() + " DaemonSet")
              + ")");
    } catch (KubernetesClientException e) {
      throw upstream(e);
    }
  }

  /**
   * Applies taint adds/removes as one merge-patch on {@code spec.taints}.
   * {@code add} replaces a taint of the same key+effect; {@code remove}
   * drops matching taints (null effect = every effect for the key).
   */
  public NodeActionResult updateTaints(
      String context, String name, List<TaintSpec> add, List<TaintRef> remove) {
    validateTaints(add, remove);
    KubernetesClient client = client(context);
    try {
      Node node = requireNode(client, name);
      List<Taint> taints =
          node.getSpec() != null && node.getSpec().getTaints() != null
              ? new ArrayList<>(node.getSpec().getTaints())
              : new ArrayList<>();
      for (TaintSpec spec : add == null ? List.<TaintSpec>of() : add) {
        taints.removeIf(
            t -> Objects.equals(t.getKey(), spec.key()) && Objects.equals(t.getEffect(), spec.effect()));
        taints.add(
            new TaintBuilder()
                .withKey(spec.key())
                .withValue(spec.value())
                .withEffect(spec.effect())
                .build());
      }
      for (TaintRef ref : remove == null ? List.<TaintRef>of() : remove) {
        taints.removeIf(
            t ->
                Objects.equals(t.getKey(), ref.key())
                    && (ref.effect() == null || Objects.equals(t.getEffect(), ref.effect())));
      }
      client
          .nodes()
          .withName(name)
          .patch(PatchContext.of(PatchType.JSON_MERGE), taintsPatch(taints));
      return new NodeActionResult(name, "taints", "node " + name + " taints updated");
    } catch (KubernetesClientException e) {
      throw upstream(e);
    }
  }

  // ------------------------------------------------------------------ internals

  private KubernetesClient client(String context) {
    ClusterSession session =
        connections
            .session(context)
            .orElseThrow(() -> new UnknownConnectionException(context));
    return session.client();
  }

  /** The node must exist — a missing one is a 404, not an upstream failure. */
  private static Node requireNode(KubernetesClient client, String name) {
    Node node = client.nodes().withName(name).get();
    if (node == null) {
      throw new NodeNotFoundException(name);
    }
    return node;
  }

  /**
   * Pods bound to the node. A plain list plus a client-side {@code
   * spec.nodeName} filter — deliberately not the server-side field
   * selector, which some API-compatible servers (and the mock) do not
   * index.
   */
  private static List<Pod> podsOnNode(KubernetesClient client, String nodeName) {
    return client.pods().inAnyNamespace().list().getItems().stream()
        .filter(p -> p.getSpec() != null && nodeName.equals(p.getSpec().getNodeName()))
        .toList();
  }

  private static String podKey(Pod pod) {
    return pod.getMetadata().getNamespace() + "/" + pod.getMetadata().getName();
  }

  private static boolean isMirrorPod(Pod pod) {
    Map<String, String> annotations = pod.getMetadata().getAnnotations();
    return annotations != null && annotations.containsKey(MIRROR_POD_ANNOTATION);
  }

  private static boolean isDaemonSetManaged(Pod pod) {
    List<OwnerReference> refs = pod.getMetadata().getOwnerReferences();
    return refs != null && refs.stream().anyMatch(r -> "DaemonSet".equals(r.getKind()));
  }

  private static boolean isTerminating(Pod pod) {
    return pod.getMetadata().getDeletionTimestamp() != null;
  }

  private static Eviction eviction(Pod pod, Long gracePeriodSeconds) {
    EvictionBuilder builder =
        new EvictionBuilder()
            .withApiVersion("policy/v1")
            .withNewMetadata()
            .withName(pod.getMetadata().getName())
            .withNamespace(pod.getMetadata().getNamespace())
            .endMetadata();
    if (gracePeriodSeconds != null) {
      builder.withDeleteOptions(
          new DeleteOptionsBuilder().withGracePeriodSeconds(gracePeriodSeconds).build());
    }
    return builder.build();
  }

  /** A pod whose eviction the API server rejected, plus its blocking PDB names. */
  private record BlockedPod(Pod pod, List<String> pdbs, String serverMessage) {}

  /**
   * Names of PDBs in the pod's namespace whose selector covers it — the only
   * candidates that can block its eviction. An empty selector matches all
   * pods in the namespace, per PDB semantics.
   */
  private static List<String> blockingPdbs(KubernetesClient client, Pod pod) {
    String namespace = pod.getMetadata().getNamespace();
    Map<String, String> labels = pod.getMetadata().getLabels();
    List<PodDisruptionBudget> pdbs;
    try {
      pdbs =
          client.policy().v1().podDisruptionBudget().inNamespace(namespace).list().getItems();
    } catch (KubernetesClientException e) {
      // A missing/forbidden PDB read must not mask the block that already
      // happened — report the pod as blocked without names.
      return List.of();
    }
    List<String> names = new ArrayList<>();
    for (PodDisruptionBudget pdb : pdbs) {
      String selector = LabelSelectorMatcher.print(pdb.getSpec() != null ? pdb.getSpec().getSelector() : null);
      if (LabelSelectorMatcher.parse(selector).matches(labels)) {
        names.add(pdb.getMetadata().getName());
      }
    }
    return names;
  }

  private static String blockedMessage(List<BlockedPod> blocked) {
    Set<String> pdbNames =
        blocked.stream()
            .flatMap(b -> b.pdbs().stream())
            .collect(Collectors.toCollection(LinkedHashSet::new));
    String pods =
        blocked.stream().map(b -> podKey(b.pod())).sorted().collect(Collectors.joining(", "));
    String detail =
        pdbNames.isEmpty()
            ? blocked.stream()
                .map(b -> b.serverMessage())
                .filter(Objects::nonNull)
                .findFirst()
                .orElse("pod eviction rejected (PodDisruptionBudget)")
            : "PodDisruptionBudgets blocking eviction: "
                + String.join(", ", pdbNames);
    return "drain blocked by " + detail + " (pods: " + pods
        + ") — retry with force to delete them anyway";
  }

  /**
   * {@code force} path: delete a PDB-blocked pod directly, honoring {@code
   * gracePeriodSeconds} like the evictions did.
   */
  private static void forceDelete(KubernetesClient client, Pod pod, Long gracePeriodSeconds) {
    var resource =
        client
            .pods()
            .inNamespace(pod.getMetadata().getNamespace())
            .withName(pod.getMetadata().getName());
    if (resource instanceof ExtensibleResource<?> extensible) {
      if (gracePeriodSeconds != null) {
        extensible.withGracePeriod(gracePeriodSeconds).delete();
      } else {
        extensible.delete();
      }
    } else {
      resource.delete();
    }
  }

  /**
   * Polls the node's pod set until every awaited pod is gone or the deadline
   * passes. {@code timeoutSeconds == 0} skips the wait entirely.
   */
  private static void awaitPods(
      KubernetesClient client, String nodeName, Set<String> awaited, Long timeoutSeconds) {
    long timeout = timeoutSeconds != null ? timeoutSeconds : DEFAULT_DRAIN_TIMEOUT_SECONDS;
    if (timeout == 0 || awaited.isEmpty()) {
      return;
    }
    long deadline = System.nanoTime() + Duration.ofSeconds(timeout).toNanos();
    while (true) {
      Set<String> remaining =
          podsOnNode(client, nodeName).stream()
              .filter(p -> !isMirrorPod(p))
              .filter(p -> !isDaemonSetManaged(p))
              .map(NodeLifecycleService::podKey)
              .filter(awaited::contains)
              .collect(Collectors.toCollection(LinkedHashSet::new));
      if (remaining.isEmpty()) {
        return;
      }
      if (System.nanoTime() >= deadline) {
        throw new DrainTimeoutException(
            "drain timed out after "
                + timeout
                + "s — pods still terminating: "
                + String.join(", ", remaining));
      }
      try {
        Thread.sleep(POLL_INTERVAL.toMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new DrainTimeoutException("drain wait interrupted");
      }
    }
  }

  private static void validateTaints(List<TaintSpec> add, List<TaintRef> remove) {
    if ((add == null || add.isEmpty()) && (remove == null || remove.isEmpty())) {
      throw new InvalidNodeRequestException(
          "taints requires a non-empty body of {add: [...], remove: [...]}");
    }
    for (TaintSpec spec : add == null ? List.<TaintSpec>of() : add) {
      if (spec == null || spec.key() == null || spec.key().isBlank()) {
        throw new InvalidNodeRequestException("taint add entries require a key");
      }
      if (spec.effect() == null || !VALID_EFFECTS.contains(spec.effect())) {
        throw new InvalidNodeRequestException(
            "invalid taint effect '"
                + spec.effect()
                + "' (expected NoSchedule, PreferNoSchedule, or NoExecute)");
      }
    }
    for (TaintRef ref : remove == null ? List.<TaintRef>of() : remove) {
      if (ref == null || ref.key() == null || ref.key().isBlank()) {
        throw new InvalidNodeRequestException("taint remove entries require a key");
      }
      if (ref.effect() != null && !VALID_EFFECTS.contains(ref.effect())) {
        throw new InvalidNodeRequestException(
            "invalid taint effect '"
                + ref.effect()
                + "' (expected NoSchedule, PreferNoSchedule, or NoExecute)");
      }
    }
  }

  private String taintsPatch(List<Taint> taints) {
    List<Map<String, Object>> items = new ArrayList<>(taints.size());
    for (Taint t : taints) {
      Map<String, Object> entry = new java.util.LinkedHashMap<>();
      entry.put("key", t.getKey());
      if (t.getValue() != null) {
        entry.put("value", t.getValue());
      }
      entry.put("effect", t.getEffect());
      items.add(entry);
    }
    try {
      return "{\"spec\":{\"taints\":" + json.writeValueAsString(items) + "}}";
    } catch (Exception e) {
      throw new InvalidNodeRequestException("cannot serialize taints patch");
    }
  }

  private static UpstreamException upstream(KubernetesClientException e) {
    return new UpstreamException(e.getCode(), message(e));
  }

  private static String message(KubernetesClientException e) {
    if (e.getStatus() != null && e.getStatus().getMessage() != null) {
      return e.getStatus().getMessage();
    }
    return e.getMessage() != null ? e.getMessage() : "cluster error";
  }
}
