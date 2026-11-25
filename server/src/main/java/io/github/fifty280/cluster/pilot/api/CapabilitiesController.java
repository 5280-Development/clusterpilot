package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.api.CapabilitiesService.Capabilities;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Phase-2 capabilities endpoint: {@code GET /api/capabilities} describes the
 * server (mode + feature availability), not a connection — so it lives outside
 * {@code /api/clusters/**} and neither the mutation interceptor nor hosted
 * context scoping applies. Hosted auth still applies globally per {@code
 * HostedSecurityConfig}.
 */
@Tag(
    name = "Discovery",
    description = "Kind registry, namespaces and resource search")
@RestController
public class CapabilitiesController {

  private final CapabilitiesService capabilities;

  public CapabilitiesController(CapabilitiesService capabilities) {
    this.capabilities = capabilities;
  }

  @Operation(
      summary = "Server capabilities",
      description =
          "Server mode (local/hosted) and feature availability —"
              + " connection-independent, so it lives outside"
              + " /api/clusters/**.")
  @ApiResponse(responseCode = "200", description = "Capability map")
  @GetMapping("/api/capabilities")
  public Capabilities capabilities() {
    return capabilities.capabilities();
  }
}
