package io.github.fifty280.cluster.pilot.api;

import java.util.Map;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Service;

/**
 * Phase-2 capabilities resolution (shared seam for REQ-101.4 / REQ-106.5).
 *
 * <p>Availability is derived from the active Spring profile only — no
 * {@code ObjectProvider} lookups on beans that do not exist yet. Port
 * forwarding is local-mode-only per ConOps §4, so it is reported available
 * exactly when the {@code hosted} profile is not active.
 */
@Service
public class CapabilitiesService {

  private final Environment environment;

  public CapabilitiesService(Environment environment) {
    this.environment = environment;
  }

  /** Server mode plus the profile-derived feature map. */
  public Capabilities capabilities() {
    boolean hosted = environment.acceptsProfiles(Profiles.of("hosted"));
    return new Capabilities(
        hosted ? "hosted" : "local", Map.of("portForwarding", !hosted));
  }

  /** {@code GET /api/capabilities} response body. */
  public record Capabilities(String mode, Map<String, Boolean> features) {}
}
