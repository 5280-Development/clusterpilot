package io.github.fifty280.cluster.pilot.action;

import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import org.springframework.stereotype.Component;

/**
 * REQ-011.1 — verdict per connection: does a mutation against this session's
 * cluster proceed?
 *
 * <ul>
 *   <li>{@code OPEN} → allowed unconditionally.
 *   <li>{@code READ_ONLY} → denied unconditionally; a read-only connection can
 *       never be unlocked, so even a presented grant is ignored.
 *   <li>{@code PROTECTED} → allowed only while a valid, unexpired unlock grant
 *       issued for <em>this connection</em> is presented (REQ-011.2).
 * </ul>
 *
 * <p>The guard reads protection from the {@link ClusterSession} (declared at
 * connect time), never from the request body — clients cannot upgrade their
 * own privileges by asking nicely.
 */
@Component
public class ProtectedContextGuard {

  /** Header carrying a client-held unlock grant on mutating requests. */
  public static final String GRANT_HEADER = "X-Unlock-Grant";

  private final UnlockGrantService grants;

  public ProtectedContextGuard(UnlockGrantService grants) {
    this.grants = grants;
  }

  /**
   * @param session live session for the request's target connection
   * @param presentedGrant value of {@link #GRANT_HEADER}, may be null
   */
  public Verdict verdict(ClusterSession session, String presentedGrant) {
    return switch (session.protection()) {
      case OPEN -> Verdict.allow();
      case READ_ONLY ->
          Verdict.deny(
              "read_only",
              "connection '%s' is read-only; mutations are never permitted"
                  .formatted(session.context()));
      case PROTECTED ->
          grants.isValid(session, presentedGrant)
              ? Verdict.allow()
              : Verdict.deny(
                  "locked",
                  "connection '%s' is protected and locked; obtain an unlock grant via "
                          .formatted(session.context())
                      + "POST /api/clusters/" + session.context() + "/unlock and pass it as "
                      + GRANT_HEADER);
    };
  }

  /** Outcome of the guard: permit, or deny with a machine-readable reason. */
  public record Verdict(boolean allowed, String code, String message) {

    static Verdict allow() {
      return new Verdict(true, null, null);
    }

    static Verdict deny(String code, String message) {
      return new Verdict(false, code, message);
    }
  }

  /**
   * Explicit policy error body (REQ-011.1) returned with HTTP 403 for denied
   * mutations and denied unlock requests. {@code code} is the machine-readable
   * reason ({@code read_only}, {@code locked}, {@code not_protected});
   * {@code error} names the rejected operation.
   */
  public record PolicyError(
      String error, String code, String context, String protection, String message) {}
}
