package io.github.fifty280.cluster.pilot.log;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.model.ResourceDelta;
import io.github.fifty280.cluster.pilot.log.dto.LogFrame;
import io.github.fifty280.cluster.pilot.watch.WatchHub;
import io.github.fifty280.cluster.pilot.watch.WsFrames;
import io.github.fifty280.cluster.pilot.watch.WsFrames.Subscription;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.ContainerResource;
import io.fabric8.kubernetes.client.dsl.LogWatch;
import io.fabric8.kubernetes.client.dsl.PodResource;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

/**
 * REQ-009.1–.3 — producer of the {@code logs} WS channel.
 *
 * <p><b>Source resolution (REQ-009.1 / REQ-204.1).</b> A subscription's
 * {@code params} names the log source — {@code {source:"pods"|"deployments"|
 * "replicasets"|"statefulsets"|"daemonsets"|"jobs", name:"…"}} in the
 * subscription's namespace (the frame {@code kind} slot carries the emitting
 * pod name, so the source identity must live in {@code params}). A pod
 * source resolves to that pod directly when it is Ready or terminal
 * (Pending pods have no logs). A workload source resolves through {@link
 * WorkloadPodResolver} — the namespace's <i>ready</i> pods read from the
 * session's informer caches, so subscription start fans out no API
 * list/get at all — and a pod-membership delta listener keeps the fan-in
 * converged to the live ready set across rollouts (REQ-204.3).
 *
 * <p><b>Filtering (REQ-009.2).</b> {@code level} (minimum severity),
 * {@code pattern} (regex substring) and {@code since}/{@code until}
 * (RFC-3339 instants) are applied per line <i>before</i> the line enters the
 * delivery mailbox — filtered lines are never sent. Severity is detected by
 * keyword scan; lines with no recognizable level pass a level filter
 * (continuation/stack-trace lines keep their context), as do lines with no
 * parseable timestamp under a time filter.
 *
 * <p><b>Streaming (REQ-009.3).</b> Each resolved pod gets a {@code follow}
 * {@link LogWatch} with {@code tailLines} (bounded history —
 * {@value #DEFAULT_TAIL} default, clamped to {@value #MAX_TAIL}) and
 * {@code timestamps=true} so every line carries its API-server timestamp. A
 * reader thread per pod parses lines into per-pod FIFO mailboxes; a single
 * drainer pumps mailboxes into {@link WatchHub#sendToSubscribers}, keeping
 * per-pod ordering. The last unsubscribe closes every upstream
 * {@link LogWatch}; a pod-stream EOF emits a {@code stream-ended} notice.
 *
 * <p><b>Backpressure policy.</b> Log volume must not head-of-line block the
 * hub's single fan-out thread: producers {@code offer} into bounded
 * mailboxes ({@value #MAILBOX_CAPACITY} lines/pod, non-blocking) and the
 * drainer paces delivery. When a mailbox overflows, lines are dropped and a
 * {@code dropped} notice is emitted on the next successful drain — a slow
 * client sees a bounded gap with an explicit marker, never an unbounded
 * queue.
 */
@Component
public class LogService implements DisposableBean {

  private static final Logger log = LoggerFactory.getLogger(LogService.class);

  /** Default historical tail when the subscription does not say otherwise. */
  static final int DEFAULT_TAIL = 100;
  /** Hard cap on {@code tail} — the bounded-history guarantee. */
  static final int MAX_TAIL = 1000;
  /** Per-pod delivery buffer; overflow drops lines (with notice). */
  static final int MAILBOX_CAPACITY = 512;
  /** Drain cadence — how often mailboxes are flushed to the hub. */
  private static final long DRAIN_MS = 10;
  /**
   * Per-tick drain budget per pod stream — bounds how long one hot stream
   * can hold the drainer before it moves on to the next pod.
   */
  private static final int DRAIN_BUDGET = 256;
  /**
   * Ready-wait timeout handed to the client's {@code waitUntilReadyOrTerminal}
   * pre-log check: 1ms so it never blocks the reader — it proceeds anyway on
   * timeout and the log endpoint itself decides whether the pod has logs.
   */
  private static final int READY_WAIT_MS = 1;

