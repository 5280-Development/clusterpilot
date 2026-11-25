package io.github.fifty280.cluster.pilot.gen;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.gen.GeneratorService.GeneratorConflictException;
import io.github.fifty280.cluster.pilot.gen.GeneratorService.GeneratorNotFoundException;
import io.github.fifty280.cluster.pilot.gen.GeneratorService.InvalidGeneratorRequestException;
import io.github.fifty280.cluster.pilot.gen.GeneratorService.UpstreamException;
import io.github.fifty280.cluster.pilot.gen.dto.GeneratorResult;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-910 — the kubectl generators:
 *
 * <ul>
 *   <li>{@code POST /api/clusters/{ctx}/kinds/{kind}/{ns}/{name}/expose} body
 *       {@code {"port": n, "targetPort": n?, "protocol": "…"?, "type": "…"?,
 *       "name": "…"?}} creates a {@code v1 Service} selecting the workload's
 *       pod-template labels — the {@code kubectl expose} equivalent.
 *       Deployments, statefulsets, daemonsets, replicasets and pods only.
 *   <li>{@code POST /api/clusters/{ctx}/namespaces/{ns}/create} body
 *       {@code {"kind": "…", "name": "…", "params": {…}}} generates and
 *       creates a minimal manifest for {@code deployment} ({@code image},
 *       {@code replicas}), {@code service} ({@code port}, {@code
 *       targetPort}), {@code configmap} ({@code data}) or {@code secret}
 *       ({@code stringData}) — the {@code kubectl create <kind>} skeleton.
 * </ul>
 *
 * <p>Routes live under {@code /api/clusters/**}, so both POSTs are covered by
 * {@code MutationPolicyInterceptor} automatically — a read-only or
 * protected-and-locked connection is denied with 403 {@code mutation_denied}
 * before any code here runs.
 *
 * <p>Upstream API-server errors surface verbatim: a 4xx status is mirrored
 * onto the response, anything else becomes 502. Every error body is
 * {@code {"error": "…"}}.
 */
@Tag(name = "Actions", description = "Mutations: delete, scale, rollout, expose, create, wait")
@RestController
public class GeneratorController {

  private final GeneratorService generators;

  public GeneratorController(GeneratorService generators) {
    this.generators = generators;
  }

  /**
   * Expose: {@code {"port": 80, "targetPort": 8080?, "protocol": "TCP"?,
   * "type": "ClusterIP"?, "name": "…"?}} — creates a Service selecting the
   * workload's pod labels; the name defaults to the target's.
   */
  @Operation(
      summary = "Expose a workload as a Service",
      description =
          "Creates a v1 Service whose selector is the workload's pod labels"
              + " (spec.template.metadata.labels for deployments,"
              + " statefulsets, daemonsets and replicasets; metadata.labels"
              + " for pods) — the kubectl expose equivalent. The service name"
              + " defaults to the target name; targetPort defaults to port,"
              + " protocol to TCP, type to ClusterIP.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Service created — GeneratorResult"),
    @ApiResponse(responseCode = "400", description = "Missing/invalid body or unsupported kind — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown kind/object or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "409", description = "A Service with the requested name already exists — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PostMapping("/api/clusters/{ctx}/kinds/{kind}/{ns}/{name}/expose")
  GeneratorResult expose(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Kind key (plural or group-qualified)") @PathVariable String kind,
      @Parameter(description = "Target namespace") @PathVariable String ns,
      @Parameter(description = "Workload name") @PathVariable String name,
      @RequestBody(required = false) ExposeRequest body) {
    if (body == null) {
      throw new InvalidGeneratorRequestException("expose requires a body of {\"port\": n}");
    }
    return generators.expose(
        ctx, kind, ns, name, body.port(), body.targetPort(), body.protocol(), body.type(),
        body.name());
  }

  /**
   * Create: {@code {"kind": "deployment|service|configmap|secret", "name":
   * "…", "params": {…}}} — generates a minimal manifest and creates it
   * server-side.
   */
  @Operation(
      summary = "Create a generated skeleton resource",
      description =
          "Generates a minimal manifest and creates it server-side — the"
              + " kubectl create <kind> skeleton equivalent. Kinds and their"
              + " params: deployment (image required, replicas optional),"
              + " service (port required, targetPort optional), configmap"
              + " (data map), secret (stringData map).")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Resource created — GeneratorResult"),
    @ApiResponse(responseCode = "400", description = "Unknown generator kind or missing/invalid params — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "No managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "409", description = "A resource of that kind/name already exists — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PostMapping("/api/clusters/{ctx}/namespaces/{ns}/create")
  GeneratorResult create(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Namespace to create into") @PathVariable String ns,
      @RequestBody(required = false) CreateRequest body) {
    if (body == null) {
      throw new InvalidGeneratorRequestException(
          "create requires a body of {\"kind\": \"…\", \"name\": \"…\", \"params\": {…}}");
    }
    return generators.create(ctx, ns, body.kind(), body.name(), body.params());
  }

  public record ExposeRequest(
      Integer port, Integer targetPort, String protocol, String type, String name) {}

  public record CreateRequest(String kind, String name, Map<String, Object> params) {}

  @ExceptionHandler(InvalidGeneratorRequestException.class)
  ResponseEntity<Map<String, String>> badRequest(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler({
    GeneratorNotFoundException.class,
    UnknownKindException.class,
    UnknownConnectionException.class
  })
  ResponseEntity<Map<String, String>> notFound(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(GeneratorConflictException.class)
  ResponseEntity<Map<String, String>> conflict(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
  }

  /** Mirror the API server's 4xx onto the response; anything else is a gateway error. */
  @ExceptionHandler(UpstreamException.class)
  ResponseEntity<Map<String, String>> upstream(UpstreamException e) {
    HttpStatus resolved = HttpStatus.resolve(e.status());
    HttpStatus status =
        e.status() >= 400 && e.status() < 500 && resolved != null
            ? resolved
            : HttpStatus.BAD_GATEWAY;
    return ResponseEntity.status(status).body(Map.of("error", e.getMessage()));
  }
}
