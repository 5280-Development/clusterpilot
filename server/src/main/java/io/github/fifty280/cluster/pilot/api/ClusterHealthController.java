package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.health.HealthService;
import io.github.fifty280.cluster.pilot.health.dto.HealthSummary;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-013.1 — per-cluster health aggregation:
 * {@code GET /api/clusters/{context}/health[?namespace=…]}. Distinct from the
 * scaffold {@code HealthController}'s {@code /api/health} liveness probe.
 */
@Tag(
    name = "Clusters",
    description =
        "Kubeconfig contexts, connections, capabilities and per-cluster"
            + " health")
@RestController
@RequestMapping("/api/clusters/{context}")
public class ClusterHealthController {

  private final HealthService health;

  public ClusterHealthController(HealthService health) {
    this.health = health;
  }

  @Operation(
      summary = "Cluster health summary",
      description =
          "Aggregated health for the context's cluster, optionally"
              + " scoped to one namespace.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Health summary"),
    @ApiResponse(
        responseCode = "404",
        description =
            "No managed connection for {context} (plain-text body)")
  })
  @GetMapping("/health")
  public HealthSummary health(
      @Parameter(description = "Connected context name")
          @PathVariable
          String context,
      @Parameter(
              description =
                  "Scope the summary to one namespace (optional)")
          @RequestParam(required = false)
          String namespace) {
    return health.summary(context, namespace);
  }

  @ExceptionHandler(UnknownConnectionException.class)
  ResponseEntity<String> notFound(UnknownConnectionException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(e.getMessage());
  }
}
