package io.github.fifty280.cluster.pilot.exec;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.exec.dto.ExecFrame;
import io.github.fifty280.cluster.pilot.watch.SubscriptionAuthorizer;
import io.github.fifty280.cluster.pilot.watch.WatchHub;
import io.github.fifty280.cluster.pilot.watch.WsFrames;
import io.github.fifty280.cluster.pilot.watch.WsFrames.ClientMessage;
import io.github.fifty280.cluster.pilot.watch.WsFrames.Subscription;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.ContainerResource;
import io.fabric8.kubernetes.client.dsl.ExecWatch;
import io.fabric8.kubernetes.client.dsl.PodResource;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;

/**
 * REQ-102.1 — producer of the {@code exec} WS channel: one interactive
 * {@code pods/exec} per {@code (owner, Subscription)}.
 *
 * <p><b>Lifecycle (same {@code SubscriptionLifecycle} seam as {@code
 * LogService}).</b> {@code onFirstSubscriber} opens the exec for the key;
 * {@code onLastUnsubscriber} closes the {@link ExecWatch}. An exec
 * subscription names its pod in {@code params.pod} — the hub normalizes it
 * into {@code kind}, so identical subscriptions dedupe to one exec while
 * differing params (e.g. another {@code container}) get their own session.
 * Two owners on the same pod get independent execs (the {@code LogKey}
 * precedent).
 *
 * <p><b>Streaming.</b> The exec is opened with TTY and the fabric8 {@code
 * redirecting*} stream mode — remote stdout/stderr arrive on {@link
 * ExecWatch#getOutput()}/{@link ExecWatch#getError()} (never the {@code
 * writing*} sinks: fabric8's {@code checkForPiped} rejects {@link
 * PipedInputStream}/{@link PipedOutputStream} unconditionally, and it is
 * the only mode that yields a writable {@link ExecWatch#getInput()} for
 * stdin). A pump thread per stream batches bytes into base64 {@link
 * ExecFrame}s delivered owner-scoped via {@link
 * WatchHub#sendToSubscribers(String, io.github.fifty280.cluster.pilot.watch.WsFrames.Frame,
 * String)} (interactive volume is far below logs — no mailbox needed). The
 * {@link ExecWatch#exitCode()} future produces the {@code exit} frame.
 *
 * <p><b>Inbound ({@link ClientMessageHandler}).</b> {@code exec-input}
 * carries base64 {@code params.data} written to the exec's stdin;
 * {@code exec-resize} carries {@code params.cols}/{@code params.rows}
 * applied via {@link ExecWatch#resize}. Every claimed message is correlated
 * against the hub's per-session subscription registry (the self-validation
 * contract): only a session actually subscribed to that exec's {@code
 * (context, namespace, pod)} may steer it, and only within its owner's
 * session. Writes on a dead or not-yet-open stream are dropped, never
 * thrown.
 *
 * <p><b>Threading.</b> Session bookkeeping never does remote I/O inside the
 * hub's subscription lock: {@code start} runs on the single {@code starter}
 * thread, the unbounded remote open and the pumps on the cached {@code
 * readers} pool (LogService's precedent — a wedged open must not stall
 * later subscriptions).
 */
@Component
public class ExecService implements WatchHub.ClientMessageHandler, DisposableBean {

  private static final Logger log = LoggerFactory.getLogger(ExecService.class);

  /** Pump read batch — one {@link ExecFrame} per chunk. */
  private static final int READ_BUFFER = 4096;

  /** Shell used when the subscription does not name a command. */
  static final String[] DEFAULT_COMMAND = {"sh", "-i"};

  /** A parsed exec subscription. */
  private record ExecRequest(String pod, String container, String[] command) {}

  /**
   * Session key: owning principal plus the subscription — two owners on the
   * same pod get independent execs; identical subscriptions share one.
   */
  record ExecKey(String owner, Subscription subscription) {}

  /** Everything attached to one exec subscription key. */
  final class ExecSession {
    final ExecKey key;
    final AtomicBoolean closed = new AtomicBoolean();
    volatile ExecWatch watch;
    volatile OutputStream stdin;
    /**
     * Every {@link InputStream} a pump was started on. fabric8 7.9.0's
     * {@code ExecWebSocketListener} never EOFs or closes its {@code
     * ExecWatchInputStream}s — {@code watch.close()} sends only the
     * websocket close — so the session owns their teardown: {@link
     * #close()} closes each directly, waking a parked {@code read()} with
     * {@code IOException("closed")} (the same shape as the deleted
     * explicit {@code stdoutSource}/{@code stderrSource} closes, and the
     * same own-the-handles pattern as {@code LogService.PodStream}).
     */
    final List<InputStream> streams = new CopyOnWriteArrayList<>();
    /**
     * CAS guard on this session's {@link #openExecs} count — set once the
     * count is taken; the decrement (in {@link #close()} or in {@code
     * open()}'s closed-path, whichever first observes it) is exactly-once.
     */
    final AtomicBoolean accounted = new AtomicBoolean();

