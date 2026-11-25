package io.github.fifty280.cluster.pilot.exec.dto;

import java.util.Arrays;
import java.util.Base64;

/**
 * REQ-102.1/REQ-102.2 — payload of an {@code exec} frame on the WS {@code
 * exec} channel: a chunk of terminal bytes, a TTY resize event, or a service
 * notice.
 *
 * @param stream which terminal stream the frame belongs to — {@code stdout}
 *     or {@code stderr} for remote output, {@code stdin} for input echo
 *     flows, {@code resize} for TTY dimension events, {@code exit} when the
 *     remote process terminates; {@code null} on service advisories
 * @param data base64-encoded bytes ({@code stdout}/{@code stderr} chunks;
 *     {@code null} otherwise)
 * @param cols terminal column count ({@code resize} frames only)
 * @param rows terminal row count ({@code resize} frames only)
 * @param notice non-null on advisory frames ({@code invalid-request},
 *     {@code exec-failed}) and on {@code exit} frames, where it carries the
 *     process exit code as {@code exit-code:<n>}
 */
public record ExecFrame(
    String stream, String data, Integer cols, Integer rows, String notice) {

  public static final String STREAM_STDIN = "stdin";
  public static final String STREAM_STDOUT = "stdout";
  public static final String STREAM_STDERR = "stderr";
  public static final String STREAM_RESIZE = "resize";
  public static final String STREAM_EXIT = "exit";

  /** A byte chunk on {@code stream} — {@code buf}'s first {@code len} bytes, base64. */
  public static ExecFrame bytes(String stream, byte[] buf, int len) {
    return new ExecFrame(
        stream,
        Base64.getEncoder().encodeToString(Arrays.copyOf(buf, len)),
        null,
        null,
        null);
  }

  /** An advisory frame (no stream, no bytes). */
  public static ExecFrame notice(String notice) {
    return new ExecFrame(null, null, null, null, notice);
  }

  /** The remote process exited — the code rides {@code notice} as {@code exit-code:<n>}. */
  public static ExecFrame exit(int code) {
    return new ExecFrame(STREAM_EXIT, null, null, null, "exit-code:" + code);
  }
}
