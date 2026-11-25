package io.github.fifty280.cluster.pilot.hosted.authz;

import io.github.fifty280.cluster.pilot.hosted.HostedPrincipal;
import io.github.fifty280.cluster.pilot.hosted.HostedWsAuthHandshakeInterceptor;
import io.github.fifty280.cluster.pilot.watch.SubscriptionAuthorizer;
import io.github.fifty280.cluster.pilot.watch.WsFrames;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;

/**
 * REQ-014.6 / REQ-003.3 — hosted-mode {@link SubscriptionAuthorizer},
 * replacing the allow-all default.
 *
 * <ul>
 *   <li>{@link #principal} resolves the {@code Authentication} the WS
 *       handshake stored in the session attributes — the same identity
 *       string {@code ClusterConnectionManager} keys connections by, so the
 *       hub's owner-scoped delivery and per-owner lifecycle hooks line up
 *       with the {@code (owner, context)} connection map.
 *   <li>{@link #authorizeSubscribe} denies sessions with no resolvable
 *       principal and subscriptions naming a context outside the session's
 *       merged visible set (personal vault + permitted shared clusters). It
 *       resolves <b>live</b> ({@link VisibleContextCache#refresh}) so a
 *       re-subscribe naming a just-revoked context is denied immediately.
 *   <li>{@link #authorizeDelivery} re-checks every context-named frame
 *       against the session's visible set via the TTL-bounded
 *       {@link VisibleContextCache}, so a subscription surviving a
 *       visibility change stops receiving frames within the TTL while the
 *       per-frame cost on the fan-out thread stays O(1).
 * </ul>
 */
@Component
@Profile("hosted")
@Primary
public class HostedSubscriptionAuthorizer implements SubscriptionAuthorizer {

  private final VisibleContextCache visibleContexts;

  public HostedSubscriptionAuthorizer(VisibleContextCache visibleContexts) {
    this.visibleContexts = visibleContexts;
  }

  @Override
  public String principal(WebSocketSession session) {
    Authentication authentication = authentication(session);
    return authentication != null ? authentication.getName() : null;
  }

  @Override
  public boolean authorizeSubscribe(
      WebSocketSession session, WsFrames.Subscription subscription) {
    Authentication authentication = authentication(session);
    if (authentication == null) {
      return false;
    }
    // Only context-naming subscriptions are scoped; a bare
    // connection-status subscribe names no cluster — owner-scoped
    // fan-out still confines what it can hear.
    return subscription.context() == null
        || visibleContexts
            .refresh(authentication.getName(), HostedPrincipal.groupClaims(authentication))
            .contains(subscription.context());
  }

  @Override
  public boolean authorizeDelivery(
      WebSocketSession session, WsFrames.Subscription subscription, WsFrames.Frame frame) {
    if (frame.context() == null) {
      return true;
    }
    Authentication authentication = authentication(session);
    return authentication != null
        && visibleContexts
            .namesFor(authentication.getName(), HostedPrincipal.groupClaims(authentication))
            .contains(frame.context());
  }

  private static Authentication authentication(WebSocketSession session) {
    Object attribute =
        session.getAttributes().get(HostedWsAuthHandshakeInterceptor.PRINCIPAL_ATTRIBUTE);
    if (attribute instanceof Authentication authentication && authentication.isAuthenticated()) {
      return authentication;
    }
    return null;
  }
}
