package io.github.fifty280.cluster.pilot.hosted;

import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * REQ-014.6 — hosted-mode {@link ConnectionOwnerResolver}: connections are
 * owned by the authenticated principal name (the {@code sub} claim for both
 * OIDC sessions and bearer JWTs), so every request-thread call into
 * {@code ClusterConnectionManager} is scoped to the caller.
 *
 * <p>Falls back to {@link #LOCAL} when no principal is bound (defensive —
 * every hosted HTTP entry point is behind the security filter chain, and
 * off-thread consumers use the explicit-owner overloads). The fallback is
 * <b>loud</b>: silently landing a connection in the shared single-tenant
 * namespace would mask a future unauthenticated call path, so each
 * occurrence warns instead of passing unnoticed.
 */
@Component
@Profile("hosted")
public class HostedConnectionOwnerResolver implements ConnectionOwnerResolver {

  private static final Logger log =
      LoggerFactory.getLogger(HostedConnectionOwnerResolver.class);

  @Override
  public String current() {
    return HostedPrincipal.currentName()
        .orElseGet(
            () -> {
              log.warn(
                  "no authenticated principal on the calling thread — connection resolves"
                      + " to the shared LOCAL owner namespace (unexpected under the hosted"
                      + " profile; every hosted entry point should be authenticated)");
              return LOCAL;
            });
  }
}
