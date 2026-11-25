package io.github.fifty280.cluster.pilot.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Liveness probe for the API — must return JSON, never the SPA index page. */
@Tag(name = "Health", description = "Liveness probe")
@RestController
public class HealthController {

  @Operation(
      summary = "Service liveness",
      description =
          "Reports the API is up. Always JSON — the SPA fallback never"
              + " serves this path.")
  @ApiResponse(
      responseCode = "200",
      description = "Service is up — body is {\"status\": \"UP\"}")
  @GetMapping("/api/health")
  public Map<String, String> health() {
    return Map.of("status", "UP");
  }
}
