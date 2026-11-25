package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.namespace.NamespaceOverviewService;
import io.github.fifty280.cluster.pilot.namespace.dto.NamespaceOverview;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-006.1 — the namespace-view overview aggregation:
 * {@code GET /api/clusters/{context}/namespaces/overview?namespaces=a,b}.
 * Returns one {@link NamespaceOverview} per requested namespace, in request
 * order; the multi-cluster selection is fanned out per context by the client.
 */
@Tag(
    name = "Discovery",
    description = "Kind registry, namespaces and resource search")
@RestController
@RequestMapping("/api/clusters/{context}/namespaces")
public class NamespaceController {

  private final NamespaceOverviewService overviews;

  public NamespaceController(NamespaceOverviewService overviews) {
    this.overviews = overviews;
  }

  @Operation(
      summary = "Namespace overview",
      description =
          "Aggregated resource counts/health per requested namespace,"
              + " in request order.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Overview list"),
    @ApiResponse(
        responseCode = "400",
        description = "Missing required 'namespaces' parameter"),
    @ApiResponse(
        responseCode = "404",
        description =
            "No managed connection for {context} (plain-text body)")
  })
  @GetMapping("/overview")
  public List<NamespaceOverview> overview(
      @Parameter(description = "Connected context name")
          @PathVariable
          String context,
      @Parameter(
              description =
                  "Namespaces to summarize (comma-separated, required)")
          @RequestParam
          List<String> namespaces) {
    return overviews.overview(context, namespaces);
  }

  @ExceptionHandler(UnknownConnectionException.class)
  ResponseEntity<String> notFound(UnknownConnectionException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(e.getMessage());
  }
}
