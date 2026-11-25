package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.detail.ResourceDetailService;
import io.github.fifty280.cluster.pilot.detail.ResourceDetailService.ObjectNotFoundException;
import io.github.fifty280.cluster.pilot.detail.dto.ResourceDetail;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-007.1 — the detail endpoint backing the tabbed detail view:
 * {@code GET /api/clusters/{context}/kinds/{kind}/{namespace}/{name}/detail}.
 * The namespace segment mirrors the UI route (the {@code _all} sentinel is
 * ignored for cluster-scoped kinds and simply misses for namespaced ones).
 */
@Tag(name = "Resources", description = "Resource lists, details, YAML views and diffs")
@RestController
public class ResourceDetailController {

  private final ResourceDetailService details;

  public ResourceDetailController(ResourceDetailService details) {
    this.details = details;
  }

  @Operation(
      summary = "Resource detail",
      description =
          "Full detail document for one object — the tabbed detail"
              + " view's payload. The namespace segment mirrors the UI"
              + " route: the _all sentinel is ignored for cluster-scoped"
              + " kinds and simply misses for namespaced ones.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Detail document"),
    @ApiResponse(
        responseCode = "404",
        description =
            "Object, kind, or connection not found — body is"
                + " {\"error\": \"…\"}")
  })
  @GetMapping("/api/clusters/{context}/kinds/{kind}/{namespace}/{name}/detail")
  public ResourceDetail detail(
      @Parameter(description = "Connected context name")
          @PathVariable
          String context,
      @Parameter(description = "Kind key (plural or group-qualified)")
          @PathVariable
          String kind,
      @Parameter(
              description =
                  "Object namespace; the literal _all sentinel is"
                      + " accepted for cluster-scoped kinds")
          @PathVariable
          String namespace,
      @Parameter(description = "Object name") @PathVariable String name) {
    return details.detail(context, kind, namespace, name);
  }

  @ExceptionHandler({
    ObjectNotFoundException.class,
    UnknownKindException.class,
    UnknownConnectionException.class
  })
  ResponseEntity<Map<String, String>> notFound(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }
}
