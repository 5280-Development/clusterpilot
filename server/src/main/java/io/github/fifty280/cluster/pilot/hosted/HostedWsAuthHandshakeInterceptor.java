package io.github.fifty280.cluster.pilot.hosted;

import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

/**
 * REQ-001.3 — denies WebSocket upgrades that carry no authenticated principal
 * and publishes the principal into the session attributes so downstream
 * per-user authorization (REQ-014.6) can scope subscriptions.
 *
 * <p>The bean is auto-registered on the {@code /ws} handshake by
 * {@code WebSocketConfig} — the handshake-interceptor extension point — with
 * no changes to that class. In practice the security filter chain already
 * answers unauthenticated {@code /ws} requests with 401; this interceptor is
 * the in-handler safety net and the seam where the principal is captured.
 */
@Component
@Profile("hosted")
public class HostedWsAuthHandshakeInterceptor implements HandshakeInterceptor {

  /**
   * Session-attribute key holding the {@link Authentication} of the user who
   * opened the socket.
   */
  public static final String PRINCIPAL_ATTRIBUTE = "clusterpilot.principal";

  @Override
  public boolean beforeHandshake(
      ServerHttpRequest request,
      ServerHttpResponse response,
      WebSocketHandler wsHandler,
      Map<String, Object> attributes) {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null
        || !authentication.isAuthenticated()
        || authentication instanceof AnonymousAuthenticationToken) {
      response.setStatusCode(HttpStatus.UNAUTHORIZED);
      return false;
    }
    attributes.put(PRINCIPAL_ATTRIBUTE, authentication);
    return true;
  }

  @Override
  public void afterHandshake(
      ServerHttpRequest request,
      ServerHttpResponse response,
      WebSocketHandler wsHandler,
      Exception exception) {}
}
