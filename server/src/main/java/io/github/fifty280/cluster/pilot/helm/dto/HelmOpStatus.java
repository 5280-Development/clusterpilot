package io.github.fifty280.cluster.pilot.helm.dto;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.List;
import java.util.Locale;

/**
 * REQ-106.4 — pollable snapshot of one helm lifecycle operation.
 *
 * @param id operation handle returned by the write endpoints
 * @param context kubeconfig context the operation targets
 * @param op lifecycle verb: {@code install}, {@code upgrade},
 *     {@code rollback}, or {@code uninstall}
 * @param state lifecycle state; {@code running} until a terminal state is
 *     reached
 * @param progress stdout lines emitted so far — a bounded ring of the most
 *     recent lines
 * @param stderr everything the subprocess wrote to stderr, verbatim (empty
 *     while running or when nothing was written)
 * @param exitCode subprocess exit code once finished; {@code null} while
 *     running ({@code -1} when the process never produced an exit status)
 * @param timedOut the operation timeout elapsed and the subprocess was killed
 * @param startedAt ISO-8601 submission timestamp
 */
public record HelmOpStatus(
    String id,
    String context,
    String op,
    State state,
    List<String> progress,
    String stderr,
    Integer exitCode,
    boolean timedOut,
    String startedAt) {

  /** Operation lifecycle — serialized lowercase to match the API contract. */
  public enum State {
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELLED;

    @JsonValue
    public String json() {
      return name().toLowerCase(Locale.ROOT);
    }
  }
}
