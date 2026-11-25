package io.github.fifty280.cluster.pilot.rollout;

import io.github.fifty280.cluster.pilot.action.dto.ActionResult;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.resource.ResourceService.UnknownKindException;
import io.github.fifty280.cluster.pilot.rollout.RolloutService.InvalidRolloutException;
import io.github.fifty280.cluster.pilot.rollout.RolloutService.NoHistoryException;
import io.github.fifty280.cluster.pilot.rollout.RolloutService.RolloutNotFoundException;
import io.github.fifty280.cluster.pilot.rollout.RolloutService.RolloutNotSupportedException;
import io.github.fifty280.cluster.pilot.rollout.dto.RolloutRevision;
import io.github.fifty280.cluster.pilot.rollout.dto.RolloutStatus;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-904 — the {@code kubectl rollout} verbs, routed under
 * {@code /api/clusters/{ctx}/rollout/{kind}/{ns}/{name}}:
 *
 * <ul>
 *   <li>{@code GET .../status} — convergence flag, conditions, updated/desired
 *       replica counters. {@code {kind}} ∈ deployments/daemonsets/statefulsets.
 *   <li>{@code GET .../history} — the revision list: a deployment's owned
 *       ReplicaSets (revision annotation), a statefulset's/daemonset's owned
 *       ControllerRevisions.
 *   <li>{@code POST .../pause|resume} — merge-patches {@code spec.paused};
 *       deployments only.
 *   <li>{@code POST .../undo} — rolls a deployment's pod template back to the
 *       previous or {@code {"toRevision": n}}-named revision.
 * </ul>
 *
 * <p>Routes live under {@code /api/clusters/**}, so the POSTs are covered by
 * {@code MutationPolicyInterceptor} automatically — a read-only or
 * protected-and-locked connection is denied (403 {@code mutation_denied})
 * before any code here runs. Error bodies are {@code {"error": "…"}}
 * throughout: unknown kind/object/context and absent history are 404, an
 * API-server 4xx is mirrored verbatim, and any other upstream failure
 * becomes 502.
 */
@Tag(name = "Actions", description = "Mutations: delete, scale, rollout, policy")
@RestController
@RequestMapping("/api/clusters/{ctx}/rollout/{kind}/{ns}/{name}")
public class RolloutController {

  private final RolloutService rollout;

  public RolloutController(RolloutService rollout) {
    this.rollout = rollout;
  }

  /** kubectl rollout status — the convergence report. */
  @Operation(
      summary = "Rollout status",
      description =
          "kubectl rollout status: whether the rollout has converged"
              + " (observed generation, every desired replica on the current"
              + " pod template, old replicas drained, all updated replicas"
              + " ready), plus the workload's status conditions and the"
              + " updated/desired counters. Kind must be deployments,"
              + " daemonsets or statefulsets.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Rollout status"),
    @ApiResponse(responseCode = "400", description = "Unsupported kind — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "404", description = "Unknown kind/object or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @GetMapping("/status")
  RolloutStatus status(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "deployments | daemonsets | statefulsets") @PathVariable String kind,
      @Parameter(description = "Target namespace") @PathVariable String ns,
      @Parameter(description = "Object name") @PathVariable String name) {
    return rollout.status(ctx, kind, ns, name);
  }

  /** kubectl rollout history — the revision list, ascending. */
  @Operation(
      summary = "Rollout history",
      description =
          "kubectl rollout history: the workload's revisions ordered"
              + " ascending — a deployment's owned ReplicaSets read through"
              + " their deployment.kubernetes.io/revision annotation, a"
              + " statefulset's or daemonset's owned ControllerRevisions.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Revision list (possibly empty)"),
    @ApiResponse(responseCode = "400", description = "Unsupported kind — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "404", description = "Unknown kind/object or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @GetMapping("/history")
  List<RolloutRevision> history(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "deployments | daemonsets | statefulsets") @PathVariable String kind,
      @Parameter(description = "Target namespace") @PathVariable String ns,
      @Parameter(description = "Object name") @PathVariable String name) {
    return rollout.history(ctx, kind, ns, name);
  }

  /** kubectl rollout pause — merge-patch {@code spec.paused=true}. */
  @Operation(
      summary = "Pause a deployment's rollout",
      description =
          "Merge-patches spec.paused=true — the kubectl rollout pause"
              + " equivalent. Deployments only; other kinds are rejected 400.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Action result"),
    @ApiResponse(responseCode = "400", description = "Non-deployment kind — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown kind/object or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PostMapping("/pause")
  ResponseEntity<ActionResult> pause(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "deployments only") @PathVariable String kind,
      @Parameter(description = "Target namespace") @PathVariable String ns,
      @Parameter(description = "Object name") @PathVariable String name) {
    return ResponseEntity.ok(rollout.setPaused(ctx, kind, ns, name, true));
  }

  /** kubectl rollout resume — merge-patch {@code spec.paused=false}. */
  @Operation(
      summary = "Resume a paused deployment",
      description =
          "Merge-patches spec.paused=false — the kubectl rollout resume"
              + " equivalent. Deployments only; other kinds are rejected 400.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Action result"),
    @ApiResponse(responseCode = "400", description = "Non-deployment kind — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown kind/object or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PostMapping("/resume")
  ResponseEntity<ActionResult> resume(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "deployments only") @PathVariable String kind,
      @Parameter(description = "Target namespace") @PathVariable String ns,
      @Parameter(description = "Object name") @PathVariable String name) {
    return ResponseEntity.ok(rollout.setPaused(ctx, kind, ns, name, false));
  }

  /**
   * kubectl rollout undo — optional {@code {"toRevision": n}}; absent, rolls
   * back to the previous recorded revision. Deployments only.
   */
  @Operation(
      summary = "Roll back a deployment",
      description =
          "Re-applies the pod template recorded on the target revision's"
              + " ReplicaSet — the kubectl rollout undo equivalent. Body"
              + " {\"toRevision\": n} selects a revision; an absent/empty"
              + " body rolls back to the previous one. Deployments only;"
              + " 404 when there is no history (or no such revision).")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Action result"),
    @ApiResponse(responseCode = "400", description = "Non-deployment kind or invalid toRevision — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown kind/object/context, no history, or revision not recorded — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PostMapping("/undo")
  ResponseEntity<ActionResult> undo(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "deployments only") @PathVariable String kind,
      @Parameter(description = "Target namespace") @PathVariable String ns,
      @Parameter(description = "Object name") @PathVariable String name,
      @RequestBody(required = false) UndoRequest body) {
    Integer toRevision = body != null ? body.toRevision() : null;
    return ResponseEntity.ok(rollout.undo(ctx, kind, ns, name, toRevision));
  }

  public record UndoRequest(Integer toRevision) {}

  @ExceptionHandler({RolloutNotSupportedException.class, InvalidRolloutException.class})
  ResponseEntity<Map<String, String>> badRequest(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler({
    UnknownKindException.class,
    UnknownConnectionException.class,
    RolloutNotFoundException.class,
    NoHistoryException.class
  })
  ResponseEntity<Map<String, String>> notFound(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }

  /** Mirror the API server's 4xx; anything else is a gateway error. */
  @ExceptionHandler(KubernetesClientException.class)
  ResponseEntity<Map<String, String>> upstream(KubernetesClientException e) {
    int code = e.getCode();
    HttpStatus resolved = HttpStatus.resolve(code);
    HttpStatus status =
        code >= 400 && code < 500 && resolved != null ? resolved : HttpStatus.BAD_GATEWAY;
    String message = e.getMessage() != null ? e.getMessage() : "cluster error";
    return ResponseEntity.status(status).body(Map.of("error", message));
  }
}
