package io.github.fifty280.cluster.pilot.authz;

import io.github.fifty280.cluster.pilot.authz.CanIService.CanIVerdict;
import io.github.fifty280.cluster.pilot.authz.CanIService.InvalidCanIRequestException;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.fabric8.kubernetes.client.KubernetesClientException;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-906 — {@code GET /api/clusters/{ctx}/can-i}, the {@code kubectl auth
 * can-i} equivalent: POSTs a {@code SelfSubjectAccessReview} to the context's
 * cluster and returns the verdict as {@code {allowed, reason?,
 * evaluationError?}}.
 *
 * <p>The route lives under {@code /api/clusters/**} as a GET, so hosted
 * mode's context-scope interceptor authorizes the caller's context access
 * before anything here runs (an unconnected context surfaces as 404) and the
 * mutation-policy interceptor never engages — the endpoint is a read from
 * this API's point of view even though a review is POSTed upstream.
 */
@Tag(name = "Security", description = "Caller identity and RBAC introspection")
@RestController
@RequestMapping("/api/clusters/{ctx}/can-i")
public class CanIController {

  private final CanIService canIService;

  public CanIController(CanIService canIService) {
    this.canIService = canIService;
  }

  @Operation(
      summary = "Self RBAC check (kubectl auth can-i)",
      description =
          "POSTs a SelfSubjectAccessReview to the context's cluster and"
              + " returns the verdict. An upstream 4xx is mirrored"
              + " verbatim; anything else becomes 502.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Access verdict"),
    @ApiResponse(
        responseCode = "400",
        description = "Missing verb or resource — body is {\"error\": \"…\"}"),
    @ApiResponse(
        responseCode = "404",
        description =
            "No managed connection for {ctx} — body is {\"error\": \"…\"}"),
    @ApiResponse(
        responseCode = "502",
        description =
            "Upstream cluster error (non-4xx) — body is {\"error\": \"…\"}")
  })
  @GetMapping
  CanIVerdict canI(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "RBAC verb — get, list, create, delete, …")
          @RequestParam(required = false)
          String verb,
      @Parameter(description = "Resource plural — pods, deployments, …")
          @RequestParam(required = false)
          String resource,
      @Parameter(description = "Optional subresource — status, scale, log, …")
          @RequestParam(required = false)
          String subresource,
      @Parameter(description = "Optional namespace (omit for cluster-scoped checks)")
          @RequestParam(required = false)
          String namespace,
      @Parameter(description = "Optional object name")
          @RequestParam(required = false)
          String name) {
    return canIService.canI(ctx, verb, resource, subresource, namespace, name);
  }

  @ExceptionHandler(InvalidCanIRequestException.class)
  ResponseEntity<Map<String, String>> badRequest(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(UnknownConnectionException.class)
  ResponseEntity<Map<String, String>> notFound(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }

  /**
   * The API server rejected the review — mirror a standard 4xx verbatim
   * ({@link HttpStatus#resolve}, so a non-standard 4xx never throws into an
   * unhandled 500); anything else becomes 502. Same convention as {@code
   * YamlController.clusterError}.
   */
  @ExceptionHandler(KubernetesClientException.class)
  ResponseEntity<Map<String, String>> clusterError(KubernetesClientException e) {
    int code = e.getCode();
    HttpStatus resolved = HttpStatus.resolve(code);
    HttpStatus status =
        code >= 400 && code < 500 && resolved != null ? resolved : HttpStatus.BAD_GATEWAY;
    return ResponseEntity.status(status)
        .body(Map.of("error", e.getMessage() != null ? e.getMessage() : "cluster error"));
  }
}
