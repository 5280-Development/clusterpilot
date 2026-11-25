package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.resource.ResourceService;
import io.github.fifty280.cluster.pilot.resource.ResourceService.UnknownKindException;
import io.github.fifty280.cluster.pilot.resource.dto.TableModel;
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
 * REQ-004.1 — the normalized table model for a core resource kind:
 * {@code GET /api/clusters/{context}/kinds/{kind}/table?namespace=…}. Kind
 * names resolve through {@code KindRegistry} (plural, singular or API kind
 * name, case-insensitive).
 *
 * <p>Phase-6 (ConOps §4): optional {@code owner} (uid) and {@code selector}
 * (label selector) params filter rows server-side over the informer cache —
 * the seam embedded related tables bind to. Malformed params → 400.
 */
@Tag(name = "Resources", description = "Resource lists, details, YAML views and diffs")
@RestController
@RequestMapping("/api/clusters/{context}/kinds")
public class ResourcesController {

  private final ResourceService resources;

  public ResourcesController(ResourceService resources) {
    this.resources = resources;
  }

  @Operation(
      summary = "Kind table model",
      description =
          "Normalized rows+columns for one kind, from the context's"
              + " informer cache. Kind resolves by plural, singular or"
              + " API kind name (case-insensitive).")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Table model"),
    @ApiResponse(
        responseCode = "400",
        description =
            "Malformed filter param — e.g. an unparseable label"
                + " selector (plain-text body)"),
    @ApiResponse(
        responseCode = "404",
        description =
            "Unknown kind or no managed connection for {context}"
                + " (plain-text body)")
  })
  @GetMapping("/{kind}/table")
  public TableModel table(
      @Parameter(description = "Connected context name")
          @PathVariable
          String context,
      @Parameter(
              description =
                  "Kind key: plural, group-qualified plural, singular"
                      + " or API kind name")
          @PathVariable
          String kind,
      @Parameter(
              description =
                  "Restrict to one namespace; omit for all namespaces")
          @RequestParam(required = false)
          String namespace,
      @Parameter(
              description =
                  "Restrict to children of the owner uid (embedded"
                      + " related tables)")
          @RequestParam(required = false)
          String owner,
      @Parameter(description = "Kubernetes label selector")
          @RequestParam(required = false)
          String selector) {
    return resources.table(context, kind, namespace, owner, selector);
  }

  @ExceptionHandler({UnknownKindException.class, UnknownConnectionException.class})
  ResponseEntity<String> notFound(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(e.getMessage());
  }

  /** Malformed filter params (e.g. an unparseable label selector) → 400. */
  @ExceptionHandler(IllegalArgumentException.class)
  ResponseEntity<String> badRequest(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(e.getMessage());
  }
}
