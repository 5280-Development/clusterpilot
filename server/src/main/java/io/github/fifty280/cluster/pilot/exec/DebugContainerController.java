package io.github.fifty280.cluster.pilot.exec;

import io.github.fifty280.cluster.pilot.action.dto.ActionResult;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.exec.DebugContainerService.InvalidDebugException;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-903.2 — the {@code kubectl debug} endpoint:
 * {@code POST /api/clusters/{ctx}/pods/{ns}/{name}/debug} injects an
 * ephemeral debug container into the pod (a merge patch on its {@code
 * ephemeralcontainers} subresource).
 *
 * <p>Body: {@code {"image": "…", "command": […]|"…"?, "targetContainer":
 * "…"?, "name": "…"?}} — {@code image} is required ({@code --image});
 * {@code command} is the debug container's argv (a string runs through
 * {@code sh -c}, matching the exec channel's convention); {@code
 * targetContainer} is kubectl's {@code --target}; {@code name} overrides
 * the generated {@code debugger-<rand>} container name.
 *
 * <p>Success is 202 — the patch is accepted, but the ephemeral container's
 * admission is asynchronous. The route lives under {@code
 * /api/clusters/**}, so the POST is covered by {@code
 * MutationPolicyInterceptor} automatically — a read-only or
 * protected-and-locked connection is denied (403 {@code mutation_denied})
 * before any code here runs. Upstream 4xx are mirrored verbatim; any other
 * upstream failure becomes 502.
 */
@Tag(name = "Observability", description = "Metrics and log histograms")
@RestController
@RequestMapping("/api/clusters/{ctx}/pods/{ns}/{name}")
public class DebugContainerController {

  private final DebugContainerService debug;

  public DebugContainerController(DebugContainerService debug) {
    this.debug = debug;
  }

  /** Debug: {@code {"image": "…"}} → merge-patch spec.ephemeralContainers. */
  @Operation(
      summary = "Inject an ephemeral debug container",
      description =
          "kubectl debug equivalent: merge-patches spec.ephemeralContainers"
              + " via the pod's ephemeralcontainers subresource. Accepted"
              + " asynchronously — the API server admits the container after"
              + " the patch lands. The request body carries {image,"
              + " command?, targetContainer?, name?}: command is argv as a"
              + " list, or a string wrapped as sh -c; name defaults to a"
              + " generated debugger-<rand>.")
  @ApiResponses({
    @ApiResponse(responseCode = "202", description = "Ephemeral container patch accepted"),
    @ApiResponse(responseCode = "400", description = "Missing/invalid body — no image — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown pod or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PostMapping("/debug")
  ResponseEntity<ActionResult> debug(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Target namespace") @PathVariable String ns,
      @Parameter(description = "Pod name") @PathVariable String name,
      @RequestBody(required = false) DebugRequest body) {
    if (body == null) {
      throw new InvalidDebugException("debug requires a body of {\"image\": \"…\"}");
    }
    return respond(
        debug.inject(
            ctx,
            ns,
            name,
            body.image(),
            command(body.command()),
            body.targetContainer(),
            body.name()));
  }

  /**
   * {@code command} normalization (the exec channel's convention): a JSON
   * list is the argv verbatim; a string runs under {@code sh -c}; anything
   * else is a 400.
   */
  private static List<String> command(Object command) {
    if (command == null) {
      return null;
    }
    if (command instanceof List<?> list) {
      return list.stream().map(String::valueOf).toList();
    }
    if (command instanceof String s && !s.isBlank()) {
      return List.of("sh", "-c", s);
    }
    throw new InvalidDebugException("command must be a list or a string");
  }

  /** 202 on success; mirror the API server's 4xx; anything else is a gateway error. */
  private static ResponseEntity<ActionResult> respond(ActionResult result) {
    if (result.success()) {
      return ResponseEntity.status(HttpStatus.ACCEPTED).body(result);
    }
    HttpStatus resolved = HttpStatus.resolve(result.status());
    HttpStatus status =
        result.status() >= 400 && result.status() < 500 && resolved != null
            ? resolved
            : HttpStatus.BAD_GATEWAY;
    return ResponseEntity.status(status).body(result);
  }

  public record DebugRequest(
      String image, Object command, String targetContainer, String name) {}

  @ExceptionHandler(InvalidDebugException.class)
  ResponseEntity<Map<String, String>> badRequest(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(UnknownConnectionException.class)
  ResponseEntity<Map<String, String>> notFound(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }
}