  /** Severity ranks for level detection and the minimum-level filter. */
  enum Level {
    TRACE(0),
    DEBUG(1),
    INFO(2),
    WARN(3),
    ERROR(4),
    FATAL(5),
    UNKNOWN(-1);

    final int rank;

    Level(int rank) {
      this.rank = rank;
    }
  }

  private static final Pattern LEVEL_WORD =
      Pattern.compile(
          "\\b(FATAL|SEVERE|ERROR|ERR|WARN(?:ING)?|INFO|NOTICE|DEBUG|TRACE|"
              + "FINE(?:ST|R)?|CONFIG)\\b",
          Pattern.CASE_INSENSITIVE);

  /** A parsed {@code logs} subscription. */
  private record LogRequest(
      String source,
      String name,
      String container,
      int tail,
      Level minLevel,
      Pattern pattern,
      Instant since,
      Instant until) {}

  /** One resolved upstream pod stream. */
  private static final class PodStream {
    final String pod;
    final String container;
    /**
     * The {@code metadata.uid} of the pod this stream was opened for —
     * distinguishes a same-name pod generation (a DELETE+ADD the
     * reconcile saw only as "still wanted") from the stream's own pod.
     */
    final String uid;
    final BlockingQueue<LogFrame> mailbox = new ArrayBlockingQueue<>(MAILBOX_CAPACITY);
    final AtomicLong dropped = new AtomicLong();
    final AtomicLong seq = new AtomicLong();
    final AtomicBoolean ended = new AtomicBoolean();
    final AtomicBoolean endNotified = new AtomicBoolean();
    final AtomicBoolean closed = new AtomicBoolean();
    /**
     * {@link System#nanoTime()} when the read loop ended — written before
     * {@link #ended} so any reader that sees {@code ended} sees the
     * timestamp. A reconcile reopens an ended stream only when a pod
     * delta postdates its death.
     */
    volatile long endedAtNanos;
    volatile LogWatch watch;

    PodStream(String pod, String container, String uid) {
      this.pod = pod;
      this.container = container;
      this.uid = uid;
    }
  }

  /**
   * Session key: the owning principal plus the subscription filter — two
   * users on the same-named context get independent log pipelines fed by
   * their own connections (REQ-003.3/REQ-014.6).
   */
  private record LogKey(String owner, Subscription subscription) {}

  /** Everything attached to one {@code logs} subscription key. */
  private final class LogSession {
    final LogKey key;
    /**
     * Substreams keyed by pod name — the map itself dedupes concurrent
     * opens (initial resolve vs. a membership reconcile racing it) and a
     * keyed {@code remove} lets a reconcile retire exactly the stream it
     * looked at. Entries appear the moment an open is <i>submitted</i>, so
     * a reconcile can mark a still-parked open closed before its watch
     * exists (the open path re-checks {@link PodStream#closed} after the
     * blocking upstream call).
     */
    final ConcurrentMap<String, PodStream> streams = new ConcurrentHashMap<>();
    final AtomicBoolean closed = new AtomicBoolean();
    /** Workload sessions: a pending pod delta means "re-resolve soon". */
    final AtomicBoolean reconcilePending = new AtomicBoolean();
    /** Workload sessions: a readers-pool worker currently drains reconcilePending. */
    final AtomicBoolean reconcileRunning = new AtomicBoolean();
    volatile LogRequest request;
    /** The connection this session resolves against (workload sources). */
    volatile ClusterSession clusterSession;
    /** Detach handle for the pod-membership delta listener (workload sources). */
    volatile Runnable membershipDetach;
    /**
     * {@link System#nanoTime()} of the newest pod delta dispatched to a
     * reconcile — an ended substream reopens only when it died before
     * this stamp (a delta that predates the death is already accounted
     * for; the next one after it is what re-establishes the follow).
     */
    volatile long lastPodDeltaNanos;

