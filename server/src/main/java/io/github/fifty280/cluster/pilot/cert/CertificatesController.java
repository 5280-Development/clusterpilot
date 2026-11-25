package io.github.fifty280.cluster.pilot.cert;

import io.github.fifty280.cluster.pilot.action.dto.ActionResult;
import io.github.fifty280.cluster.pilot.cert.CertificateService.AlreadyDecidedException;
import io.github.fifty280.cluster.pilot.cert.CertificateService.CsrNotFoundException;
import io.github.fifty280.cluster.pilot.cert.CertificateService.UpstreamException;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-911 — certificate decision endpoints:
 * {@code POST /api/clusters/{ctx}/certificates/{name}/approve|deny}, the
 * {@code kubectl certificate approve} / {@code deny} equivalents.
 *
 * <p>The optional request body is {@code {"reason": "…", "message":
 * "…"}} — recorded verbatim on the decision condition; absent values fall
 * back to ClusterPilot defaults.
 *
 * <p>Routes live under {@code /api/clusters/**}, so both verbs are covered
 * by {@code MutationPolicyInterceptor} automatically — a read-only or
 * protected-and-locked connection is denied with 403
 * {@code mutation_denied} before any code here runs.
 *
 * <p>A CSR already carrying an Approved or Denied condition answers 409;
 * an unknown CSR or context answers 404. Upstream API-server errors surface
 * verbatim: a 4xx status is mirrored onto the response, anything else
 * becomes 502. Every error body is {@code {"error": "…"}}.
 */
@Tag(name = "Actions", description = "Mutations: delete, scale, rollout, node lifecycle, certificate decisions")
@RestController
@RequestMapping("/api/clusters/{ctx}/certificates/{name}")
public class CertificatesController {

  private final CertificateService certificates;

  public CertificatesController(CertificateService certificates) {
    this.certificates = certificates;
  }

  /**
   * Approve: appends {@code {type: Approved, status: True, reason,
   * message, lastUpdateTime}} to {@code status.conditions} via the
   * {@code approval} subresource.
   */
  @Operation(
      summary = "Approve a certificate signing request",
      description =
          "Appends an Approved condition to the CSR's status.conditions"
              + " via the approval subresource — the kubectl certificate"
              + " approve equivalent. The optional body carries {reason,"
              + " message} recorded on the condition.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "CSR approved — action result"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown CSR or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "409", description = "CSR already approved or denied — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PostMapping("/approve")
  ActionResult approve(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "CertificateSigningRequest name") @PathVariable String name,
      @RequestBody(required = false) DecisionRequest body) {
    return certificates.approve(
        ctx, name, body != null ? body.reason() : null, body != null ? body.message() : null);
  }

  /**
   * Deny: appends {@code {type: Denied, status: True, reason, message,
   * lastUpdateTime}} to {@code status.conditions} via the {@code approval}
   * subresource.
   */
  @Operation(
      summary = "Deny a certificate signing request",
      description =
          "Appends a Denied condition to the CSR's status.conditions"
              + " via the approval subresource — the kubectl certificate"
              + " deny equivalent. The optional body carries {reason,"
              + " message} recorded on the condition.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "CSR denied — action result"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection; also mirrored upstream RBAC denials"),
    @ApiResponse(responseCode = "404", description = "Unknown CSR or no managed connection — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "409", description = "CSR already approved or denied — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Upstream cluster error (non-4xx) — {\"error\": \"…\"}")
  })
  @PostMapping("/deny")
  ActionResult deny(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "CertificateSigningRequest name") @PathVariable String name,
      @RequestBody(required = false) DecisionRequest body) {
    return certificates.deny(
        ctx, name, body != null ? body.reason() : null, body != null ? body.message() : null);
  }

  public record DecisionRequest(String reason, String message) {}

  @ExceptionHandler({CsrNotFoundException.class, UnknownConnectionException.class})
  ResponseEntity<Map<String, String>> notFound(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(AlreadyDecidedException.class)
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