    ExecSession(ExecKey key) {
      this.key = key;
    }

    void close() {
      if (!closed.compareAndSet(false, true)) {
        return;
      }
      ExecWatch w = watch;
      if (w != null) {
        try {
          w.close(); // kills the remote process (websocket close frame)
        } catch (RuntimeException e) {
          log.debug("exec watch close failed for {}", key.subscription(), e);
        }
      }
      // Reap the pump streams directly — watch.close() cannot (7.9.0's
      // listener never touches them), and a read() parked on one must not
      // outlive the session.
      streams.forEach(ExecService::closeQuietly);
      releaseOpenCount();
    }

    /**
     * Exactly-once release of this session's {@link #openExecs} count —
     * shared by {@link #close()} and {@code open()}'s closed-path so the
     * release-vs-post-open race cannot drop or double the decrement.
     */
    private void releaseOpenCount() {
      if (accounted.compareAndSet(true, false)) {
        openExecs.decrementAndGet();
      }
    }
  }

  private final ClusterConnectionManager connections;
  private final WatchHub hub;
  private final SubscriptionAuthorizer authorizer;
  private final Map<ExecKey, ExecSession> sessions = new ConcurrentHashMap<>();
  private final AtomicInteger openExecs = new AtomicInteger();
  private final AtomicLong execsOpened = new AtomicLong();

  private final ExecutorService starter;
  private final ExecutorService readers;

