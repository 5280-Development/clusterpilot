package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.helm.HelmBinaryResolver;
import io.github.fifty280.cluster.pilot.helm.HelmOperationManager;
import io.github.fifty280.cluster.pilot.helm.HelmOperationManager.HelmOpsSaturatedException;
import io.github.fifty280.cluster.pilot.helm.HelmOperationManager.HelmUnavailableException;
import io.github.fifty280.cluster.pilot.helm.HelmOperationManager.InvalidOperationException;
import io.github.fifty280.cluster.pilot.helm.HelmOperationManager.OpNotFoundException;
import io.github.fifty280.cluster.pilot.helm.dto.HelmAvailability;
import io.github.fifty280.cluster.pilot.helm.dto.HelmOpRequest;
import io.github.fifty280.cluster.pilot.helm.dto.HelmOpStatus;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.LinkedHashMap;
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
 * REQ-106.3/REQ-106.4 — helm lifecycle write endpoints:
 * {@code POST /api/clusters/{ctx}/helm/install|upgrade|rollback|uninstall}
 * each return {@code 202 {opId}}; {@code GET .../helm/ops/{opId}} polls the
 * operation's state, progress lines, verbatim stderr, and exit code;
 * {@code GET .../helm/availability} reports the resolved binary so the UI can
 * grey out write actions when helm is absent.
 *
 * <p>Routes live under {@code /api/clusters/{ctx}/...}, so the POSTs are
 * guarded by {@code MutationPolicyInterceptor} (read-only/protected contexts
 * deny before anything here runs) and hosted mode's context-scope
 * interceptor authorizes the caller's context access — both read the context
 * from the path itself, so the {@code {ctx}} variable name needs no
 * coordination.
 *
 * <p>"Helm unavailable" is a feature-disabled signal: a structured
 * {@code 409 {"error": "helm_unavailable"}}, never a server error.
 */
@Tag(name = "Helm", description = "Release catalog and Helm operations")
@RestController
@RequestMapping("/api/clusters/{ctx}/helm")
public class HelmOpsController {

  private final HelmOperationManager ops;
  private final HelmBinaryResolver resolver;

  public HelmOpsController(HelmOperationManager ops, HelmBinaryResolver resolver) {
    this.ops = ops;
    this.resolver = resolver;
  }

