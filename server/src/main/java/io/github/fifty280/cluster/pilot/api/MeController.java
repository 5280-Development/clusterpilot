package io.github.fifty280.cluster.pilot.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-014.1 — {@code GET /api/me} exposes the authenticated principal so the
 * UI (and tests) can read who the current session/token belongs to. In local
 * mode there is no authentication, so it reports {@code authenticated: false}.
 */
@Tag(name = "Security", description = "Caller identity (hosted mode)")
@RestController
public class MeController {

  public record MeResponse(String name, boolean authenticated, List<String> authorities) {}

  @Operation(
      summary = "Caller identity",
      description =
          "The authenticated principal: name and authorities in hosted"
              + " mode; {authenticated: false} in local mode where there"
              + " is no login.")
  @ApiResponse(responseCode = "200", description = "Identity report")
  @GetMapping("/api/me")
  public MeResponse me(Authentication authentication) {
    if (authentication == null
        || !authentication.isAuthenticated()
        || authentication instanceof AnonymousAuthenticationToken) {
      return new MeResponse(null, false, List.of());
    }
    List<String> authorities =
        authentication.getAuthorities().stream()
            .map(GrantedAuthority::getAuthority)
            .sorted()
            .toList();
    return new MeResponse(authentication.getName(), true, authorities);
  }
}