  public ExecService(
      ClusterConnectionManager connections,
      WatchHub hub,
      SubscriptionAuthorizer authorizer) {
    this.connections = connections;
    this.hub = hub;
    this.authorizer = authorizer;
    ThreadFactory daemons =
        new ThreadFactory() {
          private final AtomicInteger n = new AtomicInteger();

          @Override
          public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "clusterpilot-exec-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
          }
        };
    this.starter = Executors.newSingleThreadExecutor(daemons);
    this.readers = Executors.newCachedThreadPool(daemons);
    hub.addSubscriptionLifecycle(
        new WatchHub.SubscriptionLifecycle() {
          @Override
          public void onFirstSubscriber(String owner, Subscription subscription) {
            retain(owner, subscription);
          }

          @Override
          public void onLastUnsubscriber(String owner, Subscription subscription) {
            release(owner, subscription);
          }
        });
  }

  // ---- subscription demand -------------------------------------------------

  void retain(String owner, Subscription subscription) {
    if (!WsFrames.CHANNEL_EXEC.equals(subscription.channel())) {
      return;
    }
    ExecKey key = new ExecKey(owner, subscription);
    ExecSession session;
    try {
      session = newSession(key);
    } catch (IOException e) {
      // The subscription is already acked — surface the failure rather
      // than leaving the client with an exec that can never start.
      log.warn("could not create exec pipes for {}", subscription, e);
      emit(key, ExecFrame.notice("exec-failed"));
      return;
    }
    if (sessions.putIfAbsent(key, session) != null) {
      return; // identical key already producing — the hub dedupes too
    }
    // Resolution + the remote open do I/O — never inside the hub's
    // subscription lock, so they run off the subscribing thread.
    starter.execute(() -> start(session));
  }

  /** Session-construction seam — tests interpose a construction failure. */
  ExecSession newSession(ExecKey key) throws IOException {
    return new ExecSession(key);
  }

  void release(String owner, Subscription subscription) {
    ExecSession session = sessions.remove(new ExecKey(owner, subscription));
    if (session != null) {
      session.close();
    }
  }

  // ---- exec startup ----------------------------------------------------------

  private void start(ExecSession session) {
    Subscription sub = session.key.subscription();
    try {
      ExecRequest request = parse(sub);
      ClusterSession cluster =
          connections.session(session.key.owner(), sub.context()).orElse(null);
      if (cluster == null) {
        emit(session.key, ExecFrame.notice("exec-failed"));
        return;
      }
      if (sub.namespace() == null || sub.namespace().isBlank()) {
        emit(session.key, ExecFrame.notice("invalid-request"));
        return;
      }
      if (session.closed.get()) {
        return;
      }
      // The remote open is unbounded — a wedged upgrade must not park the
      // single starter thread (LogService's stream-open precedent), so each
      // open gets a readers-pool thread that transitions into the pumps.
      readers.execute(() -> open(session, cluster.client(), request));
    } catch (IllegalArgumentException e) {
      log.debug("invalid exec subscription {}: {}", sub, e.getMessage());
      emit(session.key, ExecFrame.notice("invalid-request"));
    } catch (RuntimeException e) {
      log.warn("exec startup failed for {}", sub, e);
      emit(session.key, ExecFrame.notice("exec-failed"));
    }
  }

  private void open(ExecSession session, KubernetesClient client, ExecRequest request) {
    Subscription sub = session.key.subscription();
    try {
      ExecWatch watch =
          openExec(
              client,
              sub.namespace(),
              request.pod(),
              request.container(),
              request.command());
      session.watch = watch;
      // Count before the closed-check, flag after the increment: whichever
      // side (close() or the closed-path below) first CASes accounted
      // true→false performs the decrement, so the release-vs-post-open
      // race is compensated exactly once. The flag is published only after
      // the increment, so a decrement can never precede its count.
      openExecs.incrementAndGet();
      session.accounted.set(true);
      if (session.closed.get()) {
        // release() ran while openExec blocked or is landing now — this
        // thread disposes of the just-opened exec itself and settles the
        // count if close() hasn't already.
        closeQuietly(watch);
        session.releaseOpenCount();
        return;
      }
      try {
        session.stdin = watch.getInput();
      } catch (RuntimeException e) {
        session.stdin = null;
        log.debug("exec input stream unavailable for {}", sub, e);
      }
      execsOpened.incrementAndGet();
      startPump(session, watch::getOutput, ExecFrame.STREAM_STDOUT);
      startPump(session, watch::getError, ExecFrame.STREAM_STDERR);
      watchExit(session, watch);
      log.debug(
          "exec opened for {}/{} on {}", sub.namespace(), request.pod(), sub.context());
    } catch (RuntimeException e) {
      log.debug("could not open exec for {}", sub, e);
      emit(session.key, ExecFrame.notice("exec-failed"));
    }
  }

  /**
   * The blocking remote open — a {@code pods/exec} upgrade that returns
   * when the API server answers. Isolated as a seam (like {@code
   * LogService.openWatch}) so tests can interpose a stub {@link ExecWatch}
   * — kubernetes-server-mock exec fidelity is not assumed.
   *
   * <p>All three streams use fabric8's {@code redirecting*} mode, never
   * {@code writing*} sinks: {@code PodOperationsImpl.checkForPiped}
   * (fabric8 7.9.0) rejects {@link PipedInputStream}/{@link
   * PipedOutputStream} unconditionally — with {@code writing*} every exec
   * died at the builder (the fixture proven defect). {@code
   * redirectingOutput()}/{@code redirectingError()} buffer remote bytes on
   * {@link ExecWatch#getOutput()}/{@link ExecWatch#getError()} for the
   * pumps, and {@code redirectingInput()} is the only mode under which
   * {@link ExecWatch#getInput()} returns a writable stdin stream.
   *
   * <p>{@code container} is the subscription's explicit container param —
   * {@code null} means "pod default", which must NOT call {@code
   * inContainer} (it changes the request line).
   */
  ExecWatch openExec(
      KubernetesClient client,
      String namespace,
      String pod,
      String container,
      String[] command) {
    PodResource podResource = client.pods().inNamespace(namespace).withName(pod);
    ContainerResource scoped =
        container != null ? podResource.inContainer(container) : podResource;
    return scoped
        .redirectingInput()
        .redirectingOutput()
        .redirectingError()
        .withTTY()
        .exec(command);
  }

  /**
   * REQ-902 — one-shot, non-interactive exec transport for REST callers
   * (the pod file-transfer endpoints). Same {@code redirecting*} stream
   * mode as the interactive channel — the only mode fabric8 7.9.0
   * supports ({@code writing*} sinks are rejected unconditionally by
   * {@code PodOperationsImpl.checkForPiped}) — minus the TTY: cp streams
   * binary tar bytes on stdout, and a TTY would fold stderr into that
   * stream and mangle the payload. {@code container} is the request's
   * explicit container — {@code null} means "pod default" and must NOT
   * call {@code inContainer} (it changes the request line), the same rule
   * as {@link #openExec}.
   *
   * <p>The caller owns the returned {@link ExecWatch}: remote stdout is
   * on {@link ExecWatch#getOutput()}, stderr on {@link
   * ExecWatch#getError()}, a writable stdin on {@link
   * ExecWatch#getInput()} (writable only under {@code redirectingInput}),
   * and the process exit on {@link ExecWatch#exitCode()}.
   */
  public ExecWatch openNonInteractiveExec(
      KubernetesClient client,
      String namespace,
      String pod,
      String container,
      String... command) {
    PodResource podResource = client.pods().inNamespace(namespace).withName(pod);
    ContainerResource scoped =
        container != null ? podResource.inContainer(container) : podResource;
    return scoped
        .redirectingInput()
        .redirectingOutput()
        .redirectingError()
        .exec(command);
  }

  private static void closeQuietly(AutoCloseable closeable) {
    try {
      closeable.close();
    } catch (Exception e) {
      log.debug("exec close failed", e);
    }
  }

  // ---- pumps + exit ------------------------------------------------------------

  /**
   * Pump one of the watch's remote streams into {@code exec} frames — a
   * {@code null} stream (watch impls without that channel) simply gets no
   * pump, and a throwing accessor is logged, never propagated.
   */
  private void startPump(
      ExecSession session, Supplier<InputStream> source, String stream) {
    InputStream in;
    try {
      in = source.get();
    } catch (RuntimeException e) {
      log.debug("exec {} stream unavailable for {}", stream, session.key.subscription(), e);
      return;
    }
    if (in == null) {
      return;
    }
    session.streams.add(in);
    if (session.closed.get()) {
      // close() landed between the stream acquire and this registration
      // (or iterated before the add) — dispose of the handle here; no pump
      // may start on a stream the session no longer owns.
      closeQuietly(in);
      return;
    }
    readers.execute(() -> pump(session, in, stream));
  }

  /** Read remote stream bytes, batch them into base64 {@code exec} frames. */
  private void pump(ExecSession session, InputStream source, String stream) {
    byte[] buf = new byte[READ_BUFFER];
    try {
      int n;
      while ((n = source.read(buf)) >= 0) {
        if (n == 0) {
          continue;
        }
        if (session.closed.get()) {
          return;
        }
        emit(session.key, ExecFrame.bytes(stream, buf, n));
      }
    } catch (IOException e) {
      if (!session.closed.get()) {
        log.debug("exec {} pump ended for {}", stream, session.key.subscription(), e);
      }
    }
  }

  /** The process-exit frame, once the watch reports its exit code. */
  private void watchExit(ExecSession session, ExecWatch watch) {
    CompletableFuture<Integer> exit;
    try {
      exit = watch.exitCode();
    } catch (RuntimeException e) {
      return; // watches without an exit-code channel simply never emit it
    }
    if (exit == null) {
      return;
    }
    exit.whenComplete(
        (code, failure) -> {
          if (session.closed.get()) {
            return;
          }
          emit(session.key, ExecFrame.exit(code == null ? -1 : code));
        });
  }

  // ---- inbound client messages -------------------------------------------------

  /**
   * {@code exec-input}/{@code exec-resize} — always claimed here; delivery
   * is gated by {@link #correlate}, which binds the message to an exec the
   * sending session actually subscribed (the self-validation contract on
   * {@link WatchHub.ClientMessageHandler}).
   */
  @Override
  public boolean handle(WebSocketSession wsSession, ClientMessage message) {
    return switch (message.type() == null ? "" : message.type()) {
      case WsFrames.MSG_EXEC_INPUT -> {
        onInput(wsSession, message);
        yield true;
      }
      case WsFrames.MSG_EXEC_RESIZE -> {
        onResize(wsSession, message);
        yield true;
      }
      default -> false;
    };
  }

  private void onInput(WebSocketSession ws, ClientMessage message) {
    ExecSession session = correlate(ws, message);
    if (session == null) {
      return;
    }
    Object data = message.params() == null ? null : message.params().get("data");
    if (!(data instanceof String b64) || b64.isEmpty()) {
      return;
    }
    byte[] bytes;
    try {
      bytes = Base64.getDecoder().decode(b64);
    } catch (IllegalArgumentException e) {
      log.debug("exec-input with undecodable data dropped for {}", session.key.subscription());
      return;
    }
    OutputStream stdin = session.stdin;
    if (stdin == null || session.closed.get()) {
      return; // dead or not-yet-open stream — drop, never throw
    }
    try {
      stdin.write(bytes);
      stdin.flush();
    } catch (IOException | RuntimeException e) {
      if (!session.closed.get()) {
        log.debug("exec stdin write failed for {}", session.key.subscription(), e);
      }
    }
  }

  private void onResize(WebSocketSession ws, ClientMessage message) {
    ExecSession session = correlate(ws, message);
    if (session == null) {
      return;
    }
    Map<String, Object> params = message.params();
    int cols = params == null ? -1 : intParam(params.get("cols"));
    int rows = params == null ? -1 : intParam(params.get("rows"));
    if (cols <= 0 || rows <= 0) {
      return;
    }
    ExecWatch watch = session.watch;
    if (watch == null || session.closed.get()) {
      return;
    }
    try {
      watch.resize(cols, rows);
    } catch (RuntimeException e) {
      if (!session.closed.get()) {
        log.debug("exec resize failed for {}", session.key.subscription(), e);
      }
    }
  }

  /**
   * Message → exec session. The message's {@code (context, namespace, pod)}
   * — pod in {@code kind} (falling back to {@code params.pod}) — must equal
   * an exec subscription the <i>sending session</i> holds, resolved through
   * the hub's per-session registry, and the exec must belong to the
   * session's owner principal. Anything else is dropped: no stdin byte or
   * resize can reach an exec outside the sender's own subscriptions.
   */
  private ExecSession correlate(WebSocketSession ws, ClientMessage message) {
    String owner = authorizer.principal(ws);
    if (owner == null) {
      return null;
    }
    String pod = podOf(message.kind(), message.params());
    Object container = message.params() == null ? null : message.params().get("container");
    ExecSession fallback = null;
    for (Subscription sub : hub.subscriptionsOf(ws)) {
      if (!WsFrames.CHANNEL_EXEC.equals(sub.channel())
          || !Objects.equals(sub.context(), message.context())
          || !Objects.equals(sub.namespace(), message.namespace())
          || !Objects.equals(sub.kind(), pod)) {
        continue;
      }
      ExecSession session = sessions.get(new ExecKey(owner, sub));
      if (session == null || session.closed.get()) {
        continue;
      }
      // A container param disambiguates multiple execs on the same pod —
      // and requires an exact match: an unmatched container drops the
      // message rather than steering input into the wrong container's
      // shell. Only a container-less message falls back to a same-pod exec.
      if (container != null) {
        if (Objects.equals(
            container, sub.params() == null ? null : sub.params().get("container"))) {
          return session;
        }
        continue;
      }
      if (fallback == null) {
        fallback = session;
      }
    }
    return fallback;
  }

  // ---- params ------------------------------------------------------------------

  private static ExecRequest parse(Subscription sub) {
    Map<String, Object> params = sub.params();
    String pod = podOf(sub.kind(), params);
    if (pod == null) {
      throw new IllegalArgumentException("params.pod is required");
    }
    String container = stringParam(params, "container");
    String[] command = DEFAULT_COMMAND;
    Object cmd = params == null ? null : params.get("command");
    if (cmd instanceof List<?> list) {
      command = list.stream().map(String::valueOf).toArray(String[]::new);
      if (command.length == 0) {
        throw new IllegalArgumentException("params.command must not be empty");
      }
    } else if (cmd instanceof String s && !s.isBlank()) {
      command = new String[] {"sh", "-c", s};
    } else if (cmd != null) {
      throw new IllegalArgumentException("params.command must be a list or a string");
    }
    return new ExecRequest(pod, container, command);
  }

  private static String podOf(String kind, Map<String, Object> params) {
    if (kind != null && !kind.isBlank()) {
      return kind;
    }
    Object pod = params == null ? null : params.get("pod");
    return pod instanceof String s && !s.isBlank() ? s : null;
  }

  private static String stringParam(Map<String, Object> params, String key) {
    Object value = params == null ? null : params.get(key);
    return value instanceof String s ? s : value != null ? String.valueOf(value) : null;
  }

  private static int intParam(Object value) {
    if (value instanceof Number n) {
      return n.intValue();
    }
    if (value instanceof String s) {
      try {
        return Integer.parseInt(s.trim());
      } catch (NumberFormatException e) {
        return -1;
      }
    }
    return -1;
  }

  // ---- plumbing ------------------------------------------------------------------

  private void emit(ExecKey key, ExecFrame frame) {
    Subscription sub = key.subscription();
    hub.sendToSubscribers(
        WsFrames.CHANNEL_EXEC,
        WsFrames.exec(sub.context(), sub.namespace(), podOf(sub.kind(), sub.params()), frame),
        key.owner());
  }

  /** Live exec sessions — asserted by tests after unsubscribe cleanup. */
  int sessionCount() {
    return sessions.size();
  }

  /** Execs with a counted open watch — asserted by tests for teardown. */
  int openExecCount() {
    return openExecs.get();
  }

  /** Cumulative execs opened — asserted by tests for same-key dedupe. */
  long execsOpenedTotal() {
    return execsOpened.get();
  }

  @Override
  public void destroy() {
    sessions.values().forEach(ExecSession::close);
    sessions.clear();
    starter.shutdownNow();
    readers.shutdownNow();
  }
}