    LogSession(LogKey key) {
      this.key = key;
    }

    void close() {
      if (!closed.compareAndSet(false, true)) {
        return;
      }
      Runnable detach = membershipDetach;
      if (detach != null) {
        try {
          detach.run();
        } catch (RuntimeException e) {
          log.debug("pod membership listener detach failed for {}", key, e);
        }
      }
      for (PodStream stream : streams.values()) {
        stream.closed.set(true);
        closeQuietly(stream); // aborts the upstream request; the reader exits
      }
    }
  }

  private final ClusterConnectionManager connections;
  private final WorkloadPodResolver resolver;
  private final WatchHub hub;
  private final Map<LogKey, LogSession> sessions = new ConcurrentHashMap<>();
  private final AtomicInteger openStreams = new AtomicInteger();
  private final AtomicLong streamsOpened = new AtomicLong();

  private final ExecutorService readers;
  private final ScheduledExecutorService drainer;

  public LogService(
      ClusterConnectionManager connections, WorkloadPodResolver resolver, WatchHub hub) {
    this.connections = connections;
    this.resolver = resolver;
    this.hub = hub;
    ThreadFactory daemons =
        new ThreadFactory() {
          private final AtomicInteger n = new AtomicInteger();

          @Override
          public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "clusterpilot-logs-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
          }
        };
    this.readers = Executors.newCachedThreadPool(daemons);
    this.drainer = Executors.newSingleThreadScheduledExecutor(daemons);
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
    drainer.scheduleWithFixedDelay(this::drainAll, DRAIN_MS, DRAIN_MS, TimeUnit.MILLISECONDS);
  }

  // ---- subscription demand ------------------------------------------------

  void retain(String owner, Subscription subscription) {
    if (!WsFrames.CHANNEL_LOGS.equals(subscription.channel())) {
      return;
    }
    LogKey key = new LogKey(owner, subscription);
    LogSession session = new LogSession(key);
    if (sessions.putIfAbsent(key, session) != null) {
      return; // identical key already producing — defensive, hub dedupes too
    }
    // Resolution + stream opens do remote I/O — never inside the hub's
    // subscription lock, and never on a single shared thread either: one
    // wedged upstream call (a client closed mid-GET abandons its future)
    // must not silently starve every later logs subscription, so each
    // session starts on its own readers-pool thread.
    readers.execute(() -> start(session));
  }

  void release(String owner, Subscription subscription) {
    LogSession session = sessions.remove(new LogKey(owner, subscription));
    if (session != null) {
      session.close();
    }
  }

  // ---- stream startup -------------------------------------------------------

  private void start(LogSession session) {
    Subscription sub = session.key.subscription();
    try {
      LogRequest request = parse(sub.params());
      session.request = request;
      ClusterSession clusterSession =
          connections.session(session.key.owner(), sub.context()).orElse(null);
      if (clusterSession == null) {
        emitNotice(session.key, null, null, "stream-failed");
        return;
      }
      if (sub.namespace() == null || sub.namespace().isBlank()) {
        emitNotice(session.key, null, null, "invalid-request");
        return;
      }
      if (WorkloadPodResolver.POD_SOURCE.equals(request.source())) {
        startPodSource(session, clusterSession, sub.namespace(), request);
      } else {
        startWorkloadSource(session, clusterSession, sub.namespace(), request);
      }
    } catch (IllegalArgumentException e) {
      log.debug("invalid log subscription {}: {}", sub, e.getMessage());
      emitNotice(session.key, null, null, "invalid-request");
    } catch (RuntimeException e) {
      log.warn("log stream startup failed for {}", sub, e);
      emitNotice(session.key, null, null, "stream-failed");
    }
  }

  /**
   * {@code pods} source — the long-standing plain read: resolve the named
   * pod directly (Ready or terminal), no membership tracking. Pod
   * semantics are unchanged from REQ-009.
   */
  private void startPodSource(
      LogSession session, ClusterSession clusterSession, String namespace, LogRequest request) {
    List<Pod> pods = resolvePodSource(clusterSession.client(), namespace, request);
    if (pods.isEmpty()) {
      emitNotice(session.key, null, null, "no-ready-pods");
      return;
    }
    for (Pod pod : pods) {
      if (session.closed.get()) {
        break;
      }
      openStream(session, clusterSession.client(), request, pod);
    }
  }

  /**
   * Workload source (REQ-204.2/.3) — resolve the ready pod set from the
   * session's informer caches, open one substream per pod, and keep the
   * fan-in alive across membership churn: a pod-membership delta listener
   * re-resolves the ready set on every pod add/update/delete in the
   * subscription's namespace. The listener attaches <i>before</i> the
   * first resolve so a pod that goes ready between informer sync and
   * resolution is never missed — and it stays live even when the initial
   * set is empty, which is what lets a late-ready pod join after the
   * {@code no-ready-pods} notice.
   */
  private void startWorkloadSource(
      LogSession session, ClusterSession clusterSession, String namespace, LogRequest request) {
    session.clusterSession = clusterSession;
    // Fail fast on an unknown source spelling before attaching anything.
    if (!WorkloadPodResolver.isWorkloadSource(request.source())) {
      throw new IllegalArgumentException("unknown source: " + request.source());
    }
    Runnable detach =
        clusterSession.addDeltaListener(Pod.class, delta -> onPodDelta(session, delta));
    session.membershipDetach = detach;
    if (session.closed.get()) {
      // release() raced the attach: close() detaches only when the handle
      // is already visible, so the attach side must re-check and back the
      // listener out itself rather than leak it onto a dead session.
      session.membershipDetach = null;
      detach.run();
      return;
    }
    List<Pod> pods;
    try {
      pods = resolver.resolve(clusterSession, namespace, request.source(), request.name());
    } catch (RuntimeException e) {
      // A failed resolve must not keep the listener reconciling — the
      // session stays in sessions until unsubscribe, so every pod delta
      // would re-dispatch a resolve that re-throws the same error.
      session.membershipDetach = null;
      try {
        detach.run();
      } catch (RuntimeException ignored) {
        // detach is idempotent — the resolve failure is what propagates
      }
      throw e;
    }
    if (pods.isEmpty()) {
      emitNotice(session.key, null, null, "no-ready-pods");
      return;
    }
    for (Pod pod : pods) {
      if (session.closed.get()) {
        break;
      }
      openStream(session, clusterSession.client(), request, pod);
    }
  }

  // ---- membership churn (REQ-204.3) -------------------------------------------

  /**
   * Pod informer delta on the informer thread — must be non-blocking, so
   * it only records that a reconcile is due and hands the (potentially
   * blocking) re-resolution to the readers pool.
   */
  private void onPodDelta(LogSession session, ResourceDelta delta) {
    if (session.closed.get()) {
      return;
    }
    String namespace = session.key.subscription().namespace();
    if (delta.namespace() != null && !delta.namespace().equals(namespace)) {
      return;
    }
    session.lastPodDeltaNanos = System.nanoTime();
    scheduleReconcile(session);
  }

  /**
   * Coalesced reconcile dispatch: rapid delta bursts (a rollout deleting
   * and creating pods back to back) collapse into one re-resolution, and
   * a delta that lands while a reconcile runs sets {@code
   * reconcilePending} so the worker loops once more instead of dropping
   * the change on the floor.
   */
  private void scheduleReconcile(LogSession session) {
    if (session.closed.get()) {
      return;
    }
    session.reconcilePending.set(true);
    if (!session.reconcileRunning.compareAndSet(false, true)) {
      return; // a worker is already draining the pending flag
    }
    readers.execute(
        () -> {
          try {
            while (session.reconcilePending.getAndSet(false) && !session.closed.get()) {
              reconcileMembership(session);
            }
          } finally {
            session.reconcileRunning.set(false);
            // Lost-wakeup guard: a delta between the last getAndSet and
            // this clear leaves pending set with no worker — re-arm.
            if (session.reconcilePending.get() && !session.closed.get()) {
              scheduleReconcile(session);
            }
          }
        });
  }

  /**
   * Re-resolve the workload's ready pod set and converge the open
   * substreams to it: pods no longer in the set lose their substream
   * (closed + removed), newly ready pods open one. Runs on the readers
   * pool — resolution touches informer caches only, so this carries no
   * remote fan-out beyond the per-pod opens it submits.
   */
  private void reconcileMembership(LogSession session) {
    ClusterSession clusterSession = session.clusterSession;
    LogRequest request = session.request;
    if (clusterSession == null || request == null) {
      return;
    }
    String namespace = session.key.subscription().namespace();
    List<Pod> ready;
    try {
      ready = resolver.resolve(clusterSession, namespace, request.source(), request.name());
    } catch (RuntimeException e) {
      log.debug("workload membership reconcile failed for {}", session.key, e);
      return; // keep the current substreams; the next delta retries
    }
    // Pod name → uid for the current ready set. A same-name DELETE+ADD
    // (e.g. a StatefulSet recycle) can coalesce into one reconcile pass,
    // so name membership alone cannot tell a live stream from one opened
    // for a previous pod generation.
    Map<String, String> wanted = new HashMap<>();
    for (Pod pod : ready) {
      var meta = pod.getMetadata();
      wanted.put(meta.getName(), meta.getUid());
    }
    // Retire departed pods — and still-wanted pods whose substream is no
    // longer usable: mark, remove, close (a reconcile must retire exactly
    // the stream it looked at so a re-created pod opens a fresh
    // PodStream).
    for (Map.Entry<String, PodStream> entry : session.streams.entrySet()) {
      PodStream stream = entry.getValue();
      boolean departed = !wanted.containsKey(entry.getKey());
      // Stale-but-wanted: the stored stream's uid predates the pod
      // generation now under this name, or its follow died before the
      // newest delta — a dropped upstream fires no delta of its own, so
      // the next one after the death re-establishes it. Gating the
      // reopen on the delta stamp bounds it to once per delta (a
      // reopened follow that immediately EOFs again does not storm).
      boolean stale =
          !Objects.equals(stream.uid, wanted.get(entry.getKey()))
              || (stream.ended.get() && stream.endedAtNanos <= session.lastPodDeltaNanos);
      if (departed || stale) {
        stream.closed.set(true);
        session.streams.remove(entry.getKey(), stream);
        closeQuietly(stream);
      }
    }
    // Arrivals: open streams for pods in the ready set with none yet —
    // streams-by-name dedupes against opens already in flight.
    for (Pod pod : ready) {
      if (session.closed.get()) {
        break;
      }
      openStream(session, clusterSession.client(), request, pod);
    }
  }

  private void openStream(
      LogSession session, KubernetesClient client, LogRequest request, Pod pod) {
    String ns = pod.getMetadata().getNamespace();
    String podName = pod.getMetadata().getName();
    String podUid = pod.getMetadata().getUid();
    String container = request.container() != null ? request.container() : firstContainer(pod);
    PodStream stream = new PodStream(podName, container, podUid);
    // Claim the pod name before submitting the open: an initial resolve
    // and a reconcile racing each other must not double-open one pod.
    if (session.streams.putIfAbsent(podName, stream) != null) {
      return;
    }
    // The remote open is unbounded — a follow GET can stay blocked when the
    // owning connection's client is closed mid-open or the API server holds
    // headers without answering. Each open gets its own readers-pool thread
    // that transitions straight into the read loop once the watch is up, so
    // one wedged open can stall only its own substream.
    readers.execute(
        () -> {
          try {
            PodResource podResource = client.pods().inNamespace(ns).withName(podName);
            // NB: the container argument is request.container() (nullable),
            // not the resolved name — inContainer must only be applied when
            // the subscription explicitly asked for it (it alters the
            // request path).
            stream.watch = openWatch(podResource, request.container(), request.tail());
            if (session.closed.get() || stream.closed.get()) {
              // release() or a membership reconcile ran while openWatch
              // blocked: both set their closed flags before sweeping the
              // map, so a flag check after the blocking open closes every
              // window — a late close() sees the stream still in the map
              // and closes it again (LogWatch.close is idempotent), and an
              // already-finished sweep leaves the flag for us to see.
              closeQuietly(stream);
              session.streams.remove(podName, stream);
              return;
            }
            openStreams.incrementAndGet();
            streamsOpened.incrementAndGet();
            log.debug(
                "log stream opened for {}/{} on {}",
                ns,
                podName,
                session.key.subscription().context());
          } catch (RuntimeException e) {
            log.debug("could not open log stream for {}/{}", ns, podName, e);
            // Free the pod name so a later reconcile can retry the open.
            session.streams.remove(podName, stream);
            emitNotice(session.key, podName, container, "stream-failed");
            return;
          }
          readLoop(session, stream);
        });
  }

  /**
   * The blocking upstream open — a {@code follow=true} GET that returns when
   * the API server answers. Runs on a readers-pool thread (never the single
   * starter). Isolated as a seam so tests can park inside it and interpose a
   * release() into the close-vs-open race window.
   *
   * <p>{@code container} is the subscription's explicit container param —
   * {@code null} means "pod default", which must NOT call
   * {@code inContainer} (it changes the request line).
   */
  LogWatch openWatch(PodResource podResource, String container, int tail) {
    // inContainer must be applied on PodResource — withReadyWaitTimeout
    // returns the narrower ContainerResource which has no inContainer.
    ContainerResource scoped =
        container != null
            ? podResource.inContainer(container).withReadyWaitTimeout(READY_WAIT_MS)
            : podResource.withReadyWaitTimeout(READY_WAIT_MS);
    return scoped.usingTimestamps().tailingLines(tail).watchLog();
  }

  private static void closeQuietly(PodStream stream) {
    LogWatch watch = stream.watch;
    if (watch == null) {
      return;
    }
    try {
      watch.close(); // aborts the upstream request; a parked reader exits
    } catch (RuntimeException e) {
      log.debug("log watch close failed for {}", stream.pod, e);
    }
  }

  // ---- reader + drain --------------------------------------------------------

  private void readLoop(LogSession session, PodStream stream) {
    try (BufferedReader reader =
        new BufferedReader(
            new InputStreamReader(stream.watch.getOutput(), StandardCharsets.UTF_8))) {
      String raw;
      while ((raw = reader.readLine()) != null) {
        if (session.closed.get()) {
          break;
        }
        Parsed parsed = parseLine(raw);
        if (!passes(parsed, session)) {
          continue;
        }
        LogFrame frame =
            LogFrame.line(
                stream.pod,
                stream.container,
                parsed.text,
                parsed.timestamp,
                parsed.level.name(),
                stream.seq.incrementAndGet());
        if (!stream.mailbox.offer(frame)) {
          stream.dropped.incrementAndGet();
        }
      }
    } catch (IOException e) {
      if (!session.closed.get()) {
        log.debug("log reader ended for {}: {}", stream.pod, e.toString());
      }
    } finally {
      // endedAt before ended: a reader that sees ended must see the stamp.
      stream.endedAtNanos = System.nanoTime();
      stream.ended.set(true);
      openStreams.decrementAndGet();
    }
  }

  /** Pump every session's mailboxes into the hub on a fixed cadence. */
  private void drainAll() {
    try {
      for (LogSession session : sessions.values()) {
        for (PodStream stream : session.streams.values()) {
          drainStream(session.key, stream);
        }
      }
    } catch (RuntimeException e) {
      log.warn("log drain failed", e); // scheduled — must not die silently
    }
  }

  private void drainStream(LogKey key, PodStream stream) {
    Subscription sub = key.subscription();
    // Report backpressure drops before the lines that made it through.
    long dropped = stream.dropped.getAndSet(0);
    if (dropped > 0) {
      LogFrame notice =
          new LogFrame(
              stream.pod,
              stream.container,
              dropped + " line(s) dropped (delivery backpressure)",
              null,
              null,
              0,
              "dropped");
      hub.sendToSubscribers(
          WsFrames.CHANNEL_LOGS,
          WsFrames.log(sub.context(), sub.namespace(), stream.pod, notice),
          key.owner());
    }
    LogFrame frame;
    int budget = DRAIN_BUDGET; // fairness: no pod holds the drainer a whole tick
    while (budget-- > 0 && (frame = stream.mailbox.poll()) != null) {
      hub.sendToSubscribers(
          WsFrames.CHANNEL_LOGS,
          WsFrames.log(sub.context(), sub.namespace(), stream.pod, frame),
          key.owner());
    }
    // Upstream ended (pod terminated / stream closed) and everything buffered
    // has been delivered — tell the client once.
    if (stream.ended.get()
        && stream.mailbox.isEmpty()
        && stream.endNotified.compareAndSet(false, true)) {
      hub.sendToSubscribers(
          WsFrames.CHANNEL_LOGS,
          WsFrames.log(
              sub.context(),
              sub.namespace(),
              stream.pod,
              LogFrame.notice(stream.pod, stream.container, "stream-ended")),
          key.owner());
    }
  }

  // ---- filtering -------------------------------------------------------------

  private record Parsed(String timestamp, Instant instant, String text, Level level) {}

  private static Parsed parseLine(String raw) {
    String timestamp = null;
    Instant instant = null;
    String text = raw;
    int space = raw.indexOf(' ');
    if (space > 0) {
      String candidate = raw.substring(0, space);
      try {
        instant = Instant.parse(candidate);
        timestamp = candidate;
        text = raw.substring(space + 1);
      } catch (RuntimeException ignored) {
        // no timestamp prefix — the whole string is the line
        instant = null;
      }
    }
    return new Parsed(timestamp, instant, text, detectLevel(text));
  }

  private static Level detectLevel(String text) {
    var matcher = LEVEL_WORD.matcher(text);
    if (!matcher.find()) {
      return Level.UNKNOWN;
    }
    return switch (matcher.group(1).toUpperCase()) {
      case "TRACE" -> Level.TRACE;
      case "DEBUG", "CONFIG", "FINE", "FINER", "FINEST" -> Level.DEBUG;
      case "INFO", "NOTICE" -> Level.INFO;
      case "WARN", "WARNING" -> Level.WARN;
      case "ERROR", "ERR", "SEVERE" -> Level.ERROR;
      case "FATAL" -> Level.FATAL;
      default -> Level.UNKNOWN;
    };
  }

  private boolean passes(Parsed line, LogSession session) {
    LogRequest request = session.request;
    if (request == null) {
      return true;
    }
    if (request.minLevel() != null
        && line.level() != Level.UNKNOWN
        && line.level().rank < request.minLevel().rank) {
      return false;
    }
    if (request.pattern() != null && !request.pattern().matcher(line.text()).find()) {
      return false;
    }
    if (line.instant() != null) {
      if (request.since() != null && line.instant().isBefore(request.since())) {
        return false;
      }
      if (request.until() != null && line.instant().isAfter(request.until())) {
        return false;
      }
    }
    return true;
  }

  // ---- resolution --------------------------------------------------------------

  /**
   * {@code pods}-source resolution — a direct remote lookup for the named
   * pod (the plain-read path; REQ-009 semantics unchanged). Workload
   * sources never come through here: they resolve from informer caches in
   * {@link WorkloadPodResolver} so subscription start carries no remote
   * fan-out (REQ-204.1).
   */
  private List<Pod> resolvePodSource(
      KubernetesClient client, String namespace, LogRequest request) {
    Pod pod = client.pods().inNamespace(namespace).withName(request.name()).get();
    // A direct pod target: stream when the pod can have logs — Ready or a
    // terminal phase (a Pending pod's spec exists but nothing has run).
    // Readiness semantics live in WorkloadPodResolver so the pods source
    // and workload resolution can never disagree.
    if (pod != null
        && (WorkloadPodResolver.isReady(pod) || WorkloadPodResolver.isTerminal(pod))) {
      return List.of(pod);
    }
    return List.of();
  }

  private static String firstContainer(Pod pod) {
    if (pod.getSpec() != null
        && pod.getSpec().getContainers() != null
        && !pod.getSpec().getContainers().isEmpty()) {
      return pod.getSpec().getContainers().get(0).getName();
    }
    return null;
  }

  // ---- params ------------------------------------------------------------------

  private static LogRequest parse(Map<String, Object> params) {
    if (params == null) {
      throw new IllegalArgumentException("params are required");
    }
    String source = stringParam(params, "source");
    if (source == null || source.isBlank()) {
      throw new IllegalArgumentException("params.source is required");
    }
    String name = stringParam(params, "name");
    if (name == null || name.isBlank()) {
      throw new IllegalArgumentException("params.name is required");
    }
    int tail = DEFAULT_TAIL;
    Object tailParam = params.get("tail");
    if (tailParam instanceof Number n) {
      tail = n.intValue();
    } else if (tailParam instanceof String s && !s.isBlank()) {
      tail = Integer.parseInt(s.trim());
    }
    tail = Math.max(0, Math.min(tail, MAX_TAIL));

    Level minLevel = null;
    String levelParam = stringParam(params, "level");
    if (levelParam != null && !levelParam.isBlank()) {
      minLevel = parseLevel(levelParam);
    }

    Pattern pattern = null;
    String patternParam = stringParam(params, "pattern");
    if (patternParam != null && !patternParam.isBlank()) {
      pattern = Pattern.compile(patternParam);
    }

    return new LogRequest(
        source.toLowerCase(),
        name,
        stringParam(params, "container"),
        tail,
        minLevel,
        pattern,
        parseInstant(stringParam(params, "since")),
        parseInstant(stringParam(params, "until")));
  }

  private static String stringParam(Map<String, Object> params, String key) {
    Object value = params.get(key);
    return value instanceof String s ? s : value != null ? String.valueOf(value) : null;
  }

  private static Level parseLevel(String raw) {
    return switch (raw.trim().toUpperCase()) {
      case "TRACE" -> Level.TRACE;
      case "DEBUG" -> Level.DEBUG;
      case "INFO", "NOTICE" -> Level.INFO;
      case "WARN", "WARNING" -> Level.WARN;
      case "ERROR", "ERR", "SEVERE" -> Level.ERROR;
      case "FATAL" -> Level.FATAL;
      default -> throw new IllegalArgumentException("unknown level: " + raw);
    };
  }

  private static Instant parseInstant(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return Instant.parse(raw.trim());
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("bad instant: " + raw);
    }
  }

  // ---- plumbing ------------------------------------------------------------------

  private void emitNotice(LogKey key, String pod, String container, String notice) {
    Subscription sub = key.subscription();
    hub.sendToSubscribers(
        WsFrames.CHANNEL_LOGS,
        WsFrames.log(sub.context(), sub.namespace(), pod, LogFrame.notice(pod, container, notice)),
        key.owner());
  }

  /** Live log sessions — asserted by tests after unsubscribe cleanup. */
  int subscriptionCount() {
    return sessions.size();
  }

  /** Upstream streams with an open reader — asserted by tests for teardown. */
  int openStreamCount() {
    return openStreams.get();
  }

  /** Substreams not yet closed by teardown or reconcile — asserted by churn tests. */
  long liveSubstreamCount() {
    return sessions.values().stream()
        .flatMap(s -> s.streams.values().stream())
        .filter(s -> !s.closed.get())
        .count();
  }

  /**
   * Cumulative pod streams opened — asserted by tests that must count opens
   * the {@link #openStreamCount} gauge can no longer see (a mock-server log
   * body EOFs fast, so the gauge may already be back at zero).
   */
  long streamsOpenedTotal() {
    return streamsOpened.get();
  }

  @Override
  public void destroy() {
    sessions.values().forEach(LogSession::close);
    sessions.clear();
    readers.shutdownNow();
    drainer.shutdownNow();
  }
}
