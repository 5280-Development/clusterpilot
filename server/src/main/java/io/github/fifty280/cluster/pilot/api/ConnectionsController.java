package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.ClusterUnreachableException;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownContextException;
import io.github.fifty280.cluster.pilot.cluster.model.ClusterConnection;
import io.github.fifty280.cluster.pilot.cluster.model.ConnectRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Cluster connection lifecycle API (REQ-002.2): list managed connections,
 * connect/disconnect a kubeconfig context. The request body may carry a
 * {@code protection} flag (OPEN/PROTECTED/READ_ONLY, ConOps §3) stored on the
 * session and surfaced in the {@link ClusterConnection} DTO.
 */
@Tag(
    name = "Clusters",
    description =
        "Kubeconfig contexts, connections, capabilities and per-cluster"
            + " health")
@RestController
@RequestMapping("/api/clusters")
public class ConnectionsController {

  private final ClusterConnectionManager connectionManager;

  public ConnectionsController(ClusterConnectionManager connectionManager) {
    this.connectionManager = connectionManager;
  }

  @Operation(
      summary = "List connections",
      description =
          "Every managed cluster connection visible to the caller — in"
              + " hosted mode, only connections the caller's principal"
              + " owns plus shared registry clusters.")
  @ApiResponse(responseCode = "200", description = "Connection list")
  @GetMapping
  public List<ClusterConnection> connections() {
    return connectionManager.connections();
  }

  @Operation(
      summary = "Connect a context",
      description =
          "Opens (or adopts the caller's existing) session for a"
              + " kubeconfig context. The optional body sets the"
              + " protection mode (OPEN/PROTECTED/READ_ONLY).")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Connected"),
    @ApiResponse(
        responseCode = "404",
        description =
            "Unknown context — not in the caller's kubeconfig/vault"
                + " (plain-text body)"),
    @ApiResponse(
        responseCode = "502",
        description =
            "Cluster unreachable — the upstream API server did not"
                + " answer the probe (plain-text body)")
  })
  @PostMapping("/{context}/connect")
  public ClusterConnection connect(
      @Parameter(description = "Kubeconfig context name")
          @PathVariable
          String context,
      @RequestBody(required = false) ConnectRequest body) {
    return connectionManager.connect(
        new ConnectRequest(context, body != null ? body.protection() : null));
  }

  @Operation(
      summary = "Disconnect a context",
      description =
          "Closes the caller's session for the context — informers stop"
              + " and the Kubernetes client is released. In hosted mode"
              + " this is scoped to the calling principal.")
  @ApiResponses({
    @ApiResponse(responseCode = "204", description = "Disconnected"),
    @ApiResponse(
        responseCode = "404",
        description =
            "Unknown context or no such connection for the caller"
                + " (plain-text body)")
  })
  @PostMapping("/{context}/disconnect")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void disconnect(
      @Parameter(description = "Kubeconfig context name")
          @PathVariable
          String context) {
    connectionManager.disconnect(context);
  }

  @ExceptionHandler({UnknownContextException.class, UnknownConnectionException.class})
  ResponseEntity<String> notFound(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(e.getMessage());
  }

  @ExceptionHandler(ClusterUnreachableException.class)
  ResponseEntity<String> unreachable(ClusterUnreachableException e) {
    return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(e.getMessage());
  }
}
