package io.github.fifty280.cluster.pilot.exec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.fifty280.cluster.pilot.action.dto.ActionResult;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.fabric8.kubernetes.api.model.EphemeralContainer;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import io.github.fifty280.cluster.pilot.json.KubeJson;
import java.security.SecureRandom;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * REQ-903.2 — the {@code kubectl debug pod --image=…} equivalent: injects
 * an ephemeral debug container into a running pod by merge-patching {@code
 * spec.ephemeralContainers} through the pod's {@code ephemeralcontainers}
 * subresource.
 *
 * <p>The flow mirrors {@code kubectl debug}: read the pod, append the new
 * {@link EphemeralContainer} to the existing {@code
 * spec.ephemeralContainers} list (a JSON merge patch replaces arrays
 * wholesale, so the patch carries the full resulting list), and PATCH only
 * the subresource — never the pod spec's immutable fields.
 *
 * <p>Protected/read-only enforcement is <em>not</em> done here — {@code
 * MutationPolicyInterceptor} guards every mutating verb under {@code
 * /api/clusters/**} before the controller runs (POST is mutating by
 * method). API-server errors (RBAC 403, not found, …) surface verbatim via
 * {@link ActionResult#error}: the controller mirrors 4xx statuses and maps
 * anything else to 502.
 */
@Service
public class DebugContainerService {

  /** JSON for the patch body and for serializing existing ephemeral containers. */
  private static final ObjectMapper JSON = KubeJson.MAPPER;

  /** kubectl's auto-name prefix for injected debug containers. */
  static final String NAME_PREFIX = "debugger-";

  /** Alphabet of kubectl's {@code utilrand.String} — lowercase alphanumerics. */
  private static final String NAME_ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyz";

  private static final SecureRandom RANDOM = new SecureRandom();

  private final ClusterConnectionManager connections;

  public DebugContainerService(ClusterConnectionManager connections) {
    this.connections = connections;
  }

  /** The request cannot be fulfilled as asked (bad input) — 400. */
  public static class InvalidDebugException extends RuntimeException {
    public InvalidDebugException(String message) {
      super(message);
    }
  }

  /**
   * Injects an ephemeral container into {@code podName}'s spec via the
   * {@code ephemeralcontainers} subresource.
   *
   * @param image the debug image ({@code --image}) — required
   * @param command the container's argv ({@code -- args}); {@code null}
   *     runs the image's entrypoint
   * @param targetContainer {@code --target} — the container whose process
   *     namespace the debug container joins; {@code null} attaches to the
   *     pod's process namespace
   * @param name explicit container name; {@code null} generates {@code
   *     debugger-<rand>} like kubectl
   * @throws InvalidDebugException the body is invalid — no image
   * @throws UnknownConnectionException no managed connection for the context
   */
  public ActionResult inject(
      String context,
      String namespace,
      String podName,
      String image,
      List<String> command,
      String targetContainer,
      String name) {
    if (image == null || image.isBlank()) {
      throw new InvalidDebugException("debug requires a body of {\"image\": \"…\"}");
    }
    if (name != null && name.isBlank()) {
      throw new InvalidDebugException("name must not be blank");
    }
    if (targetContainer != null && targetContainer.isBlank()) {
      throw new InvalidDebugException("targetContainer must not be blank");
    }
    ClusterSession session =
        connections
            .session(context)
            .orElseThrow(() -> new UnknownConnectionException(context));
    PodResource resource = session.client().pods().inNamespace(namespace).withName(podName);
    try {
      Pod pod = resource.get();
      if (pod == null) {
        return ActionResult.error(
            "debug", "pods", namespace, podName, 404, "Pod " + podName + " not found");
      }
      String debugName = name != null ? name : generatedName();
      ArrayNode containers = JSON.createArrayNode();
      if (pod.getSpec() != null && pod.getSpec().getEphemeralContainers() != null) {
        pod.getSpec()
            .getEphemeralContainers()
            .forEach(existing -> containers.add(JSON.valueToTree(existing)));
      }
      containers.add(ephemeralContainer(debugName, image, command, targetContainer));
      ObjectNode patch = JSON.createObjectNode();
      patch.putObject("spec").set("ephemeralContainers", containers);
      resource
          .ephemeralContainers()
          .patch(PatchContext.of(PatchType.JSON_MERGE), patch.toString());
      return ActionResult.success(
          "debug",
          "pods",
          namespace,
          podName,
          "injected ephemeral debug container '" + debugName + "' (" + image + ")"
              + " into pod " + podName);
    } catch (KubernetesClientException e) {
      return ActionResult.error(
          "debug", "pods", namespace, podName, e.getCode(), message(e));
    }
  }

  /** The new ephemeral container as a JSON object. */
  private static JsonNode ephemeralContainer(
      String name, String image, List<String> command, String targetContainer) {
    ObjectNode container = JSON.createObjectNode();
    container.put("name", name);
    container.put("image", image);
    if (command != null && !command.isEmpty()) {
      ArrayNode argv = container.putArray("command");
      command.forEach(argv::add);
    }
    if (targetContainer != null) {
      container.put("targetContainerName", targetContainer);
    }
    return container;
  }

  /** {@code debugger-<5 alphanumerics>} — kubectl's auto-name shape. */
  private static String generatedName() {
    StringBuilder suffix = new StringBuilder(5);
    for (int i = 0; i < 5; i++) {
      suffix.append(NAME_ALPHABET.charAt(RANDOM.nextInt(NAME_ALPHABET.length())));
    }
    return NAME_PREFIX + suffix;
  }

  /** Kubernetes' own message where present, else the exception's. */
  private static String message(KubernetesClientException e) {
    return e.getStatus() != null && e.getStatus().getMessage() != null
        ? e.getStatus().getMessage()
        : e.getMessage();
  }
}
