package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.metrics.MetricsService;
import io.github.fifty280.cluster.pilot.metrics.dto.UsageReport;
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
 * REQ-012.1 — per-cluster metrics usage:
 * {@code GET /api/clusters/{context}/metrics/pods[?namespace=…]} and
 * {@code GET /api/clusters/{context}/metrics/nodes}. An absent metrics-server
 * yields {@code 200 + available:false} — the graceful-degradation contract —
 * while an unknown connection is a genuine {@code 404}.
 */
@Tag(name = "Observability", description = "Metrics and log histograms")
@RestController
@RequestMapping("/api/clusters/{context}/metrics")
public class MetricsController {

  private final MetricsService metrics;

  public MetricsController(MetricsService metrics) {
    this.metrics = metrics;
  }

  @Operation(
      summary = "Pod CPU/memory usage",
      description =
          "Per-pod usage from metrics-server; a cluster without"
              + " metrics-server answers 200 with {available: false} —"
              + " the graceful-degradation contract, not an error.")
  @ApiResponses({
    @ApiResponse(
        responseCode = "200",
        description = "Usage report (available:false when unserved)"),
    @ApiResponse(
        responseCode = "404",
        description =
            "No managed connection for {context} (plain-text body)")
  })
  @GetMapping("/pods")
  public UsageReport pods(
      @Parameter(description = "Connected context name")
          @PathVariable
          String context,
      @Parameter(description = "Restrict to one namespace")
          @RequestParam(required = false)
          String namespace) {
    return metrics.pods(context, namespace);
  }

  @Operation(
      summary = "Node CPU/memory usage",
      description =
          "Per-node usage from metrics-server; degrades to"
              + " {available: false} like the pods report.")
  @ApiResponses({
    @ApiResponse(
        responseCode = "200",
        description = "Usage report (available:false when unserved)"),
    @ApiResponse(
        responseCode = "404",
        description =
            "No managed connection for {context} (plain-text body)")
  })
  @GetMapping("/nodes")
  public UsageReport nodes(
      @Parameter(description = "Connected context name")
          @PathVariable
          String context) {
    return metrics.nodes(context);
  }

  @ExceptionHandler(UnknownConnectionException.class)
  ResponseEntity<String> notFound(UnknownConnectionException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(e.getMessage());
  }
}
