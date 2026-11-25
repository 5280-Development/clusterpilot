package io.github.fifty280.cluster.pilot.watch;

import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import org.springframework.web.socket.WebSocketSession;

/**
 * Authorization seam consulted by {@link WatchHub} on every subscribe request
 * and again on every frame about to be delivered (REQ-003.3 scoping hooks —
 * the hosted-mode impl that resolves "which users may see which clusters"
 * lands with IMPL-hosted-authorization).
 *
 * <p>Implementations may read principals/attributes off the session (a
 * {@code HandshakeInterceptor} can stash an authenticated identity in the
 * handshake attributes; they are copied onto the session).
 */
public interface SubscriptionAuthorizer {

  /**
   * Gate a new subscription request from this session. {@code false} rejects
   * the subscribe with an {@code error} frame.
   */
  boolean authorizeSubscribe(
      WebSocketSession session, WsFrames.Subscription subscription);

  /**
   * Gate each frame about to be delivered to this session's matched
   * subscription. Called on the fan-out thread; must be fast. Default allows
   * — implementations that scope per frame (e.g. per-cluster visibility)
   * override it.
   */
  default boolean authorizeDelivery(
      WebSocketSession session, WsFrames.Subscription subscription, WsFrames.Frame frame) {
    return true;
  }

  /**
   * The owning principal this session acts as — the same identity string
   * {@code ClusterConnectionManager} keys connections by
   * ({@code (owner, context)}). The hub groups subscribers by it so
   * owner-scoped frames reach only that principal's sessions and lifecycle
   * hooks fire per owner. The default returns
   * {@link ConnectionOwnerResolver#LOCAL} — every session shares the one
   * single-tenant identity, preserving local-mode broadcast behavior.
   * Implementations that cannot resolve a principal should return
   * {@code null} (fail-closed: the session lands in no owner's bucket).
   */
  default String principal(WebSocketSession session) {
    return ConnectionOwnerResolver.LOCAL;
  }
}
