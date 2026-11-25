package io.github.fifty280.cluster.pilot.action;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.model.ClusterConnection.Status;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * REQ-011.2 — lifecycle owner for unlock grants on protected connections.
 *
 * <p>{@link #issue} mints a time-boxed, server-generated token for one live
 * session; {@link #isValid} accepts it until expiry or {@link #revoke}
 * (relock). A grant is bound to its connection two ways:
 *
 * <ul>
 *   <li>it is keyed by the issuing {@link ClusterSession} instance, so a token
 *       minted for one context validates nowhere else;
 *   <li>because the key is the session object itself, a disconnect/reconnect
 *       (new session instance) orphans the grant — it can never validate
 *       against the replacement connection.
 * </ul>
 *
 * <p>Issuing a second grant for the same session replaces the first (the old
 * token stops validating immediately). Expired grants are evicted lazily on
 * validation.
 */
@Component
public class UnlockGrantService {

  private final Duration ttl;
  private final Clock clock;
  private final SecureRandom random = new SecureRandom();
  private final Map<ClusterSession, Grant> grants = new ConcurrentHashMap<>();
  private final Runnable detachDisconnectHook;

  public UnlockGrantService(
      ClusterConnectionManager connections,
      @Value("${clusterpilot.policy.unlock-ttl:5m}") Duration ttl,
      Clock clock) {
    this.ttl = ttl;
    this.clock = clock;
    // An explicit disconnect closes the session BEFORE publishing
    // DISCONNECTED, while a transient lost-contact disconnect keeps it open
    // for auto-reconnect. Evicting closed-session keys on the event orphans
    // grants exactly at teardown (a replacement session can never validate
    // them anyway) and stops the map retaining dead sessions — and their
    // watches/listeners/closed clients — forever.
    this.detachDisconnectHook =
        connections.addConnectionListener(
            event -> {
              if (event.status() == Status.DISCONNECTED) {
                grants.keySet().removeIf(ClusterSession::isClosed);
              }
            });
  }

  /** Mints a fresh grant for {@code session}, replacing any outstanding one. */
  public UnlockGrant issue(ClusterSession session) {
    Grant grant = new Grant(newToken(), Instant.now(clock).plus(ttl));
    grants.put(session, grant);
    return new UnlockGrant(session.context(), grant.token(), grant.expiresAt());
  }

  /**
   * Whether {@code token} is a live grant for exactly this session — bound to
   * the connection, unexpired, and not revoked.
   */
  public boolean isValid(ClusterSession session, String token) {
    if (token == null || token.isBlank()) {
      return false;
    }
    Grant grant = grants.get(session);
    if (grant == null) {
      return false;
    }
    if (!Instant.now(clock).isBefore(grant.expiresAt())) {
      grants.remove(session, grant); // lazy eviction of the dead grant
      return false;
    }
    return MessageDigest.isEqual(
        grant.token().getBytes(StandardCharsets.UTF_8),
        token.getBytes(StandardCharsets.UTF_8));
  }

  /** Explicit relock: revoke whatever grant {@code session} holds. */
  public void revoke(ClusterSession session) {
    grants.remove(session);
  }

  /** Number of outstanding grants — test/diagnostic visibility into the map. */
  int outstandingGrants() {
    return grants.size();
  }

  /** Detaches the connection-event eviction hook on context shutdown. */
  @PreDestroy
  void shutdown() {
    detachDisconnectHook.run();
  }

  private String newToken() {
    byte[] bytes = new byte[32];
    random.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  /** Stored grant state: token + absolute expiry. */
  private record Grant(String token, Instant expiresAt) {}

  /**
   * Grant DTO returned to the unlock caller; the {@code grant} value is sent
   * back on mutating requests as {@value ProtectedContextGuard#GRANT_HEADER}.
   */
  public record UnlockGrant(String context, String grant, Instant expiresAt) {}
}
