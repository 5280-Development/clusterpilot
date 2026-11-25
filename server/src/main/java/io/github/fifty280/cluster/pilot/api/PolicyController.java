package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.action.ProtectedContextGuard.PolicyError;
import io.github.fifty280.cluster.pilot.action.UnlockGrantService;
import io.github.fifty280.cluster.pilot.action.UnlockGrantService.UnlockGrant;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-011.2 — unlock grant lifecycle API.
 *
 * <p>{@code POST /api/clusters/{context}/unlock} issues a time-boxed,
 * per-connection grant (returned as {@code {"context", "grant",
 * "expiresAt"}}); the client presents it on mutating requests via the
 * {@code X-Unlock-Grant} header. {@code POST .../relock} revokes it early.
 * Unlock is only meaningful on PROTECTED connections: READ_ONLY is a policy
 * denial (it can never mutate), OPEN is a state conflict (it needs no grant).
 */
@Tag(name = "Actions", description = "Mutations: delete, scale, rollout, policy")
@RestController
@RequestMapping("/api/clusters")
public class PolicyController {

  private final ClusterConnectionManager connectionManager;
  private final UnlockGrantService grants;

  public PolicyController(
      ClusterConnectionManager connectionManager, UnlockGrantService grants) {
    this.connectionManager = connectionManager;
    this.grants = grants;
  }

  @Operation(
      summary = "Issue an unlock grant",
      description =
          "Issues a time-boxed, per-connection mutation grant"
              + " ({context, grant, expiresAt}); present it on mutating"
              + " requests via the X-Unlock-Grant header. Meaningful"
              + " only on PROTECTED connections.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Grant issued"),
    @ApiResponse(
        responseCode = "403",
        description =
            "unlock_denied — connection is READ_ONLY and can never"
                + " mutate (PolicyError body)"),
    @ApiResponse(
        responseCode = "404",
        description = "No managed connection (PolicyError body)"),
    @ApiResponse(
        responseCode = "409",
        description =
            "unlock_conflict — connection is OPEN and needs no grant"
                + " (PolicyError body)")
  })
  @PostMapping("/{context}/unlock")
  public ResponseEntity<?> unlock(
      @Parameter(description = "Connected context name")
          @PathVariable
          String context) {
    ClusterSession session = session(context);
    return switch (session.protection()) {
      case PROTECTED -> ResponseEntity.ok(grants.issue(session));
      case READ_ONLY ->
          ResponseEntity.status(HttpStatus.FORBIDDEN)
              .body(
                  new PolicyError(
                      "unlock_denied",
                      "read_only",
                      context,
                      session.protection().name(),
                      "connection '%s' is read-only; it cannot be unlocked"
                          .formatted(context)));
      case OPEN ->
          ResponseEntity.status(HttpStatus.CONFLICT)
              .body(
                  new PolicyError(
                      "unlock_conflict",
                      "not_protected",
                      context,
                      session.protection().name(),
                      "connection '%s' is not protected; no unlock grant is required"
                          .formatted(context)));
    };
  }

  @Operation(
      summary = "Revoke the unlock grant",
      description =
          "Revokes the connection's outstanding grant early — mutations"
              + " are denied again immediately.")
  @ApiResponses({
    @ApiResponse(responseCode = "204", description = "Grant revoked"),
    @ApiResponse(
        responseCode = "404",
        description = "No managed connection (PolicyError body)")
  })
  @PostMapping("/{context}/relock")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void relock(
      @Parameter(description = "Connected context name")
          @PathVariable
          String context) {
    grants.revoke(session(context));
  }

  private ClusterSession session(String context) {
    return connectionManager
        .session(context)
        .orElseThrow(() -> new UnknownConnectionException(context));
  }

  @ExceptionHandler(UnknownConnectionException.class)
  ResponseEntity<PolicyError> notFound(UnknownConnectionException e) {
    // PolicyError JSON, matching the rest of the policy API's error contract
    // so clients handle all policy errors uniformly.
    return ResponseEntity.status(HttpStatus.NOT_FOUND)
        .body(
            new PolicyError(
                "unknown_connection",
                "unknown_connection",
                e.context(),
                null,
                e.getMessage()));
  }
}
