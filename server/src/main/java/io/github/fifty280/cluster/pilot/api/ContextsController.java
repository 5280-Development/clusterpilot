package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.cluster.ContextInfo;
import io.github.fifty280.cluster.pilot.cluster.CredentialSource;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Lists the kubeconfig contexts visible to the current caller. */
@Tag(
    name = "Clusters",
    description =
        "Kubeconfig contexts, connections, capabilities and per-cluster"
            + " health")
@RestController
@RequestMapping("/api/contexts")
public class ContextsController {

  private final CredentialSource credentialSource;

  public ContextsController(CredentialSource credentialSource) {
    this.credentialSource = credentialSource;
  }

  @Operation(
      summary = "List kubeconfig contexts",
      description =
          "Contexts the caller may connect: the local kubeconfig"
              + " (local mode) or the caller's vault entries plus shared"
              + " registry clusters (hosted mode).")
  @ApiResponse(responseCode = "200", description = "Context list")
  @GetMapping
  public List<ContextInfo> contexts() {
    return credentialSource.contexts();
  }
}
