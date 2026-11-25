package io.github.fifty280.cluster.pilot.node;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.node.NodeLifecycleService.DrainConflictException;
import io.github.fifty280.cluster.pilot.node.NodeLifecycleService.DrainTimeoutException;
import io.github.fifty280.cluster.pilot.node.NodeLifecycleService.InvalidNodeRequestException;
import io.github.fifty280.cluster.pilot.node.NodeLifecycleService.NodeNotFoundException;
import io.github.fifty280.cluster.pilot.node.NodeLifecycleService.UpstreamException;
import io.github.fifty280.cluster.pilot.node.dto.DrainRequest;
import io.github.fifty280.cluster.pilot.node.dto.DrainResult;
import io.github.fifty280.cluster.pilot.node.dto.NodeActionResult;
import io.github.fifty280.cluster.pilot.node.dto.TaintsRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-901 — node lifecycle endpoints:
 * {@code POST /api/clusters/{ctx}/nodes/{name}/cordon|uncordon|drain} and
 * {@code PATCH …/taints}, the kubectl {@code cordon}, {@code uncordon},
 * {@code drain} and {@code taint} equivalents.
 *
 * <p>Routes live under {@code /api/clusters/**}, so all four verbs are
 * covered by {@code MutationPolicyInterceptor} automatically — a read-only
 * or protected-and-locked connection is denied with 403
 * {@code mutation_denied} before any code here runs.
 *
 * <p>Upstream API-server errors surface verbatim: a 4xx status is mirrored
 * onto the response, anything else becomes 502. Every error body is
 * {@code {"error": "…"}}.
 */
@Tag(name = "Actions", description = "Mutations: delete, scale, rollout, node lifecycle, policy")
@RestController
@RequestMapping("/api/clusters/{ctx}/nodes/{name}")
public class NodesController {

  private final NodeLifecycleService nodes;

  public NodesController(NodeLifecycleService nodes) {
    this.nodes = nodes;
  }

  @Operation(
      summary = "Cordon a node",
      description =
          "Merge-patches spec.unschedulable=true — the node stops accepting"
              + " new pods. kubectl cordon equivalent.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Node cordoned"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown node or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PostMapping("/cordon")
  NodeActionResult cordon(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Node name") @PathVariable String name) {
    return nodes.cordon(ctx, name);
  }

  @Operation(
      summary = "Uncordon a node",
      description =
          "Merge-patches spec.unschedulable=false — the node becomes"
              + " schedulable again. kubectl uncordon equivalent.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Node uncordoned"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown node or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PostMapping("/uncordon")
  NodeActionResult uncordon(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Node name") @PathVariable String name) {
    return nodes.uncordon(ctx, name);
  }

  @Operation(
      summary = "Drain a node",
      description =
          "Cordons the node, then evicts every non-DaemonSet pod via the"
              + " policy/v1 Eviction API and waits for termination. Mirror"
              + " (static) pods are skipped; DaemonSet-managed pods refuse"
              + " the drain unless ignoreDaemonSets is set. Evictions"
              + " blocked by a PodDisruptionBudget (upstream 429/422)"
              + " aggregate into a 409 listing the blocking PDB names;"
              + " force deletes those pods directly after the grace"
              + " period instead.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Drain result — evicted, forceDeleted, skippedDaemonSetPods"),
    @ApiResponse(responseCode = "400", description = "Invalid drain options — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown node or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "409", description = "Drain blocked — DaemonSet pods without ignoreDaemonSets, or PDB-blocked evictions (blocking PDB names in {\"error\": \"…\"})"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "504", description = "timeoutSeconds elapsed with pods still terminating — {\"error\": \"…\"}")
  })
  @PostMapping("/drain")
  DrainResult drain(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Node name") @PathVariable String name,
      @RequestBody(required = false) DrainRequest body) {
    return nodes.drain(
        ctx,
        name,
        body != null ? body.gracePeriodSeconds() : null,
        body != null && Boolean.TRUE.equals(body.ignoreDaemonSets()),
        body != null && Boolean.TRUE.equals(body.force()),
        body != null ? body.timeoutSeconds() : null);
  }

  @Operation(
      summary = "Update node taints",
      description =
          "Merge-patches spec.taints: add entries replace a taint of the"
              + " same key+effect; remove entries drop matching taints (a"
              + " null effect removes every taint with that key). effect"
              + " must be NoSchedule, PreferNoSchedule, or NoExecute."
              + " kubectl taint equivalent.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Taints applied"),
    @ApiResponse(responseCode = "400", description = "Missing body or invalid effect — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown node or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PatchMapping("/taints")
  NodeActionResult taints(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Node name") @PathVariable String name,
      @RequestBody(required = false) TaintsRequest body) {
    if (body == null) {
      throw new InvalidNodeRequestException(
          "taints requires a body of {add: [...], remove: [...]}");
    }
    return nodes.updateTaints(ctx, name, body.add(), body.remove());
  }

  @ExceptionHandler(InvalidNodeRequestException.class)
  ResponseEntity<Map<String, String>> badRequest(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler({NodeNotFoundException.class, UnknownConnectionException.class})
  ResponseEntity<Map<String, String>> notFound(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(DrainConflictException.class)
  ResponseEntity<Map<String, String>> conflict(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(DrainTimeoutException.class)
  ResponseEntity<Map<String, String>> timeout(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).body(Map.of("error", e.getMessage()));
  }

  /** Mirror the API server's 4xx onto the response; anything else is a gateway error. */
  @ExceptionHandler(UpstreamException.class)
  ResponseEntity<Map<String, String>> upstream(UpstreamException e) {
    HttpStatus resolved = HttpStatus.resolve(e.status());
    HttpStatus status =
        e.status() >= 400 && e.status() < 500 && resolved != null
            ? resolved
            : HttpStatus.BAD_GATEWAY;
    return ResponseEntity.status(status).body(Map.of("error", e.getMessage()));
  }
}
