package io.github.fifty280.cluster.pilot.log.dto;

/**
 * REQ-009.1/.3 — payload of a {@code log} frame on the WS {@code logs}
 * channel: one emitted log line with its source attribution, or a service
 * notice (only {@code notice} set — e.g. {@code stream-ended},
 * {@code dropped}, {@code no-ready-pods}).
 *
 * @param pod emitting pod ({@code null} only on subscription-level notices)
 * @param container emitting container (resolved server-side)
 * @param line the log line text, timestamp prefix stripped ({@code null} on
 *     notices)
 * @param timestamp the RFC-3339 timestamp the API server prefixed, kept as
 *     the raw string ({@code null} when the line had none)
 * @param level detected severity: {@code TRACE}, {@code DEBUG}, {@code
 *     INFO}, {@code WARN}, {@code ERROR}, {@code FATAL} or {@code UNKNOWN}
 * @param seq per-pod emission sequence, dense and increasing — lets clients
 *     assert/restore order per source pod
 * @param notice non-null on advisory frames ({@code stream-ended},
 *     {@code dropped}, {@code no-ready-pods}, {@code invalid-request},
 *     {@code stream-failed})
 */
public record LogFrame(
    String pod,
    String container,
    String line,
    String timestamp,
    String level,
    long seq,
    String notice) {

  /** A real log line. */
  public static LogFrame line(
      String pod, String container, String line, String timestamp, String level, long seq) {
    return new LogFrame(pod, container, line, timestamp, level, seq, null);
  }

  /** An advisory frame (no line). */
  public static LogFrame notice(String pod, String container, String notice) {
    return new LogFrame(pod, container, null, null, null, 0, notice);
  }
}
