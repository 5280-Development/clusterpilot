package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.action.ProtectedContextGuard;
import io.github.fifty280.cluster.pilot.action.ProtectedContextGuard.PolicyError;
import io.github.fifty280.cluster.pilot.action.ProtectedContextGuard.Verdict;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import io.github.fifty280.cluster.pilot.pf.PortForwardService;
import io.github.fifty280.cluster.pilot.pf.ServiceTargetResolver.UnresolvableTargetException;
import io.github.fifty280.cluster.pilot.pf.dto.TunnelDescriptor;
import io.github.fifty280.cluster.pilot.pf.saved.SavedPortForwardConfig;
import io.github.fifty280.cluster.pilot.pf.saved.SavedPortForwardStore;
import io.github.fifty280.cluster.pilot.pf.saved.SavedPortForwardStore.DuplicateNameException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-206.2/.3 — saved port-forward configurations:
 * {@code GET|POST /api/portforwards/saved},
 * {@code GET|DELETE /api/portforwards/saved/{name}} and
 * {@code POST /api/portforwards/saved/{name}/launch}.
 *
 * <ul>
 *   <li>{@code POST} validates and persists a config under the caller's owner
 *       ({@link ConnectionOwnerResolver#current()}) — {@code 201} + the
 *       record; a name already taken → {@code 409}. Configs carry no
 *       credential material; {@code context} is data, not a connection key.
 *   <li>{@code GET} list/by-name answers only the caller's own configs;
 *       unknown (or foreign-owned) names → {@code 404}.
 *   <li>{@code DELETE /{name}} → {@code 204}, {@code 404} on a miss.
 *   <li>{@code POST /{name}/launch} opens the saved tunnel through
 *       {@link PortForwardService#forward} — the identical code path (and
 *       capability/target resolution) as {@code POST
 *       /api/clusters/{ctx}/portforwards} — and answers {@code 201} +
 *       {@link TunnelDescriptor}.
 * </ul>
 *
 * <p><b>Mutation policy on launch.</b> These routes sit outside
 * {@code /api/clusters/**}, so {@code MutationPolicyInterceptor} never fires
 * here. Store writes are per-owner app state, not cluster mutations — they
 * need no gate. Launch <em>is</em> a cluster mutation: it resolves the
 * caller's {@code (owner, config.context)} session and applies
 * {@link ProtectedContextGuard} explicitly, reading the grant from the same
 * {@code X-Unlock-Grant} header the interceptor uses. A deny answers
 * {@code 403} with the identical {@link PolicyError}
 * ({@code mutation_denied}) body shape. No session → the launch falls
 * through to {@code forward}, which reports the not-connected conflict
 * exactly like a direct create ({@code 409}).
 *
 * <p><b>Hosted mode.</b> The controller is intentionally unprofiled — saved
 * configs are per-user app state in both modes. {@link PortForwardService}
 * is {@code @Profile("local")}, so under hosted the launch path has no bean
 * and answers {@code 404} (unavailable like every other pf op), never a
 * {@code 500}.
 *
 * <p><b>Error mapping</b> (mirrors {@link PortForwardsController}):
 * validation failures ({@link IllegalArgumentException} from the
 * {@link SavedPortForwardConfig} contract, malformed/unreadable bodies) →
 * {@code 400}; unknown name → {@code 404}; duplicate name → {@code 409};
 * {@link UnresolvableTargetException} → {@code 404}; no CONNECTED session →
 * {@code 409}; listener bind failure ({@link IOException}) → {@code 502}.
 */
@RestController
@Tag(name = "Networking", description = "Port-forward tunnels and saved forwards")
@RequestMapping("/api/portforwards/saved")
public class SavedPortForwardsController {

  private final SavedPortForwardStore store;
  private final ConnectionOwnerResolver owners;
  private final ClusterConnectionManager connections;
  private final ProtectedContextGuard guard;
  private final ObjectProvider<PortForwardService> portForwards;

  public SavedPortForwardsController(
      SavedPortForwardStore store,
      ConnectionOwnerResolver owners,
      ClusterConnectionManager connections,
      ProtectedContextGuard guard,
      ObjectProvider<PortForwardService> portForwards) {
    this.store = store;
    this.owners = owners;
    this.connections = connections;
    this.guard = guard;
    this.portForwards = portForwards;
  }

  @Operation(
      summary = "List saved port-forwards",
      description = "The caller's named port-forward configurations.")
  @ApiResponse(responseCode = "200", description = "Config list")
  @GetMapping
  public List<SavedPortForwardConfig> list() {
    return store.list(owners.current());
  }

  /**
   * Validates and persists the posted config. All field validation lives in
   * the {@link SavedPortForwardConfig} contract — any rejection surfaces as a
   * {@code 400} via the handlers below.
   */
  @Operation(
      summary = "Save a port-forward config",
      description =
          "Persists a named reusable config ({context, kind, namespace,"
              + " target, localPort?, remotePort}).")
  @ApiResponses({
    @ApiResponse(responseCode = "201", description = "Saved — the config"),
    @ApiResponse(responseCode = "400", description = "Malformed/unreadable body — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "409", description = "Name already taken — {\"error\": \"…\"}")
  })
  @PostMapping
  public ResponseEntity<SavedPortForwardConfig> save(
      @RequestBody SavedPortForwardConfig config) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(store.save(owners.current(), config));
  }

  @Operation(summary = "Get a saved port-forward")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "The config"),
    @ApiResponse(responseCode = "404", description = "Unknown name — {\"error\": \"…\"}")
  })
  @GetMapping("/{name}")
  public ResponseEntity<?> get(
      @Parameter(description = "Saved config name") @PathVariable String name) {
    return store
        .get(owners.current(), name)
        .<ResponseEntity<?>>map(ResponseEntity::ok)
        .orElseGet(() -> notFound(name));
  }

  @Operation(summary = "Delete a saved port-forward")
  @ApiResponses({
    @ApiResponse(responseCode = "204", description = "Deleted"),
    @ApiResponse(responseCode = "404", description = "Unknown name — {\"error\": \"…\"}")
  })
  @DeleteMapping("/{name}")
  public ResponseEntity<?> delete(
      @Parameter(description = "Saved config name") @PathVariable String name) {
    if (!store.delete(owners.current(), name)) {
      return notFound(name);
    }
    return ResponseEntity.noContent().build();
  }

  /**
   * Launches the saved config as a live tunnel — a normal tunnel create. The
   * explicit {@link ProtectedContextGuard} check stands in for the
   * interceptor coverage this route misses by living outside
   * {@code /api/clusters/**}.
   */
  @Operation(
      summary = "Launch a saved port-forward",
      description =
          "Opens a live tunnel from the named config. The explicit"
              + " mutation-policy guard stands in for the interceptor"
              + " coverage this route misses outside /api/clusters/**.")
  @ApiResponses({
    @ApiResponse(responseCode = "201", description = "Tunnel descriptor — live localhost port"),
    @ApiResponse(responseCode = "400", description = "Config invalid at launch — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection (PolicyError body)"),
    @ApiResponse(responseCode = "404", description = "Unknown name, unresolvable target, or launch unavailable in this deployment — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "409", description = "Connection not in a forwardable state — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Tunnel open failed — {\"error\": \"…\"}")
  })
  @PostMapping("/{name}/launch")
  public ResponseEntity<?> launch(
      @Parameter(description = "Saved config name") @PathVariable String name,
      HttpServletRequest request)
      throws IOException {
    String owner = owners.current();
    Optional<SavedPortForwardConfig> config = store.get(owner, name);
    if (config.isEmpty()) {
      return notFound(name);
    }
    PortForwardService service = portForwards.getIfAvailable();
    if (service == null) {
      // Hosted mode: tunnel ops are local-only — same 404 the cluster-scoped
      // pf routes give (HostedPortForwardAbsentIT), never an error.
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(Map.of("error", "port-forward launch is not available in this deployment"));
    }
    SavedPortForwardConfig cfg = config.get();
    Optional<ClusterSession> session = connections.session(owner, cfg.context());
    if (session.isPresent()) {
      Verdict verdict =
          guard.verdict(session.get(), request.getHeader(ProtectedContextGuard.GRANT_HEADER));
      if (!verdict.allowed()) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
            .body(
                new PolicyError(
                    "mutation_denied",
                    verdict.code(),
                    cfg.context(),
                    session.get().protection().name(),
                    verdict.message()));
      }
    }
    TunnelDescriptor tunnel =
        service.forward(
            cfg.context(),
            forwardKind(cfg.kind()),
            cfg.namespace(),
            cfg.target(),
            cfg.localPort() == null ? 0 : cfg.localPort(),
            cfg.remotePort());
    return ResponseEntity.status(HttpStatus.CREATED).body(tunnel);
  }

  /**
   * Maps a saved {@link SavedPortForwardConfig.Kind} to the
   * {@link PortForwardService#forward} target kind: {@code pod}→{@code
   * "pods"}, {@code service}→{@code "services"}, {@code workload}→
   * {@code "workloads"} (the service resolves the workload's selector to a
   * ready member pod itself, like the workload log fan-in). Kept local —
   * the service's kind constants are package-private and owned by
   * IMPL-tunnel-retarget.
   */
  private static String forwardKind(SavedPortForwardConfig.Kind kind) {
    return switch (kind) {
      case POD -> "pods";
      case SERVICE -> "services";
      case WORKLOAD -> "workloads";
    };
  }

  private static ResponseEntity<Map<String, String>> notFound(String name) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND)
        .body(Map.of("error", "unknown saved port-forward: " + name));
  }

  @ExceptionHandler(IllegalArgumentException.class)
  ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
  }

  /**
   * A body Jackson could not materialize — unknown {@code kind}, missing or
   * out-of-range ports, blank required fields all surface here because the
   * {@link SavedPortForwardConfig} contract throws from its compact
   * constructor. The record's message is the most specific cause.
   */
  @ExceptionHandler(HttpMessageNotReadableException.class)
  ResponseEntity<Map<String, String>> unreadableBody(HttpMessageNotReadableException e) {
    Throwable cause = e.getMostSpecificCause();
    String message =
        cause instanceof IllegalArgumentException ? cause.getMessage() : "malformed request body";
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", message));
  }

  @ExceptionHandler(DuplicateNameException.class)
  ResponseEntity<Map<String, String>> nameConflict(DuplicateNameException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(UnresolvableTargetException.class)
  ResponseEntity<Map<String, String>> targetNotFound(UnresolvableTargetException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(IllegalStateException.class)
  ResponseEntity<Map<String, String>> connectionStateConflict(IllegalStateException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(IOException.class)
  ResponseEntity<Map<String, String>> tunnelOpenFailed(IOException e) {
    return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("error", e.getMessage()));
  }
}
