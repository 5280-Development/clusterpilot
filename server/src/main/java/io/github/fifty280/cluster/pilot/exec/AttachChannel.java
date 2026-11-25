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
 * REQ-903.1 — producer of the WS {@code attach} channel: one {@code
 * pods/attach} per {@code (owner, Subscription)} — the {@code kubectl
 * attach} equivalent, streaming a pod container's <em>existing</em>
 * stdout/stderr (no new process, unlike {@code exec}).
 *
 * <p><b>Same seams as {@link ExecService}</b> (the proven template):
 * {@code onFirstSubscriber} opens the attach for the key;
 * {@code onLastUnsubscriber} closes the {@link ExecWatch}. An attach
 * subscription names its pod in {@code params.pod} — the hub normalizes it
 * into {@code kind}, so identical subscriptions dedupe to one attach while
 * differing params (e.g. another {@code container}) get their own. Two
 * owners on the same pod get independent attaches.
 *
 * <p><b>Streaming.</b> The attach is opened with the fabric8 {@code
 * redirecting*} stream mode (never {@code writing*} sinks — {@code
 * PodOperationsImpl.checkForPiped} rejects piped streams, and {@code
 * redirectingInput()} is the only mode yielding a writable {@link
 * ExecWatch#getInput()} stdin). Unlike exec it does <em>not</em> request a
 * TTY: {@code kubectl attach} keeps stdout and stderr as separate streams
 * when the container has no TTY, so both pumps stay meaningful. A pump
 * thread per stream batches bytes into base64 {@link ExecFrame}s delivered
 * owner-scoped via {@link WatchHub#sendToSubscribers(String,
 * io.github.fifty280.cluster.pilot.watch.WsFrames.Frame, String)} on the {@code attach}
 * channel. The {@link ExecWatch#exitCode()} future produces the {@code
 * exit} frame.
 *
 * <p><b>Inbound ({@link ClientMessageHandler}).</b> {@code attach-input}
 * carries base64 {@code params.data} written to the attached process's
 * stdin — the bidirectional half of {@code kubectl attach -i}. There is no
 * resize message: without a TTY there are no dimensions to change. Every
 * claimed message is correlated against the hub's per-session subscription
 * registry (the self-validation contract): only a session actually
 * subscribed to that attach's {@code (context, namespace, pod)} may steer
 * it. Writes on a dead or not-yet-open stream are dropped, never thrown.
 *
 * <p><b>Policy.</b> Subscribe-time authorization rides {@link
 * AttachChannelPolicy}, which applies the exec-channel mutation rules
 * (ConOps §4.2) the HTTP {@code MutationPolicyInterceptor} cannot reach on
 * the WS path.
 *
 * <p><b>Threading.</b> Same discipline as {@code ExecService}: session
 * bookkeeping never does remote I/O inside the hub's subscription lock —
 * {@code start} runs on the single {@code starter} thread, the unbounded
 * remote open and the pumps on the cached {@code readers} pool.
 */
@Component
public class AttachChannel implements WatchHub.ClientMessageHandler, DisposableBean {

  private static final Logger log = LoggerFactory.getLogger(AttachChannel.class);

  /** Pump read batch — one {@link ExecFrame} per chunk. */
  private static final int READ_BUFFER = 4096;

  /** A parsed attach subscription. */
  private record AttachRequest(String pod, String container) {}

  /**
   * Session key: owning principal plus the subscription — two owners on the
   * same pod get independent attaches; identical subscriptions share one.
   */
  record AttachKey(String owner, Subscription subscription) {}

  /** Everything attached to one attach subscription key. */
  final class AttachSession {
    final AttachKey key;
    final AtomicBoolean closed = new AtomicBoolean();
    volatile ExecWatch watch;
    volatile OutputStream stdin;
    /**
     * Every {@link InputStream} a pump was started on — owned by the
     * session because fabric8 7.9.0's {@code ExecWebSocketListener} never
     * EOFs or closes its {@code ExecWatchInputStream}s on watch close (the
     * {@code ExecService} teardown finding).
     */
    final List<InputStream> streams = new CopyOnWriteArrayList<>();
    /** CAS guard making this session's {@link #openAttaches} decrement exactly-once. */
    final AtomicBoolean accounted = new AtomicBoolean();

    AttachSession(AttachKey key) {
      this.key = key;
    }

    void close() {
      if (!closed.compareAndSet(false, true)) {
        return;
      }
      ExecWatch w = watch;
      if (w != null) {
        try {
          w.close(); // detaches — kills the remote stream (websocket close)
        } catch (RuntimeException e) {
          log.debug("attach watch close failed for {}", key.subscription(), e);
        }
      }
      // Reap the pump streams directly — watch.close() cannot (7.9.0's
      // listener never touches them), and a read() parked on one must not
      // outlive the session.
      streams.forEach(AttachChannel::closeQuietly);
      releaseOpenCount();
    }

    /** Exactly-once release of this session's {@link #openAttaches} count. */
    private void releaseOpenCount() {
      if (accounted.compareAndSet(true, false)) {
        openAttaches.decrementAndGet();
      }
    }
  }

  private final ClusterConnectionManager connections;
  private final WatchHub hub;
  private final SubscriptionAuthorizer authorizer;
  private final Map<AttachKey, AttachSession> sessions = new ConcurrentHashMap<>();
  private final AtomicInteger openAttaches = new AtomicInteger();
  private final AtomicLong attachesOpened = new AtomicLong();

  private final ExecutorService starter;
  private final ExecutorService readers;

  public AttachChannel(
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
            Thread t = new Thread(r, "clusterpilot-attach-" + n.incrementAndGet());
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
    if (!WsFrames.CHANNEL_ATTACH.equals(subscription.channel())) {
      return;
    }
    AttachKey key = new AttachKey(owner, subscription);
    AttachSession session;
    try {
      session = newSession(key);
    } catch (IOException e) {
      // The subscription is already acked — surface the failure rather
      // than leaving the client with an attach that can never start.
      log.warn("could not create attach session for {}", subscription, e);
      emit(key, ExecFrame.notice("attach-failed"));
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
  AttachSession newSession(AttachKey key) throws IOException {
    return new AttachSession(key);
  }

  void release(String owner, Subscription subscription) {
    AttachSession session = sessions.remove(new AttachKey(owner, subscription));
    if (session != null) {
      session.close();
    }
  }

  // ---- attach startup --------------------------------------------------------

  private void start(AttachSession session) {
    Subscription sub = session.key.subscription();
    try {
      AttachRequest request = parse(sub);
      ClusterSession cluster =
          connections.session(session.key.owner(), sub.context()).orElse(null);
      if (cluster == null) {
        emit(session.key, ExecFrame.notice("attach-failed"));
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
      // single starter thread, so each open gets a readers-pool thread that
      // transitions into the pumps.
      readers.execute(() -> open(session, cluster.client(), request));
    } catch (IllegalArgumentException e) {
      log.debug("invalid attach subscription {}: {}", sub, e.getMessage());
      emit(session.key, ExecFrame.notice("invalid-request"));
    } catch (RuntimeException e) {
      log.warn("attach startup failed for {}", sub, e);
      emit(session.key, ExecFrame.notice("attach-failed"));
    }
  }

  private void open(AttachSession session, KubernetesClient client, AttachRequest request) {
    Subscription sub = session.key.subscription();
    try {
      ExecWatch watch =
          openAttach(client, sub.namespace(), request.pod(), request.container());
      session.watch = watch;
      // Count before the closed-check, flag after the increment: whichever
      // side first CASes accounted true→false performs the decrement, so
      // the release-vs-post-open race is compensated exactly once.
      openAttaches.incrementAndGet();
      session.accounted.set(true);
      if (session.closed.get()) {
        closeQuietly(watch);
        session.releaseOpenCount();
        return;
      }
      try {
        session.stdin = watch.getInput();
      } catch (RuntimeException e) {
        session.stdin = null;
        log.debug("attach input stream unavailable for {}", sub, e);
      }
      attachesOpened.incrementAndGet();
      startPump(session, watch::getOutput, ExecFrame.STREAM_STDOUT);
      startPump(session, watch::getError, ExecFrame.STREAM_STDERR);
      watchExit(session, watch);
      log.debug(
          "attach opened for {}/{} on {}", sub.namespace(), request.pod(), sub.context());
    } catch (RuntimeException e) {
      log.debug("could not open attach for {}", sub, e);
      emit(session.key, ExecFrame.notice("attach-failed"));
    }
  }

  /**
   * The blocking remote open — a {@code pods/attach} upgrade that returns
   * when the API server answers. Isolated as a seam (like {@code
   * ExecService.openExec}) so tests can interpose a stub {@link ExecWatch}
   * — kubernetes-server-mock attach fidelity is not assumed.
   *
   * <p>All three streams use fabric8's {@code redirecting*} mode for the
   * same reason as exec ({@code checkForPiped} rejects {@code
   * writing*} sinks; {@code redirectingInput()} is the only mode under
   * which {@link ExecWatch#getInput()} is writable). No {@code withTTY()}:
   * {@code kubectl attach} without {@code -t} keeps stdout and stderr
   * separate, and a TTY would merge stderr into stdout — losing the
   * distinct stderr frames this channel is required to stream.
   *
   * <p>{@code container} is the subscription's explicit container param —
   * {@code null} means "pod default", which must NOT call {@code
   * inContainer} (it changes the request line).
   */
  ExecWatch openAttach(
      KubernetesClient client, String namespace, String pod, String container) {
    PodResource podResource = client.pods().inNamespace(namespace).withName(pod);
    ContainerResource scoped =
        container != null ? podResource.inContainer(container) : podResource;
    return scoped.redirectingInput().redirectingOutput().redirectingError().attach();
  }

  private static void closeQuietly(AutoCloseable closeable) {
    try {
      closeable.close();
    } catch (Exception e) {
      log.debug("attach close failed", e);
    }
  }

  // ---- pumps + exit ------------------------------------------------------------

  /**
   * Pump one of the watch's remote streams into {@code attach} frames — a
   * {@code null} stream (watch impls without that channel) simply gets no
   * pump, and a throwing accessor is logged, never propagated.
   */
  private void startPump(
      AttachSession session, Supplier<InputStream> source, String stream) {
    InputStream in;
    try {
      in = source.get();
    } catch (RuntimeException e) {
      log.debug("attach {} stream unavailable for {}", stream, session.key.subscription(), e);
      return;
    }
    if (in == null) {
      return;
    }
    session.streams.add(in);
    if (session.closed.get()) {
      // close() landed between the stream acquire and this registration —
      // dispose of the handle here; no pump may start on a stream the
      // session no longer owns.
      closeQuietly(in);
      return;
    }
    readers.execute(() -> pump(session, in, stream));
  }

  /** Read remote stream bytes, batch them into base64 {@code attach} frames. */
  private void pump(AttachSession session, InputStream source, String stream) {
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
        log.debug("attach {} pump ended for {}", stream, session.key.subscription(), e);
      }
    }
  }

  /** The stream-ended frame, once the watch reports its exit code. */
  private void watchExit(AttachSession session, ExecWatch watch) {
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
   * {@code attach-input} — always claimed here; delivery is gated by {@link
   * #correlate}, which binds the message to an attach the sending session
   * actually subscribed (the self-validation contract on {@link
   * WatchHub.ClientMessageHandler}).
   */
  @Override
  public boolean handle(WebSocketSession wsSession, ClientMessage message) {
    if (!WsFrames.MSG_ATTACH_INPUT.equals(message.type())) {
      return false;
    }
    onInput(wsSession, message);
    return true;
  }

  private void onInput(WebSocketSession ws, ClientMessage message) {
    AttachSession session = correlate(ws, message);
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
      log.debug("attach-input with undecodable data dropped for {}", session.key.subscription());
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
        log.debug("attach stdin write failed for {}", session.key.subscription(), e);
      }
    }
  }

  /**
   * Message → attach session. The message's {@code (context, namespace,
   * pod)} — pod in {@code kind} (falling back to {@code params.pod}) — must
   * equal an attach subscription the <i>sending session</i> holds, resolved
   * through the hub's per-session registry, and the attach must belong to
   * the session's owner principal. Anything else is dropped: no stdin byte
   * can reach an attach outside the sender's own subscriptions.
   */
  private AttachSession correlate(WebSocketSession ws, ClientMessage message) {
    String owner = authorizer.principal(ws);
    if (owner == null) {
      return null;
    }
    String pod = podOf(message.kind(), message.params());
    Object container = message.params() == null ? null : message.params().get("container");
    AttachSession fallback = null;
    for (Subscription sub : hub.subscriptionsOf(ws)) {
      if (!WsFrames.CHANNEL_ATTACH.equals(sub.channel())
          || !Objects.equals(sub.context(), message.context())
          || !Objects.equals(sub.namespace(), message.namespace())
          || !Objects.equals(sub.kind(), pod)) {
        continue;
      }
      AttachSession session = sessions.get(new AttachKey(owner, sub));
      if (session == null || session.closed.get()) {
        continue;
      }
      // A container param disambiguates multiple attaches on the same pod —
      // and requires an exact match: an unmatched container drops the
      // message rather than steering input into the wrong container.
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

  private static AttachRequest parse(Subscription sub) {
    Map<String, Object> params = sub.params();
    String pod = podOf(sub.kind(), params);
    if (pod == null) {
      throw new IllegalArgumentException("params.pod is required");
    }
    Object container = params == null ? null : params.get("container");
    String containerName =
        container instanceof String s ? s : container != null ? String.valueOf(container) : null;
    return new AttachRequest(pod, containerName);
  }

  private static String podOf(String kind, Map<String, Object> params) {
    if (kind != null && !kind.isBlank()) {
      return kind;
    }
    Object pod = params == null ? null : params.get("pod");
    return pod instanceof String s && !s.isBlank() ? s : null;
  }

  // ---- plumbing ------------------------------------------------------------------

  private void emit(AttachKey key, ExecFrame frame) {
    Subscription sub = key.subscription();
    hub.sendToSubscribers(
        WsFrames.CHANNEL_ATTACH,
        WsFrames.attach(sub.context(), sub.namespace(), podOf(sub.kind(), sub.params()), frame),
        key.owner());
  }

  /** Live attach sessions — asserted by tests after unsubscribe cleanup. */
  int sessionCount() {
    return sessions.size();
  }

  /** Attaches with a counted open watch — asserted by tests for teardown. */
  int openAttachCount() {
    return openAttaches.get();
  }

  /** Cumulative attaches opened — asserted by tests for same-key dedupe. */
  long attachesOpenedTotal() {
    return attachesOpened.get();
  }

  @Override
  public void destroy() {
    sessions.values().forEach(AttachSession::close);
    sessions.clear();
    starter.shutdownNow();
    readers.shutdownNow();
  }
}
