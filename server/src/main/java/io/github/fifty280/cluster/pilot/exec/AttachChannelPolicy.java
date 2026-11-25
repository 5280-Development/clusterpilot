package io.github.fifty280.cluster.pilot.exec;

import io.github.fifty280.cluster.pilot.action.ProtectedContextGuard;
import io.github.fifty280.cluster.pilot.action.ProtectedContextGuard.Verdict;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.watch.WatchHub;
import io.github.fifty280.cluster.pilot.watch.WsFrames;
import io.github.fifty280.cluster.pilot.watch.WsFrames.Subscription;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * REQ-903.1 — subscribe-time policy for the WS {@code attach} channel.
 * Attach rides the exec-channel rules (ConOps §4.2 — attaching reaches
 * into a running container and forwards stdin, so it is gated like the
 * mutation it is), and the WS subscribe path is not covered by {@code
 * MutationPolicyInterceptor} — this {@link
 * WatchHub.ChannelSubscriptionPolicy} is its counterpart, mirroring {@link
 * ExecChannelPolicy}:
 *
 * <ul>
 *   <li>the target connection is resolved as {@code (owner, context)} — the
 *       subscribing session's principal plus the subscription's context — so
 *       in hosted mode the policy verdict can only ever come from the
 *       caller's own connection, never another user's same-named one;
 *   <li>{@code READ_ONLY} → denied unconditionally;
 *   <li>{@code PROTECTED} → denied unless {@code params.grant} carries a live
 *       unlock grant issued by {@code POST /api/clusters/{ctx}/unlock};
 *   <li>no live connection for {@code (owner, context)} → denied.
 * </ul>
 *
 * <p>Because a {@link Subscription}'s {@code params} are part of the key, a
 * grant-less resubscribe is a fresh gate check — grants cannot ride a
 * previously registered subscription.
 */
@Component
public class AttachChannelPolicy implements WatchHub.ChannelSubscriptionPolicy {

  /** Subscription param carrying a client-held unlock grant on attach subscribes. */
  public static final String GRANT_PARAM = "grant";

  private final ClusterConnectionManager connections;
  private final ProtectedContextGuard guard;

  public AttachChannelPolicy(ClusterConnectionManager connections, ProtectedContextGuard guard) {
    this.connections = connections;
    this.guard = guard;
  }

  @Override
  public Optional<String> denial(String owner, Subscription subscription) {
    if (!WsFrames.CHANNEL_ATTACH.equals(subscription.channel())) {
      return Optional.empty();
    }
    Optional<ClusterSession> session =
        connections.session(owner, subscription.context());
    if (session.isEmpty()) {
      return Optional.of(
          "attach denied (no_connection): no connection for context '"
              + subscription.context() + "'");
    }
    Object grant =
        subscription.params() == null ? null : subscription.params().get(GRANT_PARAM);
    Verdict verdict =
        guard.verdict(session.get(), grant instanceof String token ? token : null);
    return verdict.allowed()
        ? Optional.empty()
        : Optional.of(wsDenialMessage(session.get(), verdict));
  }

  /**
   * WS-path denial text: the {@link Verdict#code()} is embedded verbatim so
   * a terminal UI can branch on it ({@code locked} → offer the unlock flow,
   * {@code read_only} → don't), and for {@code locked} the grant carrier
   * named is {@code params.grant} — the guard's own message names the
   * {@code X-Unlock-Grant} HTTP header, which a WS client cannot send.
   */
  private static String wsDenialMessage(ClusterSession session, Verdict verdict) {
    String detail =
        "locked".equals(verdict.code())
            ? "connection '%s' is protected and locked; obtain an unlock grant via "
                    .formatted(session.context())
                + "POST /api/clusters/" + session.context() + "/unlock"
                + " and present it as params." + GRANT_PARAM
                + " on the attach subscribe"
            : verdict.message();
    return "attach denied (" + verdict.code() + "): " + detail;
  }
}
