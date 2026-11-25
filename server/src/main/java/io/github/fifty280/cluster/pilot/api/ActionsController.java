package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.action.ActionService;
import io.github.fifty280.cluster.pilot.action.ActionService.ActionNotSupportedException;
import io.github.fifty280.cluster.pilot.action.ActionService.InvalidActionException;
import io.github.fifty280.cluster.pilot.action.dto.ActionResult;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.resource.ResourceService.UnknownKindException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-010.1 — mutating quick-action endpoints:
 * {@code POST /api/clusters/{ctx}/kinds/{kind}/{ns}/{name}/scale|restart|delete}.
 *
 * <p>{@code {ns}} is the target's namespace; {@code -} marks a cluster-scoped
 * target. Request bodies: scale takes {@code {"replicas": n}}; delete takes
 * an optional {@code {"propagationPolicy": "Foreground|Background|Orphan"}}
 * (default Background); restart takes no body.
 *
 * <p>Routes live under {@code /api/clusters/**}, so all three verbs are
 * covered by {@code MutationPolicyInterceptor} automatically — a read-only or
 * protected-and-locked connection is denied before any code here runs, and
 * the policy verdict is enforced once, at the HTTP layer.
 *
 * <p>The {@link ActionResult} payload is always returned: success carries the
 * operation summary; an API-server error (e.g. RBAC 403) surfaces verbatim —
 * status and message — with 4xx codes mirrored onto the HTTP response.
 *
 * <p>REQ-905 — the kubectl imperative helpers:
 * {@code PATCH …/labels|annotations} (merge-patch {@code metadata.labels}/
 * {@code metadata.annotations}; a {@code null} value removes the key),
 * {@code POST …/set-image|autoscale} (JSON-patch the named pod-template
 * container's image; create an {@code autoscaling/v2} HPA — 409 on a name
 * clash), and {@code GET …/wait?for=condition=<type>&timeout=} (polls until
 * the condition turns True — 200 — or the deadline, capped at 600s, expires
 * — 504; malformed {@code for} is a 400). {@code wait} is a safe-method
 * read; every other helper is gated by the same mutation policy as above.
 */
@Tag(name = "Actions", description = "Mutations: delete, scale, rollout, label/annotate, set-image, autoscale, wait")
@RestController
@RequestMapping("/api/clusters/{ctx}/kinds/{kind}/{ns}/{name}")
public class ActionsController {

  private final ActionService actions;

  public ActionsController(ActionService actions) {
    this.actions = actions;
  }

  /** Scale: {@code {"replicas": n}} → merge-patch {@code spec.replicas}. */
  @Operation(
      summary = "Scale a workload",
      description =
          "Merge-patches spec.replicas. The ActionResult is always"
              + " returned; an API-server error surfaces verbatim —"
              + " standard 4xx mirrored onto the HTTP response,"
              + " anything else becomes 502.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Action result"),
    @ApiResponse(responseCode = "400", description = "Missing/invalid {\"replicas\": n} body or unsupported kind — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown kind or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PostMapping("/scale")
  ResponseEntity<ActionResult> scale(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Kind key (plural or group-qualified)") @PathVariable String kind,
      @Parameter(description = "Target namespace; '-' for cluster-scoped kinds") @PathVariable String ns,
      @Parameter(description = "Object name") @PathVariable String name,
      @RequestBody(required = false) ScaleRequest body) {
    if (body == null || body.replicas() == null) {
      throw new InvalidActionException("scale requires a body of {\"replicas\": n}");
    }
    return respond(actions.scale(ctx, kind, ns, name, body.replicas()));
  }

  /** Rollout restart: stamps the restartedAt pod-template annotation. */
  @Operation(
      summary = "Rollout restart",
      description =
          "Stamps the restartedAt pod-template annotation — the"
              + " kubectl rollout restart equivalent.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Action result"),
    @ApiResponse(responseCode = "400", description = "Unsupported kind — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown kind or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PostMapping("/restart")
  ResponseEntity<ActionResult> restart(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Kind key (plural or group-qualified)") @PathVariable String kind,
      @Parameter(description = "Target namespace; '-' for cluster-scoped kinds") @PathVariable String ns,
      @Parameter(description = "Object name") @PathVariable String name) {
    return respond(actions.restart(ctx, kind, ns, name));
  }

  /**
   * Delete: optional {@code {"propagationPolicy": "…"}} → DELETE with the
   * policy in its DeleteOptions; absent policy means the API-server default
   * (Background).
   */
  @Operation(
      summary = "Delete a resource",
      description =
          "Deletes the object with the optional propagationPolicy in"
              + " its DeleteOptions (default: API-server Background).")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Action result"),
    @ApiResponse(responseCode = "400", description = "Invalid propagationPolicy — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown kind/object or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PostMapping("/delete")
  ResponseEntity<ActionResult> delete(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Kind key (plural or group-qualified)") @PathVariable String kind,
      @Parameter(description = "Target namespace; '-' for cluster-scoped kinds") @PathVariable String ns,
      @Parameter(description = "Object name") @PathVariable String name,
      @RequestBody(required = false) DeleteRequest body) {
    String policy = body != null ? body.propagationPolicy() : null;
    return respond(actions.delete(ctx, kind, ns, name, policy));
  }

  /**
   * Label: {@code {"labels": {"k": "v", "drop": null}}} → merge-patch {@code
   * metadata.labels}; a {@code null} value removes the key (kubectl {@code
   * label k-}).
   */
  @Operation(
      summary = "Label a resource",
      description =
          "Merge-patches metadata.labels — the kubectl label equivalent."
              + " A null value removes the key. The ActionResult is always"
              + " returned; an API-server error surfaces verbatim —"
              + " standard 4xx mirrored onto the HTTP response,"
              + " anything else becomes 502.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Action result"),
    @ApiResponse(responseCode = "400", description = "Missing/invalid {\"labels\": {…}} body — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown kind/object or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PatchMapping("/labels")
  ResponseEntity<ActionResult> labels(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Kind key (plural or group-qualified)") @PathVariable String kind,
      @Parameter(description = "Target namespace; '-' for cluster-scoped kinds") @PathVariable String ns,
      @Parameter(description = "Object name") @PathVariable String name,
      @RequestBody(required = false) LabelsRequest body) {
    if (body == null || body.labels() == null) {
      throw new InvalidActionException("labels requires a body of {\"labels\": {…}}");
    }
    return respond(actions.patchLabels(ctx, kind, ns, name, body.labels()));
  }

  /**
   * Annotate: {@code {"annotations": {"k": "v", "drop": null}}} → merge-patch
   * {@code metadata.annotations}; a {@code null} value removes the key.
   */
  @Operation(
      summary = "Annotate a resource",
      description =
          "Merge-patches metadata.annotations — the kubectl annotate"
              + " equivalent. A null value removes the key. The"
              + " ActionResult is always returned; an API-server error"
              + " surfaces verbatim — standard 4xx mirrored onto the HTTP"
              + " response, anything else becomes 502.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Action result"),
    @ApiResponse(responseCode = "400", description = "Missing/invalid {\"annotations\": {…}} body — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown kind/object or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PatchMapping("/annotations")
  ResponseEntity<ActionResult> annotations(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Kind key (plural or group-qualified)") @PathVariable String kind,
      @Parameter(description = "Target namespace; '-' for cluster-scoped kinds") @PathVariable String ns,
      @Parameter(description = "Object name") @PathVariable String name,
      @RequestBody(required = false) AnnotationsRequest body) {
    if (body == null || body.annotations() == null) {
      throw new InvalidActionException("annotations requires a body of {\"annotations\": {…}}");
    }
    return respond(actions.patchAnnotations(ctx, kind, ns, name, body.annotations()));
  }

  /**
   * Set image: {@code {"container": "c", "image": "img:tag"}} → JSON-patch
   * the named pod-template container's image on a
   * deployment/daemonset/statefulset.
   */
  @Operation(
      summary = "Set a container image",
      description =
          "JSON-patches spec.template.spec.containers[|initContainers]"
              + " to set the named container's image — the kubectl set"
              + " image equivalent. Deployments, daemonsets and"
              + " statefulsets only.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Action result"),
    @ApiResponse(responseCode = "400", description = "Missing/invalid body, unknown container, or unsupported kind — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown kind/object or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PostMapping("/set-image")
  ResponseEntity<ActionResult> setImage(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Kind key (plural or group-qualified)") @PathVariable String kind,
      @Parameter(description = "Target namespace; '-' for cluster-scoped kinds") @PathVariable String ns,
      @Parameter(description = "Object name") @PathVariable String name,
      @RequestBody(required = false) SetImageRequest body) {
    if (body == null) {
      throw new InvalidActionException(
          "set-image requires a body of {\"container\": \"…\", \"image\": \"…\"}");
    }
    return respond(actions.setImage(ctx, kind, ns, name, body.container(), body.image()));
  }

  /**
   * Autoscale: {@code {"min": n, "max": n, "cpuPercent": n?}} → creates an
   * {@code autoscaling/v2} HPA named after and targeting the object; a name
   * clash surfaces the API server's 409.
   */
  @Operation(
      summary = "Autoscale a workload",
      description =
          "Creates an autoscaling/v2 HorizontalPodAutoscaler targeting"
              + " the object — the kubectl autoscale equivalent. min may"
              + " be omitted (API-server default 1); cpuPercent adds the"
              + " CPU-utilization metric. Deployments, statefulsets and"
              + " replicasets only.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Action result"),
    @ApiResponse(responseCode = "400", description = "Missing/invalid body or unsupported kind — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown kind or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "409", description = "An HPA with the target name already exists"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PostMapping("/autoscale")
  ResponseEntity<ActionResult> autoscale(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Kind key (plural or group-qualified)") @PathVariable String kind,
      @Parameter(description = "Target namespace; '-' for cluster-scoped kinds") @PathVariable String ns,
      @Parameter(description = "Object name") @PathVariable String name,
      @RequestBody(required = false) AutoscaleRequest body) {
    if (body == null) {
      throw new InvalidActionException(
          "autoscale requires a body of {\"min\": n, \"max\": n, \"cpuPercent\": n?}");
    }
    return respond(
        actions.autoscale(ctx, kind, ns, name, body.min(), body.max(), body.cpuPercent()));
  }

  /**
   * Wait: {@code ?for=condition=<type>&timeout=<dur>} — polls the object
   * until the named {@code status.conditions} entry is True or the
   * (kubectl-style, e.g. {@code 30s}) timeout expires; capped at 600s. A
   * safe-method read, so the mutation policy never gates it.
   */
  @Operation(
      summary = "Wait for a condition",
      description =
          "Polls the object until status.conditions[type] is True or the"
              + " timeout expires — the kubectl wait"
              + " --for=condition=<type> equivalent. timeout is a Go-style"
              + " duration (default 30s, capped at 600s). An unmet"
              + " deadline answers 504.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Condition met — Action result"),
    @ApiResponse(responseCode = "400", description = "Missing/malformed ?for or bad timeout — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "404", description = "Unknown kind/object or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "504", description = "Timed out before the condition turned True")
  })
  @GetMapping("/wait")
  ResponseEntity<ActionResult> wait(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Kind key (plural or group-qualified)") @PathVariable String kind,
      @Parameter(description = "Target namespace; '-' for cluster-scoped kinds") @PathVariable String ns,
      @Parameter(description = "Object name") @PathVariable String name,
      @Parameter(description = "Wait spec — only condition=<type> is supported")
          @RequestParam(name = "for", required = false) String forSpec,
      @Parameter(description = "Go-style timeout (e.g. 30s, 1m30s); default 30s, capped at 600s")
          @RequestParam(required = false) String timeout) {
    ActionResult result = actions.waitForCondition(ctx, kind, ns, name, forSpec, timeout);
    if (!result.success() && result.status() == HttpStatus.GATEWAY_TIMEOUT.value()) {
      return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).body(result);
    }
    return respond(result);
  }

  /** Mirror the API server's 4xx onto the response; anything else is a gateway error. */
  private static ResponseEntity<ActionResult> respond(ActionResult result) {
    if (result.success()) {
      return ResponseEntity.ok(result);
    }
    HttpStatus resolved = HttpStatus.resolve(result.status());
    HttpStatus status =
        result.status() >= 400 && result.status() < 500 && resolved != null
            ? resolved
            : HttpStatus.BAD_GATEWAY;
    return ResponseEntity.status(status).body(result);
  }

  public record ScaleRequest(Integer replicas) {}

  public record DeleteRequest(String propagationPolicy) {}

  public record LabelsRequest(Map<String, String> labels) {}

  public record AnnotationsRequest(Map<String, String> annotations) {}

  public record SetImageRequest(String container, String image) {}

  public record AutoscaleRequest(Integer min, Integer max, Integer cpuPercent) {}

  @ExceptionHandler({InvalidActionException.class, ActionNotSupportedException.class})
  ResponseEntity<Map<String, String>> badRequest(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler({UnknownKindException.class, UnknownConnectionException.class})
  ResponseEntity<Map<String, String>> notFound(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }
}
