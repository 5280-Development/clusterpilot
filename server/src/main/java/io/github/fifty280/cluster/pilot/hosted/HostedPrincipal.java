package io.github.fifty280.cluster.pilot.hosted;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * REQ-014.4 — resolves the authenticated principal name that owns hosted-mode
 * data. Works for both hosted identity kinds: the OIDC session principal and
 * the bearer-JWT principal (name = {@code sub} claim in both cases).
 */
public final class HostedPrincipal {

  /** Claim names consulted for group/role memberships, in order. */
  private static final String[] GROUP_CLAIMS = {"groups", "roles"};

  private HostedPrincipal() {}

  /**
   * The current authenticated principal name, or empty when there is no
   * authenticated principal (unauthenticated call sites, background threads).
   */
  public static Optional<String> currentName() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null
        || !authentication.isAuthenticated()
        || authentication instanceof AnonymousAuthenticationToken) {
      return Optional.empty();
    }
    return Optional.ofNullable(authentication.getName());
  }

  /**
   * The current principal's group/role memberships — the union of the
   * {@code groups} and {@code roles} claims, read identically from JWT bearer
   * principals and OIDC session principals. Empty for unauthenticated callers
   * and for principals carrying neither claim.
   */
  public static Set<String> groupClaims() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null
        || !authentication.isAuthenticated()
        || authentication instanceof AnonymousAuthenticationToken) {
      return Set.of();
    }
    Map<String, Object> claims = claimsOf(authentication.getPrincipal());
    Set<String> groups = new LinkedHashSet<>();
    for (String claimName : GROUP_CLAIMS) {
      addClaimValues(groups, claims.get(claimName));
    }
    return groups;
  }

  /** Group/role memberships of an already-resolved {@link Authentication} —
   * the WS handshake stores the {@code Authentication} itself, so consumers
   * off the request thread (IMPL-hosted-authorization) can evaluate the same
   * claims without a {@link SecurityContextHolder}. */
  public static Set<String> groupClaims(Authentication authentication) {
    if (authentication == null) {
      return Set.of();
    }
    Map<String, Object> claims = claimsOf(authentication.getPrincipal());
    Set<String> groups = new LinkedHashSet<>();
    for (String claimName : GROUP_CLAIMS) {
      addClaimValues(groups, claims.get(claimName));
    }
    return groups;
  }

  private static Map<String, Object> claimsOf(Object principal) {
    if (principal instanceof Jwt jwt) {
      return jwt.getClaims();
    }
    if (principal instanceof OidcUser oidcUser) {
      return oidcUser.getClaims();
    }
    return Map.of();
  }

  /** Accepts both {@code ["a","b"]} arrays and a single {@code "a"} value —
   * issuers emit both shapes for group/role claims. */
  private static void addClaimValues(Set<String> out, Object value) {
    if (value instanceof Collection<?> collection) {
      for (Object item : collection) {
        if (item != null) {
          out.add(String.valueOf(item));
        }
      }
    } else if (value != null) {
      out.add(String.valueOf(value));
    }
  }
}
