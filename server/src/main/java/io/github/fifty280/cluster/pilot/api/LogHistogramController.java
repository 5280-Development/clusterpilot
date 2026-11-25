package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.log.LogHistogramService;
import io.github.fifty280.cluster.pilot.log.dto.LogHistogram;
import io.github.fifty280.cluster.pilot.yaml.YamlService.InvalidRequestException;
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
 * REQ-205.1 — {@code GET /api/clusters/{context}/logs/histogram} answers
 * per-bucket log-line counts for a pod or workload target over
 * {@code [since, until]}: the server reads the target's logs bounded by a
 * line cap and request timeout, and flags {@code truncated} when either
 * bound cut coverage short.
 *
 * <p>Params: {@code target=<kind>/<name>} ({@code pods} or a workload
 * kind), {@code namespace}, {@code since}/{@code until} (RFC-3339),
 * {@code buckets} (default 60, max 500), optional {@code container}.
 * Malformed input is a 400 on the codebase's {@code {"error"}}
 * convention.
 *
 * <p>This is a scoped <em>read</em> (REQ-210.1): a safe method, so the
 * mutation-policy interceptor passes it under every protection level
 * like the sibling reads ({@code /search}, {@code /diff}). The route
 * lives under {@code /api/clusters/{ctx}}, so hosted-mode authorization
 * scoping is automatic — an unknown or unowned context is a 404 like
 * every sibling endpoint.
 */
@Tag(name = "Observability", description = "Metrics and log histograms")
@RestController
@RequestMapping("/api/clusters/{context}")
public class LogHistogramController {

  private final LogHistogramService histograms;

  public LogHistogramController(LogHistogramService histograms) {
    this.histograms = histograms;
  }

  /**
   * The {@code {bucketStart, count}[]} histogram for one target.
   *
   * @param target {@code <kind>/<name>} — {@code pods} or a workload kind
   * @param namespace target namespace
   * @param since range start (RFC-3339)
   * @param until range end (RFC-3339, inclusive)
   * @param buckets requested bucket count — default 60, max 500
   * @param container optional container filter
   */
  @Operation(
      summary = "Log volume histogram",
      description =
          "Per-bucket log-line counts for a pod or workload over"
              + " [since, until]. Reads the target's logs bounded by a"
              + " line cap and request timeout; {truncated: true} flags"
              + " coverage cut short by either bound.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Histogram buckets"),
    @ApiResponse(
        responseCode = "400",
        description =
            "Malformed target, timestamps, or bucket count — body is"
                + " {\"error\": \"…\"}"),
    @ApiResponse(
        responseCode = "404",
        description =
            "No managed connection for {context} — body is"
                + " {\"error\": \"…\"}"),
    @ApiResponse(
        responseCode = "502",
        description =
            "Upstream cluster rejected the read — standard 4xx"
                + " surfaced verbatim, non-4xx becomes 502 — body is"
                + " {\"error\": \"…\"}")
  })
  @GetMapping("/logs/histogram")
  LogHistogram histogram(
      @Parameter(description = "Connected context name")
          @PathVariable
          String context,
      @Parameter(
              description =
                  "<kind>/<name> — 'pods' or a workload kind")
          @RequestParam(required = false)
          String target,
      @Parameter(description = "Target namespace")
          @RequestParam(required = false)
          String namespace,
      @Parameter(description = "Range start (RFC-3339)")
          @RequestParam(required = false)
          String since,
      @Parameter(description = "Range end (RFC-3339, inclusive)")
          @RequestParam(required = false)
          String until,
      @Parameter(
              description = "Bucket count — default 60, max 500")
          @RequestParam(required = false)
          String buckets,
      @Parameter(description = "Container filter")
          @RequestParam(required = false)
          String container) {
    return histograms.histogram(context, target, namespace, since, until, buckets, container);
  }

  @ExceptionHandler(InvalidRequestException.class)
  ResponseEntity<Map<String, String>> badRequest(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(UnknownConnectionException.class)
  ResponseEntity<Map<String, String>> notFound(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }

  /**
   * The API server rejected the read — same convention as {@link
   * DiffController}: standard 4xx surfaced verbatim, anything else → 502.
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