  @Operation(
      summary = "Helm install",
      description =
          "Starts an asynchronous helm install; poll the returned opId"
              + " via GET .../helm/ops/{opId}.")
  @ApiResponses({
    @ApiResponse(responseCode = "202", description = "Accepted — body is {\"opId\": \"…\"}"),
    @ApiResponse(responseCode = "400", description = "Invalid request body — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection"),
    @ApiResponse(responseCode = "404", description = "No managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "409", description = "helm_unavailable — no helm binary resolved — {\"error\": \"helm_unavailable\"}"),
    @ApiResponse(responseCode = "429", description = "helm_ops_saturated — concurrent-op limit reached")
  })
  @PostMapping("/install")
  ResponseEntity<Map<String, String>> install(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @RequestBody(required = false) HelmOpRequest.Install body) {
    return accepted(ops.install(ctx, body));
  }

  @Operation(
      summary = "Helm upgrade",
      description =
          "Starts an asynchronous helm upgrade; poll the returned opId"
              + " via GET .../helm/ops/{opId}.")
  @ApiResponses({
    @ApiResponse(responseCode = "202", description = "Accepted — body is {\"opId\": \"…\"}"),
    @ApiResponse(responseCode = "400", description = "Invalid request body — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection"),
    @ApiResponse(responseCode = "404", description = "No managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "409", description = "helm_unavailable — no helm binary resolved — {\"error\": \"helm_unavailable\"}"),
    @ApiResponse(responseCode = "429", description = "helm_ops_saturated — concurrent-op limit reached")
  })
  @PostMapping("/upgrade")
  ResponseEntity<Map<String, String>> upgrade(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @RequestBody(required = false) HelmOpRequest.Upgrade body) {
    return accepted(ops.upgrade(ctx, body));
  }

  @Operation(
      summary = "Helm rollback",
      description =
          "Starts an asynchronous helm rollback; poll the returned opId"
              + " via GET .../helm/ops/{opId}.")
  @ApiResponses({
    @ApiResponse(responseCode = "202", description = "Accepted — body is {\"opId\": \"…\"}"),
    @ApiResponse(responseCode = "400", description = "Invalid request body — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection"),
    @ApiResponse(responseCode = "404", description = "No managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "409", description = "helm_unavailable — no helm binary resolved — {\"error\": \"helm_unavailable\"}"),
    @ApiResponse(responseCode = "429", description = "helm_ops_saturated — concurrent-op limit reached")
  })
  @PostMapping("/rollback")
  ResponseEntity<Map<String, String>> rollback(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @RequestBody(required = false) HelmOpRequest.Rollback body) {
    return accepted(ops.rollback(ctx, body));
  }

  @Operation(
      summary = "Helm uninstall",
      description =
          "Starts an asynchronous helm uninstall; poll the returned"
              + " opId via GET .../helm/ops/{opId}.")
  @ApiResponses({
    @ApiResponse(responseCode = "202", description = "Accepted — body is {\"opId\": \"…\"}"),
    @ApiResponse(responseCode = "400", description = "Invalid request body — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection"),
    @ApiResponse(responseCode = "404", description = "No managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "409", description = "helm_unavailable — no helm binary resolved — {\"error\": \"helm_unavailable\"}"),
    @ApiResponse(responseCode = "429", description = "helm_ops_saturated — concurrent-op limit reached")
  })
  @PostMapping("/uninstall")
  ResponseEntity<Map<String, String>> uninstall(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @RequestBody(required = false) HelmOpRequest.Uninstall body) {
    return accepted(ops.uninstall(ctx, body));
  }

  /** Poll one operation's state + progress + stderr by handle. */
  @Operation(
      summary = "Helm operation status",
      description =
          "State, progress lines, verbatim stderr and exit code for"
              + " one asynchronous helm operation.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Operation status"),
    @ApiResponse(responseCode = "404", description = "Unknown opId or no managed connection — {\"error\": \"…\"}")
  })
  @GetMapping("/ops/{opId}")
  HelmOpStatus status(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Operation handle from a helm POST") @PathVariable String opId) {
    return ops.status(ctx, opId);
  }

  /**
   * Resolved-binary report for the UI's write-action enabled state. Served
   * from the resolver's memoized outcome — a poll never performs downloads,
   * checksum hashing, or version probes. The {@code {ctx}} segment exists
   * for route symmetry (and hosted-mode context authorization) only: helm
   * availability is context-independent, so an unknown context still answers
   * 200 in local profile. The server's absolute binary path is deliberately
   * not disclosed — the UI needs only {@code available}, {@code source}, and
   * {@code version}.
   */
  @Operation(
      summary = "Helm availability",
      description =
          "Resolved-binary report for the UI's write-action enabled"
              + " state — memoized, never downloads/probes. {ctx} is for"
              + " route symmetry; availability is context-independent,"
              + " so an unknown context still answers 200 in local mode.")
  @ApiResponse(responseCode = "200", description = "{available, source, version}")
  @GetMapping("/availability")
  Map<String, Object> availability(
      @Parameter(description = "Connected context name") @PathVariable String ctx) {
    HelmAvailability resolved = resolver.resolve();
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("available", resolved.available());
    body.put("source", resolved.source());
    body.put("version", resolved.version());
    return body;
  }

  private static ResponseEntity<Map<String, String>> accepted(HelmOpStatus op) {
    return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("opId", op.id()));
  }

  @ExceptionHandler(HelmUnavailableException.class)
  ResponseEntity<Map<String, String>> unavailable(HelmUnavailableException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT)
        .body(Map.of("error", "helm_unavailable", "message", e.getMessage()));
  }

  @ExceptionHandler(HelmOpsSaturatedException.class)
  ResponseEntity<Map<String, String>> saturated(HelmOpsSaturatedException e) {
    return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
        .body(Map.of("error", "helm_ops_saturated", "message", e.getMessage()));
  }

  @ExceptionHandler({UnknownConnectionException.class, OpNotFoundException.class})
  ResponseEntity<Map<String, String>> notFound(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(InvalidOperationException.class)
  ResponseEntity<Map<String, String>> badRequest(InvalidOperationException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
  }
}
