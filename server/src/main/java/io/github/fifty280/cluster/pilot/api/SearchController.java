package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.search.SearchService;
import io.github.fifty280.cluster.pilot.search.dto.SearchHit;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-201.1 — {@code GET /api/clusters/{context}/search?q=&kinds=&limit=},
 * the palette's live resource-name source: name-substring hits across the
 * context's informer caches, bounded by {@code limit} (default 50, max
 * 100). The route lives under {@code /api/clusters/{context}} so hosted-mode
 * authorization scoping is automatic; an unknown or unowned context is a
 * 404 like every sibling endpoint.
 */
@Tag(
    name = "Discovery",
    description = "Kind registry, namespaces and resource search")
@RestController
@RequestMapping("/api/clusters/{context}")
public class SearchController {

  private final SearchService search;

  public SearchController(SearchService search) {
    this.search = search;
  }

  /**
   * The name-matched resources for one query.
   *
   * @param q name substring (case-insensitive); empty/blank → {@code []}
   * @param kinds optional kind filter — registry keys ({@code <plural>} /
   *     {@code <plural>.<group>}), comma-separated
   * @param limit result bound — default 50, clamped to 100
   */
  @Operation(
      summary = "Search resources by name",
      description =
          "Name-substring hits across the context's informer caches —"
              + " the command palette's live resource source. Empty or"
              + " blank q returns [].")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Hit list"),
    @ApiResponse(
        responseCode = "404",
        description =
            "No managed connection for {context} — body is"
                + " {\"error\": \"…\"}")
  })
  @GetMapping("/search")
  public List<SearchHit> search(
      @Parameter(description = "Connected context name")
          @PathVariable
          String context,
      @Parameter(description = "Name substring, case-insensitive")
          @RequestParam(required = false)
          String q,
      @Parameter(
              description =
                  "Kind filter — registry keys (<plural> or"
                      + " <plural>.<group>), comma-separated")
          @RequestParam(required = false)
          List<String> kinds,
      @Parameter(
              description = "Result bound — default 50, clamped to 100")
          @RequestParam(required = false)
          Integer limit) {
    return search.search(context, q, kinds, limit);
  }

  @ExceptionHandler(UnknownConnectionException.class)
  ResponseEntity<Map<String, String>> notFound(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }
}
