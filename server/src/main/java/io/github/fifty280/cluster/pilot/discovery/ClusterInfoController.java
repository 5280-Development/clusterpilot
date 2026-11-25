package io.github.fifty280.cluster.pilot.discovery;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.discovery.dto.ClusterInfo;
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
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-913 — {@code GET /api/clusters/{ctx}/info}, the {@code kubectl
 * cluster-info} equivalent: the API server's version payload, the
 * control-plane URL, and every node's kubelet version.
 *
 * <p>The route lives under {@code /api/clusters/**} as a GET — a safe
 * method, so the mutation-policy interceptor never engages. Error bodies are
 * {@code {"error": "…"}}: an unmanaged context is 404, an API-server 4xx is
 * mirrored verbatim, and any other upstream failure becomes 502.
 */
@Tag(
    name = "Discovery",
    description = "Kind registry, namespaces and resource search")
@RestController
public class ClusterInfoController {

  private final ClusterInfoService info;

  public ClusterInfoController(ClusterInfoService info) {
    this.info = info;
  }

  /** kubectl cluster-info — server version, control-plane URL, node kubelet versions. */
  @Operation(
      summary = "Cluster info (kubectl cluster-info)",
      description =
          "Returns {serverVersion{major, minor, gitVersion, platform},"
              + " controlPlaneUrl, nodes[{name, kubeletVersion}]} — the API"
              + " server's GET /version response, the endpoint the session"
              + " talks to, and each node's status.nodeInfo.kubeletVersion.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Cluster info"),
    @ApiResponse(
        responseCode = "404",
        description = "No managed connection for {ctx} — body is {\"error\": \"…\"}"),
    @ApiResponse(
        responseCode = "502",
        description = "Upstream cluster error (non-4xx) — body is {\"error\": \"…\"}")
  })
  @GetMapping("/api/clusters/{ctx}/info")
  ClusterInfo info(
      @Parameter(description = "Connected context name") @PathVariable String ctx) {
    return info.info(ctx);
  }

  @ExceptionHandler(UnknownConnectionException.class)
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
