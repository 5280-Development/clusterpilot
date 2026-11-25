package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.pf.PortForwardService;
import io.github.fifty280.cluster.pilot.pf.ServiceTargetResolver.UnresolvableTargetException;
import io.github.fifty280.cluster.pilot.pf.dto.TunnelDescriptor;
import java.io.IOException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-101.3 — port-forward tunnel lifecycle:
 * {@code POST|GET|DELETE /api/clusters/{ctx}/portforwards}, returning
 * {@link TunnelDescriptor}s (id, target, local/remote ports, state).
 *
 * <ul>
 *   <li>{@code POST} opens a {@code 127.0.0.1:<localPort>} listener through
 *       {@link PortForwardService} and answers {@code 201} + the descriptor;
 *       {@code localPort} may be omitted or {@code 0} for an ephemeral pick.
 *       {@code remotePort} in the descriptor is the resolved containerPort —
 *       for {@code "services"} targets the service port is mapped through
 *       {@code targetPort}, so it can differ from what was requested.
 *   <li>{@code GET} lists the live tunnels for the caller's
 *       {@code (owner, context)}.
 *   <li>{@code DELETE /{id}} terminates a tunnel — {@code 204} on success,
 *       {@code 404} when the id is unknown or already closed.
 * </ul>
 *
 * <p><b>Policy.</b> The routes live under {@code /api/clusters/**}, so
 * {@code MutationPolicyInterceptor} applies for free: POST/DELETE are
 * mutating and are denied ({@code 403 mutation_denied}) on read-only or
 * protected-and-locked connections before any code here runs.
 *
 * <p><b>Hosted mode (REQ-101.4).</b> The controller is
 * {@code @Profile("local")} like {@link PortForwardService} itself — under
 * hosted these mappings don't exist, so pf routes answer 404 after the
 * hosted authz interceptor: unmapped/denied, never an error.
 *
 * <p><b>Error mapping.</b> {@link IllegalArgumentException} (missing field,
 * bad kind, port out of range) → {@code 400};
 * {@link UnresolvableTargetException} (pod/service can't be resolved) →
 * {@code 404}; {@link IllegalStateException} (no CONNECTED session for the
 * context, or the session was torn down mid-open) → {@code 409};
 * {@link IOException} (the loopback listener could not be bound/opened) →
 * {@code 502}. Bodies carry the codebase's {@code {"error": "…"}} shape.
 */
@RestController
@Tag(name = "Networking", description = "Port-forward tunnels and saved forwards")
@RequestMapping("/api/clusters/{ctx}/portforwards")
@Profile("local")
public class PortForwardsController {

  private final PortForwardService portForwards;

  public PortForwardsController(PortForwardService portForwards) {
    this.portForwards = portForwards;
  }

  /**
   * Create body: {@code kind} ({@code "pods"}, {@code "services"} or
   * {@code "workloads"}), {@code namespace}, {@code name}, optional
   * {@code localPort} ({@code 0}/absent = ephemeral), required
   * {@code remotePort} (the service port for service targets — resolved to
   * the containerPort; the pod port directly for workload targets).
   * Service/workload tunnels self-heal (REQ-207): the descriptor reports
   * {@code backingPod}, a bounded {@code retargets} history, and a
   * {@code DEGRADED} state while no ready pod backs the tunnel.
   */
  public record CreateForwardRequest(
      String kind, String namespace, String name, Integer localPort, Integer remotePort) {}

  @Operation(
      summary = "Open a port-forward tunnel",
      description =
          "Binds a loopback port (0 = ephemeral) forwarding to the"
              + " target's remotePort. Local mode only — absent in"
              + " hosted deployments.")
  @ApiResponses({
    @ApiResponse(responseCode = "201", description = "Tunnel descriptor — live localhost port"),
    @ApiResponse(responseCode = "400", description = "Missing kind/namespace/name/remotePort — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection"),
    @ApiResponse(responseCode = "404", description = "Unresolvable target or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "409", description = "Connection not in a forwardable state — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Tunnel open failed upstream — {\"error\": \"…\"}")
  })
  @PostMapping
  public ResponseEntity<TunnelDescriptor> create(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @RequestBody(required = false) CreateForwardRequest body)
      throws IOException {
    if (body == null
        || body.kind() == null
        || body.kind().isBlank()
        || body.namespace() == null
        || body.namespace().isBlank()
        || body.name() == null
        || body.name().isBlank()
        || body.remotePort() == null) {
      throw new IllegalArgumentException(
          "request must carry kind, namespace, name and remotePort");
    }
    TunnelDescriptor tunnel =
        portForwards.forward(
            ctx,
            body.kind(),
            body.namespace(),
            body.name(),
            body.localPort() == null ? 0 : body.localPort(),
            body.remotePort());
    return ResponseEntity.status(HttpStatus.CREATED).body(tunnel);
  }

  @Operation(summary = "List live tunnels", description = "Active tunnels for the context.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Tunnel list"),
    @ApiResponse(responseCode = "404", description = "No managed connection — {\"error\": \"…\"}")
  })
  @GetMapping
  public List<TunnelDescriptor> list(
      @Parameter(description = "Connected context name") @PathVariable String ctx) {
    return portForwards.list(ctx);
  }

  @Operation(summary = "Terminate a tunnel", description = "Stops the tunnel and frees its local port.")
  @ApiResponses({
    @ApiResponse(responseCode = "204", description = "Terminated"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection"),
    @ApiResponse(responseCode = "404", description = "Unknown tunnel id — {\"error\": \"…\"}")
  })
  @DeleteMapping("/{id}")
  public ResponseEntity<Map<String, String>> terminate(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Tunnel id") @PathVariable String id) {
    if (!portForwards.terminate(ctx, id)) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(Map.of("error", "unknown tunnel: " + id));
    }
    return ResponseEntity.noContent().build();
  }

  @ExceptionHandler(IllegalArgumentException.class)
  ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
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
