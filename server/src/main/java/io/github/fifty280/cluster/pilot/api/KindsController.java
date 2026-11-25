package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import io.github.fifty280.cluster.pilot.crd.CrdDiscoveryService;
import io.github.fifty280.cluster.pilot.resource.KindRegistry;
import io.github.fifty280.cluster.pilot.resource.dto.TableModel.ColumnDef;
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
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-104.3 — the registered kind set for the UI's kind picker:
 * {@code GET /api/clusters/{context}/kinds} returns every kind in
 * {@link KindRegistry} — the static core set plus dynamically discovered CRD
 * kinds — with each kind's column model (framing +
 * {@code additionalPrinterColumns} for CRDs).
 *
 * <p>Membership is live: a discovered CRD kind appears as soon as
 * {@code CrdDiscoveryService} registers it and disappears again when the CRD
 * is deleted. The registry is global, so dynamic kinds are additionally
 * scoped to the requesting session's claims via {@link
 * CrdDiscoveryService#claims} — a CRD discovered only on another context's
 * cluster is not advertised here; opening one would otherwise demand-start a
 * retrying informer for a CRD that does not exist on this cluster
 * (FIX-review-crd-list-watch minor-1). A context with no managed connection
 * is a 404 like every other {@code /api/clusters/{context}/…} endpoint.
 */
@Tag(
    name = "Discovery",
    description = "Kind registry, namespaces and resource search")
@RestController
public class KindsController {

  private final ClusterConnectionManager connections;
  private final KindRegistry registry;
  private final CrdDiscoveryService discovery;
  private final ConnectionOwnerResolver ownerResolver;

  public KindsController(
      ClusterConnectionManager connections,
      KindRegistry registry,
      CrdDiscoveryService discovery,
      ConnectionOwnerResolver ownerResolver) {
    this.connections = connections;
    this.registry = registry;
    this.discovery = discovery;
    this.ownerResolver = ownerResolver;
  }

  /**
   * One pickable kind: the registry key ({@code <plural>.<group>} for CRDs —
   * what the table/detail/watch routes resolve), the API kind name, scope,
   * and the column model the table endpoint returns for it.
   */
  public record KindInfo(String kind, String kindName, boolean namespaced,
      List<ColumnDef> columns) {}

  @Operation(
      summary = "List pickable kinds",
      description =
          "Every kind in the registry — the static core set plus CRDs"
              + " discovered on this context's cluster — with each kind's"
              + " column model. Dynamic kinds appear/disappear with CRD"
              + " discovery.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Kind catalog"),
    @ApiResponse(
        responseCode = "404",
        description =
            "No managed connection for {context} — body is"
                + " {\"error\": \"…\"}")
  })
  @GetMapping("/api/clusters/{context}/kinds")
  public List<KindInfo> kinds(
      @Parameter(description = "Connected context name")
          @PathVariable
          String context) {
    String owner = ownerResolver.current();
    connections
        .session(owner, context)
        .orElseThrow(() -> new UnknownConnectionException(context));
    return registry.kinds().stream()
        // Static kinds are global by definition; dynamic kinds only when this
        // session's CRD discovery claims them (they exist on this cluster).
        .filter(def -> def.rdc() == null || discovery.claims(owner, context, def.kind()))
        .map(
            def ->
                new KindInfo(def.kind(), def.kindName(), def.namespaced(), def.columns()))
        .toList();
  }

  @ExceptionHandler(UnknownConnectionException.class)
  ResponseEntity<Map<String, String>> notFound(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }
}
