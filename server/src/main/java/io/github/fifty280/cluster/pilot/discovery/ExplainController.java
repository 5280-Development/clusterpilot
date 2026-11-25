package io.github.fifty280.cluster.pilot.discovery;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.discovery.ExplainService.UnknownPathException;
import io.github.fifty280.cluster.pilot.discovery.dto.ExplainNode;
import io.github.fifty280.cluster.pilot.resource.ResourceService.UnknownKindException;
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
 * REQ-912 — {@code GET /api/clusters/{ctx}/explain/{kind}[?path=]}, the
 * {@code kubectl explain} equivalent: the kind's schema documentation tree
 * ({@code {name, type?, description?, fields[]}}) read from the cluster's
 * OpenAPI v2 document. {@code path} drills to a field subtree the way
 * {@code kubectl explain pod.spec.containers} does.
 *
 * <p>The route lives under {@code /api/clusters/**} as a GET — a safe
 * method, so the mutation-policy interceptor never engages. Error bodies are
 * {@code {"error": "…"}}: unknown context/kind/path is 404, an API-server
 * 4xx is mirrored verbatim, and any other upstream failure becomes 502.
 */
@Tag(
    name = "Discovery",
    description = "Kind registry, namespaces and resource search")
@RestController
@RequestMapping("/api/clusters/{ctx}/explain")
public class ExplainController {

  private final ExplainService explain;

  public ExplainController(ExplainService explain) {
    this.explain = explain;
  }

  /** kubectl explain — the kind's schema doc tree, optionally drilled by {@code path}. */
  @Operation(
      summary = "Explain a kind (kubectl explain)",
      description =
          "Returns the kind's OpenAPI schema documentation tree —"
              + " {name, type?, description?, fields[]} — with kubectl-style"
              + " display types (string, Object, []Object, map[string]string,"
              + " IntOrString). The optional path parameter drills to a field"
              + " subtree (e.g. spec.containers), mirroring"
              + " kubectl explain <kind>.<field>...")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Schema documentation tree"),
    @ApiResponse(
        responseCode = "404",
        description =
            "No managed connection, unknown kind, or unknown field path"
                + " — body is {\"error\": \"…\"}"),
    @ApiResponse(
        responseCode = "502",
        description = "Upstream cluster error (non-4xx) — body is {\"error\": \"…\"}")
  })
  @GetMapping("/{kind}")
  ExplainNode explain(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(
              description =
                  "Kind to explain — plural (pods), singular (pod), API kind name"
                      + " (Pod), or <plural>.<group> for CRDs")
          @PathVariable
          String kind,
      @Parameter(
              description =
                  "Optional dot-separated field path to drill into"
                      + " (e.g. spec.containers) — 404 when a segment matches no field")
          @RequestParam(required = false)
          String path) {
    return explain.explain(ctx, kind, path);
  }

  @ExceptionHandler({
    UnknownConnectionException.class,
    UnknownKindException.class,
    UnknownPathException.class
  })
  ResponseEntity<Map<String, String>> notFound(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }

  /** Mirror the API server's 4xx; anything else is a gateway error. */
  @ExceptionHandler(KubernetesClientException.class)
  ResponseEntity<Map<String, String>> upstream(KubernetesClientException e) {
    int code = e.getCode();
    HttpStatus resolved = HttpStatus.resolve(code);
    HttpStatus status =
        code >= 400 && code < 500 && resolved != null ? resolved : HttpStatus.BAD_GATEWAY;
    String message = e.getMessage() != null ? e.getMessage() : "cluster error";
    return ResponseEntity.status(status).body(Map.of("error", message));
  }
}
