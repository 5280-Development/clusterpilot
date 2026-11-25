package io.github.fifty280.cluster.pilot.cp;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import io.github.fifty280.cluster.pilot.exec.ExecService;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.ExecWatch;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * REQ-902 — the {@code kubectl cp} file-transfer operations against a pod
 * container, carried on one-shot {@code pods/exec} calls running remote
 * {@code tar}:
 *
 * <ul>
 *   <li><b>download</b> execs {@code tar cf - -C <parent> <base>} — no
 *       shell, the command array reaches the API server verbatim, so the
 *       path can never be interpreted as shell syntax — and streams remote
 *       stdout (the archive) to the caller.
 *   <li><b>upload</b> validates the request body's tar header, execs
 *       {@code tar xf - -C <path>} and pipes the body onto remote stdin,
 *       then waits for the extract's exit status.
 * </ul>
 *
 * <p>The exec transport is reused from {@link ExecService} ({@link
 * ExecService#openNonInteractiveExec}) — no TTY, so stdout stays clean
 * binary and stderr on {@link ExecWatch#getError()} carries tar's
 * diagnostics for the failure path. The mock API server cannot serve exec
 * streams, so tests interpose the {@link CpExecOpener} seam (the {@code
 * PortForwardOpener} precedent).
 *
 * <p><b>Failure mapping.</b> Unknown context → {@link
 * UnknownConnectionException} (404); unknown pod → {@link
 * PodNotFoundException} (404, resolved by a real GET — the exec itself is
 * only attempted for a pod that exists); exec open/stream/extract
 * failures → {@link CpExecException} (502); a blank path or a body that
 * is not a tar archive → {@link IllegalArgumentException} (400). Mutation
 * policy is not here: PUT is gated by {@code MutationPolicyInterceptor}
 * under {@code /api/clusters/**} before the controller runs.
 *
 * <p><b>Streaming contract.</b> {@link #openDownload} returns a live
 * {@link CpDownload}; {@link #streamDownload} pumps the archive to the
 * caller's stream and verifies the remote tar's exit status. When tar
 * fails before producing output (its normal failure shape — diagnostics
 * on stderr, nothing on stdout) nothing has been written, so the
 * controller's exception mapping still answers a clean 502; a tar that
 * dies mid-archive has already committed the response and surfaces as a
 * truncated stream, like kubectl's own copy.
 *
 * <p><b>Hosted mode (REQ-914).</b> The service is unprofiled — there are
 * no local-mode assumptions to lift. The owner comes from {@link
 * ConnectionOwnerResolver} (the authenticated principal under hosted,
 * {@link ConnectionOwnerResolver#LOCAL} otherwise) and the session from
 * the caller's {@code (owner, context)} scope, so a hosted caller can
 * only ever transfer against their own connected session — the same
 * scoping {@link io.github.fifty280.cluster.pilot.exec.ExecService} already relies on for
 * hosted exec. The hosted context-authorization interceptor on
 * {@code /api/clusters/**} scopes the context before this code runs.
 */
@Service
public class CpService {

  private static final Logger log = LoggerFactory.getLogger(CpService.class);

  /** A ustar/v7 tar header block — the upload body's sanity check unit. */
  static final int TAR_BLOCK = 512;

  /** Offset+width of the header checksum field inside a tar block. */
  private static final int CHECKSUM_OFFSET = 148;
  private static final int CHECKSUM_WIDTH = 8;

  /** Post-EOF bound on the remote tar's exit report (download + upload). */
  static final Duration EXIT_WAIT = Duration.ofSeconds(30);

  private final ClusterConnectionManager connections;
  private final ConnectionOwnerResolver owners;
  private final CpExecOpener opener;

  /** Spring ctor — the exec transport is {@link ExecService}'s non-interactive open. */
  @Autowired
  public CpService(
      ClusterConnectionManager connections,
      ConnectionOwnerResolver owners,
      ExecService execTransport) {
    this(connections, owners, execTransport::openNonInteractiveExec);
  }

  /** Test ctor — injects the exec-open seam. */
  public CpService(
      ClusterConnectionManager connections, ConnectionOwnerResolver owners, CpExecOpener opener) {
    this.connections = connections;
    this.owners = owners;
    this.opener = opener;
  }

  /** The named pod (or its context) does not exist — 404. */
  public static class PodNotFoundException extends RuntimeException {
    public PodNotFoundException(String namespace, String name) {
      super("pod not found: " + namespace + "/" + name);
    }
  }

  /** The remote tar or the exec transport itself failed — 502. */
  public static class CpExecException extends RuntimeException {
    public CpExecException(String message) {
      super(message);
    }

    public CpExecException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * A live download: the exec's stdout carries the archive; closing the
   * watch kills the remote tar.
   */
  public record CpDownload(ExecWatch watch, InputStream stream) {}

  // ---- download -------------------------------------------------------------

  /**
   * Opens the {@code tar cf -} exec for {@code path} on the pod.
   *
   * @return the live transfer — pump it via {@link #streamDownload}
   * @throws UnknownConnectionException no managed connection for the context (404)
   * @throws PodNotFoundException the pod does not exist (404)
   * @throws CpExecException the exec could not be opened (502)
   * @throws IllegalArgumentException the path is blank (400)
   */
  public CpDownload openDownload(
      String context, String namespace, String pod, String path, String container) {
    String[] dirAndBase = splitPath(requirePath(path));
    KubernetesClient client = clientFor(context, namespace, pod);
    ExecWatch watch;
    try {
      watch =
          opener.open(
              client,
              namespace,
              pod,
              normalizeContainer(container),
              new String[] {"tar", "cf", "-", "-C", dirAndBase[0], dirAndBase[1]});
    } catch (RuntimeException e) {
      throw new CpExecException(
          "exec open failed for " + namespace + "/" + pod + ": " + e.getMessage(), e);
    }
    return new CpDownload(watch, watch.getOutput());
  }

  /**
   * Pumps the download's archive to {@code out}, verifies the remote
   * tar's exit status, and closes the exec (killing the remote process).
   * A non-zero exit is raised as {@link CpExecException} carrying tar's
   * stderr — before any bytes are written this still maps to a clean 502.
   */
  public void streamDownload(CpDownload download, OutputStream out) throws IOException {
    ExecWatch watch = download.watch();
    try (watch) {
      download.stream().transferTo(out);
      Integer exit = awaitExit(watch, EXIT_WAIT);
      if (exit == null || exit != 0) {
        throw new CpExecException(
            "remote tar failed for download"
                + (exit == null ? " (no exit status)" : " (exit " + exit + ")")
                + stderrSuffix(watch));
      }
      // Flush AFTER the exit check — a flush commits the response, and the
      // 502 mapping only works while nothing has been committed.
      out.flush();
    }
  }

  // ---- upload ---------------------------------------------------------------

  /**
   * Pipes the request body — a tar archive — onto remote stdin of
   * {@code tar xf - -C <path>} and waits for the extract's exit status.
   *
   * @throws UnknownConnectionException no managed connection for the context (404)
   * @throws PodNotFoundException the pod does not exist (404)
   * @throws IllegalArgumentException the path is blank or the body is not a
   *     tar archive (400)
   * @throws CpExecException the exec failed or the remote extract exited
   *     non-zero (502)
   * @throws IOException the body or the exec stdin could not be read/written (502)
   */
  public void upload(
      String context,
      String namespace,
      String pod,
      String path,
      String container,
      InputStream body)
      throws IOException {
    String target = requirePath(path);
    KubernetesClient client = clientFor(context, namespace, pod);
    BufferedInputStream tar = new BufferedInputStream(body, TAR_BLOCK);
    requireTarPrefix(tar);
    ExecWatch watch;
    try {
      watch =
          opener.open(
              client,
              namespace,
              pod,
              normalizeContainer(container),
              new String[] {"tar", "xf", "-", "-C", target});
    } catch (RuntimeException e) {
      throw new CpExecException(
          "exec open failed for " + namespace + "/" + pod + ": " + e.getMessage(), e);
    }
    try (watch) {
      OutputStream stdin = watch.getInput();
      try {
        tar.transferTo(stdin);
        stdin.flush();
      } finally {
        // stdin close is the remote tar's EOF — required for it to finish
        // and report its exit status — and it must happen even when the
        // copy dies partway.
        closeQuietly(stdin);
      }
      Integer exit = awaitExit(watch, EXIT_WAIT);
      String stderr = stderrSuffix(watch);
      if (exit == null || exit != 0) {
        throw new CpExecException(
            "remote tar failed for upload"
                + (exit == null ? " (no exit status)" : " (exit " + exit + ")")
                + stderr);
      }
      log.debug("uploaded tar to {}:{} on {}", pod, target, context);
    }
  }

  // ---- internals --------------------------------------------------------------

  /** The connected session's client; the pod must resolve (404s). */
  private KubernetesClient clientFor(String context, String namespace, String pod) {
    ClusterSession session =
        connections
            .session(owners.current(), context)
            .orElseThrow(() -> new UnknownConnectionException(context));
    KubernetesClient client = session.client();
    if (client.pods().inNamespace(namespace).withName(pod).get() == null) {
      throw new PodNotFoundException(namespace, pod);
    }
    return client;
  }

  /** An absent or blank {@code container} param means the pod default — {@code null}. */
  private static String normalizeContainer(String container) {
    return container == null || container.isBlank() ? null : container;
  }

  private static String requirePath(String path) {
    if (path == null || path.isBlank()) {
      throw new IllegalArgumentException("query parameter 'path' is required");
    }
    return path;
  }

  /**
   * Splits the requested path into the {@code -C} directory and the
   * archive member name for {@code tar cf - -C <dir> <base>}: trailing
   * slashes are stripped, {@code /var/log} → {@code ("/var", "log")},
   * {@code /} → {@code ("/", ".")}, and a relative {@code foo} →
   * {@code (".", "foo")}.
   */
  static String[] splitPath(String path) {
    String normalized = path;
    while (normalized.length() > 1 && normalized.endsWith("/")) {
      normalized = normalized.substring(0, normalized.length() - 1);
    }
    int slash = normalized.lastIndexOf('/');
    String dir;
    String base;
    if (slash < 0) {
      dir = ".";
      base = normalized;
    } else {
      dir = slash == 0 ? "/" : normalized.substring(0, slash);
      base = normalized.substring(slash + 1);
    }
    if (base.isEmpty() || base.equals("/")) {
      dir = "/";
      base = ".";
    }
    return new String[] {dir, base};
  }

  /**
   * Verifies the request body opens with a plausible tar header — a
   * 512-byte block whose stored checksum matches its contents (the check
   * every tar implementation performs; covers ustar, GNU and v7 headers
   * without needing commons-compress). Rejects empty bodies and
   * leading all-zero blocks (an archive with no members).
   */
  private static void requireTarPrefix(BufferedInputStream tar) throws IOException {
    tar.mark(TAR_BLOCK);
    byte[] block = tar.readNBytes(TAR_BLOCK);
    tar.reset();
    if (block.length < TAR_BLOCK) {
      throw new IllegalArgumentException(
          "request body is too small to be a tar archive (" + block.length + " bytes)");
    }
    if (!hasValidChecksum(block)) {
      throw new IllegalArgumentException("request body is not a tar archive");
    }
  }

  /**
   * The tar header checksum: the sum of the block's unsigned bytes with
   * the checksum field itself counted as spaces must equal the octal
   * value stored in that field.
   */
  static boolean hasValidChecksum(byte[] block) {
    long stored = octalChecksum(block);
    if (stored < 0) {
      return false;
    }
    long computed = 0;
    boolean nonzero = false;
    for (int i = 0; i < block.length; i++) {
      byte b = block[i];
      if (i >= CHECKSUM_OFFSET && i < CHECKSUM_OFFSET + CHECKSUM_WIDTH) {
        b = ' ';
      }
      computed += b & 0xff;
      nonzero |= b != 0;
    }
    return nonzero && computed == stored;
  }

  /** Parses the octal checksum field; {@code -1} when it holds no digits. */
  private static long octalChecksum(byte[] block) {
    long value = 0;
    boolean seen = false;
    for (int i = CHECKSUM_OFFSET; i < CHECKSUM_OFFSET + CHECKSUM_WIDTH; i++) {
      int c = block[i] & 0xff;
      if (c == 0 || c == ' ') {
        if (seen) {
          break; // digits are followed by NUL/space padding
        }
        continue; // leading padding
      }
      if (c < '0' || c > '7') {
        return -1;
      }
      value = value * 8 + (c - '0');
      seen = true;
    }
    return seen ? value : -1;
  }

  /**
   * The remote tar's exit status, bounded by {@code wait}: {@code null}
   * when no status arrives in time, {@code -1} when the exec transport
   * died without reporting one.
   */
  private static Integer awaitExit(ExecWatch watch, Duration wait) {
    CompletableFuture<Integer> future;
    try {
      future = watch.exitCode();
    } catch (RuntimeException e) {
      log.debug("exec exit-code channel unavailable", e);
      return -1;
    }
    if (future == null) {
      return -1;
    }
    try {
      return future.get(wait.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      return null;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    } catch (ExecutionException e) {
      log.debug("exec exit report failed", e);
      return -1;
    }
  }

  /** Whatever stderr the remote tar already produced — diagnostics only, never blocking. */
  private static String stderrSuffix(ExecWatch watch) {
    try {
      InputStream err = watch.getError();
      if (err == null) {
        return "";
      }
      int available = err.available();
      if (available <= 0) {
        return "";
      }
      byte[] buf = err.readNBytes(Math.min(available, 4096));
      String text = new String(buf, StandardCharsets.UTF_8).trim();
      return text.isEmpty() ? "" : ": " + text;
    } catch (IOException | RuntimeException e) {
      return "";
    }
  }

  private static void closeQuietly(OutputStream stream) {
    if (stream == null) {
      return;
    }
    try {
      stream.close();
    } catch (IOException | RuntimeException e) {
      log.debug("exec stdin close failed", e);
    }
  }
}
