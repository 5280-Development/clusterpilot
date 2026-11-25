package io.github.fifty280.cluster.pilot.pf;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import io.github.fifty280.cluster.pilot.cluster.model.ClusterConnection.Status;
import io.github.fifty280.cluster.pilot.pf.ServiceTargetResolver.ResolvedTarget;
import io.github.fifty280.cluster.pilot.pf.ServiceTargetResolver.ServiceResolution;
import io.github.fifty280.cluster.pilot.pf.ServiceTargetResolver.UnresolvableTargetException;
import io.github.fifty280.cluster.pilot.pf.ServiceTargetResolver.WorkloadResolution;
import io.github.fifty280.cluster.pilot.pf.dto.TunnelDescriptor;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointSlice;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.LocalPortForward;
import io.fabric8.kubernetes.client.dsl.PodResource;
import java.io.IOException;
import java.net.InetAddress;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * REQ-101.1 — local-mode port-forward tunnels: opens a Fabric8
 * {@code portForward} listener bound to {@code 127.0.0.1:<local>}, tracks each
 * tunnel per {@code (owner, context)}, and closes it on demand or on
 * connection teardown.
 *
 * <p><b>Owner scoping.</b> Tunnels are keyed by {@code (owner, context)} —
 * the request-thread caller's principal comes from the injected
 * {@link ConnectionOwnerResolver} (single synthetic {@code LOCAL} owner in
 * local mode), matching {@link ClusterConnectionManager}'s session scoping.
 * A {@code DISCONNECTED} connection event closes the whole
 * {@code (owner, context)} tunnel set: the underlying forward sockets are
 * bound to the dead connection regardless of whether the session may
 * reconnect.
 *
 * <p><b>Targets (REQ-101.2, REQ-206.3).</b> {@code "pods"} forwards to the
 * named pod's {@code remotePort} directly; {@code "services"} resolves the
 * service port through {@link ServiceTargetResolver} to a backing pod +
 * containerPort, so {@code kubectl port-forward svc/…} semantics hold;
 * {@code "workloads"} resolves a deployment/statefulset/daemonset/
 * replicaset/job's selector to a member pod ({@code remotePort} is the pod
 * port directly).
 *
 * <p><b>Self-healing (REQ-207).</b> Service and workload tunnels attach a
 * {@link TunnelRetargeter} watching the target's ready-pod set
 * (EndpointSlice, falling back to Endpoints; the workload selector for
 * workload tunnels). A ready-set change re-resolves and re-opens the
 * underlying forward on the <em>same</em> {@code 127.0.0.1:<localPort>} — the
 * listener identity never changes. Retargets run serialized per tunnel (the
 * tunnel's {@code retargetLock}) on a single daemon executor — informer
 * threads only enqueue. With zero ready pods the tunnel reports
 * {@code DEGRADED} but keeps its bound listener; recovery re-opens or clears
 * the flag with no client-visible listener change. A failed re-open retries
 * on a fixed delay while the tunnel lives. Pod tunnels get no watch.
 *
 * <p><b>Bind address.</b> The listener is always opened on the loopback
 * address — never {@code 0.0.0.0} — so tunnels are reachable only from the
 * local machine (ConOps §5).
 */
@Component
@Profile("local")
public class PortForwardService implements DisposableBean {

  private static final Logger log = LoggerFactory.getLogger(PortForwardService.class);

  static final String KIND_PODS = "pods";
  static final String KIND_SERVICES = "services";
  static final String KIND_WORKLOADS = "workloads";
  private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

  /** Retarget history bound per tunnel (REQ-207.2 — bounded). */
  static final int MAX_RETARGET_HISTORY = 20;

  /** Delay before re-attempting a retarget whose re-open failed. */
  private static final long RETARGET_RETRY_MS = 1_000;

  /** Map key: the owning principal plus the context — mirrors connection scoping. */
  private record TunnelKey(String owner, String context) {}

  /**
   * One tracked tunnel: its descriptor data plus the closeable forward.
   * {@code forward}, {@code remotePort}, {@code backingPod} and
   * {@code degraded} mutate on retarget — all retarget mutations and the
   * history append happen under {@code retargetLock}, which {@link #close}
   * also takes so a mid-swap retarget finishes (and is then closed) rather
   * than racing a listener leak.
   */
  private static final class Tunnel {
    final String id = UUID.randomUUID().toString();
    final TunnelKey key;
    final String targetKind;
    final String namespace;
    final String name;
    final Instant createdAt = Instant.now();
    /** Bound {@code 127.0.0.1} port — the client-visible listener identity, fixed at open. */
    final int localPort;
    final Object retargetLock = new Object();
    /** Oldest-first bounded history — all access under {@link #retargetLock}. */
    final Deque<TunnelDescriptor.RetargetEvent> retargets = new ArrayDeque<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean retargetQueued = new AtomicBoolean();

    volatile LocalPortForward forward;
    volatile int remotePort;
    volatile String backingPod;
    volatile boolean degraded;
    /** Service tunnels: the matched {@code targetPort} re-mapped on retarget. */
    final IntOrString targetPort;
    /** Workload tunnels: the selector the ready-pod watch follows. */
    final Map<String, String> podSelector;
    volatile TunnelRetargeter retargeter;

    Tunnel(
        TunnelKey key,
        String targetKind,
        String namespace,
        String name,
        int remotePort,
        String backingPod,
        IntOrString targetPort,
        Map<String, String> podSelector,
        LocalPortForward forward) {
      this.key = key;
      this.targetKind = targetKind;
      this.namespace = namespace;
      this.name = name;
      this.remotePort = remotePort;
      this.backingPod = backingPod;
      this.targetPort = targetPort;
      this.podSelector = podSelector;
      this.forward = forward;
      this.localPort = forward.getLocalPort();
    }

    TunnelDescriptor.State state() {
      if (closed.get()) {
        return TunnelDescriptor.State.CLOSED;
      }
      // A still-tracked, self-healing tunnel whose forward died reads
      // DEGRADED — the next delta or an armed retry re-opens it, so CLOSED
      // would falsely read terminal. A pod tunnel has no retargeter: a dead
      // forward there is genuinely final and stays CLOSED.
      if (degraded || (retargeter != null && !forward.isAlive())) {
        return TunnelDescriptor.State.DEGRADED;
      }
      return forward.isAlive() ? TunnelDescriptor.State.OPEN : TunnelDescriptor.State.CLOSED;
    }

    /** Caller must hold {@link #retargetLock}. */
    void recordRetarget(String fromPod, String toPod, String reason) {
      if (retargets.size() == MAX_RETARGET_HISTORY) {
        retargets.pollFirst();
      }
      retargets.addLast(
          new TunnelDescriptor.RetargetEvent(Instant.now(), fromPod, toPod, reason));
    }

    TunnelDescriptor descriptor() {
      List<TunnelDescriptor.RetargetEvent> history;
      String pod;
      int remote;
      synchronized (retargetLock) {
        history = List.copyOf(retargets);
        pod = backingPod;
        remote = remotePort;
      }
      return new TunnelDescriptor(
          id, key.context(), targetKind, namespace, name,
          localPort, remote, state(), createdAt, pod, history);
    }

    void close(Logger logger) {
      TunnelRetargeter watcher;
      LocalPortForward toClose;
      synchronized (retargetLock) {
        if (!closed.compareAndSet(false, true)) {
          return;
        }
        watcher = retargeter;
        toClose = forward;
      }
      // Detach outside the lock — addDeltaListener's handle only removes from
      // a CopyOnWriteArrayList, and a late delta just enqueues a no-op
      // retarget (closed is already set).
      if (watcher != null) {
        watcher.close();
      }
      try {
        toClose.close();
      } catch (IOException | RuntimeException e) {
        logger.debug("port-forward {} close failed", id, e);
      }
    }
  }

  private final ClusterConnectionManager connections;
  private final ConnectionOwnerResolver owners;
  private final ServiceTargetResolver resolver;
  private final PortForwardOpener opener;
  private final Predicate<KubernetesClient> endpointSliceSupported;
  private final Runnable connectionListenerDetach;
  private final Map<TunnelKey, Map<String, Tunnel>> tunnels = new ConcurrentHashMap<>();
  /**
   * All retargets serialize on one daemon thread — a single tunnel's slow
   * {@code readyPods()} (bounded sync wait + a direct read on a hiccuping
   * API) delays every other tunnel's evaluation. Accepted for local mode;
   * per-tunnel executors or a small pool would bound the blast radius.
   */
  private final ScheduledExecutorService retargetExecutor =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread thread = new Thread(r, "pf-retarget");
            thread.setDaemon(true);
            return thread;
          });
  private final AtomicBoolean destroyed = new AtomicBoolean();

  @Autowired
  public PortForwardService(
      ClusterConnectionManager connections,
      ConnectionOwnerResolver owners,
      ServiceTargetResolver resolver) {
    this(connections, owners, resolver, PortForwardOpener.fabric8());
  }

  /** Test ctor — injects the {@link PortForwardOpener} seam. */
  public PortForwardService(
      ClusterConnectionManager connections,
      ConnectionOwnerResolver owners,
      ServiceTargetResolver resolver,
      PortForwardOpener opener) {
    this(connections, owners, resolver, opener, PortForwardService::supportsEndpointSlices);
  }

  /**
   * Test ctor — also injects the discovery-API capability probe so the
   * EndpointSlice and Endpoints watch legs are both reachable under a mock
   * API server whose {@code /apis} answers may differ from a real cluster.
   */
  public PortForwardService(
      ClusterConnectionManager connections,
      ConnectionOwnerResolver owners,
      ServiceTargetResolver resolver,
      PortForwardOpener opener,
      Predicate<KubernetesClient> endpointSliceSupported) {
    this.connections = connections;
    this.owners = owners;
    this.resolver = resolver;
    this.opener = opener;
    this.endpointSliceSupported = endpointSliceSupported;
    this.connectionListenerDetach =
        connections.addConnectionListener(
            event -> {
              if (event.status() == Status.DISCONNECTED) {
                closeAll(event.owner(), event.context());
              }
            });
  }

  /** Production capability probe — a {@code false} selects the {@code Endpoints} watch fallback. */
  private static boolean supportsEndpointSlices(KubernetesClient client) {
    try {
      return client.supports(EndpointSlice.class);
    } catch (RuntimeException e) {
      return false;
    }
  }

  /**
   * Opens a tunnel on {@code 127.0.0.1:<localPort>} (0 = ephemeral) to the
   * target's {@code remotePort} and returns its descriptor.
   *
   * @throws IllegalArgumentException port out of range or unknown target kind
   * @throws IllegalStateException the caller has no connected session for the
   *     context, the connection is not {@code CONNECTED}, or the authorizing
   *     session was torn down / its client swapped while the open was in flight
   * @throws UnresolvableTargetException the pod/service/workload target cannot be resolved
   * @throws IOException the local listener could not be bound/opened
   */
  public TunnelDescriptor forward(
      String context,
      String targetKind,
      String namespace,
      String name,
      int localPort,
      int remotePort)
      throws IOException {
    if (localPort < 0 || localPort > 65535 || remotePort < 1 || remotePort > 65535) {
      throw new IllegalArgumentException("port out of range: localPort=" + localPort
          + " remotePort=" + remotePort);
    }
    String kind = targetKind == null ? "" : targetKind.toLowerCase(Locale.ROOT);
    if (!KIND_PODS.equals(kind) && !KIND_SERVICES.equals(kind) && !KIND_WORKLOADS.equals(kind)) {
      throw new IllegalArgumentException(
          "targetKind must be \"pods\", \"services\" or \"workloads\"");
    }
    String owner = owners.current();
    ClusterSession session =
        connections
            .session(owner, context)
            .orElseThrow(() -> new IllegalStateException("not connected: " + context));
    // Fast-fail before any API/open work: a closed session or a connection
    // mid-reconnect would bind a listener to a client about to be swapped
    // out. The post-put guard below catches the same teardown racing in
    // during the open itself.
    boolean connected =
        connections.connections().stream()
            .anyMatch(c -> context.equals(c.context()) && c.status() == Status.CONNECTED);
    if (session.isClosed() || !connected) {
      throw new IllegalStateException("not connected: " + context);
    }
    KubernetesClient client = session.client();

    String podName;
    int resolvedRemotePort;
    IntOrString targetPort = null;
    Map<String, String> podSelector = null;
    if (KIND_PODS.equals(kind)) {
      if (client.pods().inNamespace(namespace).withName(name).get() == null) {
        throw new UnresolvableTargetException(
            "pod not found: " + namespace + "/" + name);
      }
      podName = name;
      resolvedRemotePort = remotePort;
    } else if (KIND_SERVICES.equals(kind)) {
      ServiceResolution resolved = resolver.resolveService(client, namespace, name, remotePort);
      podName = resolved.pod();
      resolvedRemotePort = resolved.remotePort();
      targetPort = resolved.targetPort();
    } else {
      WorkloadResolution resolved = resolver.resolveWorkload(client, namespace, name);
      podName = resolved.pod();
      resolvedRemotePort = remotePort;
      podSelector = resolved.selector();
    }

    PodResource pod = client.pods().inNamespace(namespace).withName(podName);
    LocalPortForward forward = opener.open(pod, resolvedRemotePort, LOOPBACK, localPort);

    TunnelKey key = new TunnelKey(owner, context);
    Tunnel tunnel =
        new Tunnel(
            key, kind, namespace, name, resolvedRemotePort, podName, targetPort, podSelector,
            forward);
    Map<String, Tunnel> byKey = tunnels.computeIfAbsent(key, k -> new ConcurrentHashMap<>());
    byKey.put(tunnel.id, tunnel);
    if (destroyed.get()
        || tunnels.get(key) != byKey
        || session.isClosed()
        || session.client() != client) {
      // The authorization that let this open proceed is gone: the service is
      // shutting down, a DISCONNECTED closeAll detached this map (or already
      // ran before computeIfAbsent installed a fresh one — session.close()
      // precedes the DISCONNECTED publish, so isClosed covers that
      // ordering), or a reconnect swapped the client mid-open. Close the
      // just-bound loopback listener and fail — never return a live-looking
      // descriptor for a tunnel piping to a dead client.
      byKey.remove(tunnel.id, tunnel);
      tunnel.close(log);
      throw new IllegalStateException(
          "connection " + context + " torn down during forward");
    }
    try {
      attachWatch(tunnel, session);
    } catch (RuntimeException e) {
      // Same teardown discipline as the guard above: a tunnel whose watch
      // can't attach must not look live with silently-dead self-healing.
      byKey.remove(tunnel.id, tunnel);
      tunnel.close(log);
      throw e;
    }
    // Seed one evaluation — covers pods already unready at create and any
    // drift between resolution and informer attach. A pre-sync direct read
    // can catch endpoints mid-creation and transiently flip a healthy tunnel
    // to DEGRADED; the first real delta self-corrects. Pod tunnels attached
    // no watcher and need none.
    if (tunnel.retargeter != null) {
      enqueueRetarget(tunnel);
    }
    log.debug(
        "port-forward {} opened {}:{}/{} on 127.0.0.1:{} -> {} (backing {})",
        tunnel.id, context, namespace, name, tunnel.localPort, resolvedRemotePort, podName);
    return tunnel.descriptor();
  }

  /** Attaches the ready-pod watch for service/workload tunnels; pod tunnels get none. */
  private void attachWatch(Tunnel tunnel, ClusterSession session) {
    TunnelRetargeter watcher;
    if (KIND_SERVICES.equals(tunnel.targetKind)) {
      watcher =
          TunnelRetargeter.serviceWatch(
              session,
              tunnel.namespace,
              tunnel.name,
              endpointSliceSupported.test(session.client()),
              () -> enqueueRetarget(tunnel));
    } else if (KIND_WORKLOADS.equals(tunnel.targetKind)) {
      watcher =
          TunnelRetargeter.podSelectorWatch(
              session, tunnel.namespace, tunnel.podSelector, () -> enqueueRetarget(tunnel));
    } else {
      return;
    }
    synchronized (tunnel.retargetLock) {
      tunnel.retargeter = watcher;
      if (tunnel.closed.get()) {
        // Terminate/disconnect won the race — don't leave the watch attached.
        watcher.close();
      }
    }
  }

  /**
   * Coalesced hand-off onto the retarget executor — safe to call from the
   * informer thread (non-blocking) and idempotent under delta bursts.
   */
  private void enqueueRetarget(Tunnel tunnel) {
    if (tunnel.closed.get() || destroyed.get()) {
      return;
    }
    if (tunnel.retargetQueued.compareAndSet(false, true)) {
      try {
        retargetExecutor.execute(
            () -> {
              // Clear BEFORE evaluating so a delta landing mid-retarget
              // queues a follow-up evaluation instead of being dropped.
              tunnel.retargetQueued.set(false);
              retarget(tunnel);
            });
      } catch (RejectedExecutionException e) {
        tunnel.retargetQueued.set(false);
      }
    }
  }

  /**
   * One ready-set evaluation. The set itself is computed <em>outside</em>
   * the tunnel's lock — {@link TunnelRetargeter#readyPods()} can wait on the
   * informer's initial sync plus an API read, and terminate/list must not
   * stall behind that. Only the swap decision runs under
   * {@code retargetLock}; a set that went stale in between self-corrects on
   * the next delta. No-op while the backing pod stays ready; degrade on an
   * empty set (the bound listener is kept — a same-pod recovery needs no
   * re-open); otherwise close the old forward and re-open on the same local
   * port toward the first ready pod that resolves — for services, the first
   * that can map the tunnel's {@code targetPort} (a named port isn't
   * necessarily exposed by every pod). Every failure mode — an API error
   * during resolution, no usable pod, a failed re-open — marks the tunnel
   * degraded and re-arms a retry on a fixed delay: a retarget run always
   * leaves the tunnel healed, unchanged, or DEGRADED + re-armed, so no
   * RuntimeException may escape this method. The set is re-read fresh each
   * run, so stale picks self-correct.
   */
  private void retarget(Tunnel tunnel) {
    TunnelRetargeter watcher = tunnel.retargeter;
    if (watcher == null || tunnel.closed.get() || destroyed.get()) {
      return;
    }
    ClusterSession session =
        connections.session(tunnel.key.owner(), tunnel.key.context()).orElse(null);
    if (session == null || session.isClosed()) {
      return;
    }
    Set<String> ready;
    try {
      ready = watcher.readyPods();
    } catch (RuntimeException e) {
      // API hiccup — leave the tunnel as-is; the next delta re-evaluates.
      log.debug("retarget evaluation for {} failed", tunnel.id, e);
      return;
    }
    // The lock is held across resolution's pod reads and the re-open — a
    // bounded cost (the ready set's pod GETs plus one socket open) so that
    // terminate/closeAll can't race a mid-swap retarget into a listener leak.
    synchronized (tunnel.retargetLock) {
      if (tunnel.closed.get() || destroyed.get() || tunnel.retargeter != watcher) {
        return;
      }
      String current = tunnel.backingPod;
      boolean forwardAlive = tunnel.forward.isAlive();
      if (ready.isEmpty()) {
        if (!tunnel.degraded) {
          tunnel.degraded = true;
          tunnel.recordRetarget(current, null, "no-ready-pods");
        }
        return;
      }
      // No re-open needed when the backing pod is ready AND its forward is
      // alive — the common steady state, and the same-pod recovery path
      // (degraded with the listener still bound). A dead forward falls
      // through to a re-open even when the pod itself stayed ready.
      if (current != null && ready.contains(current) && forwardAlive) {
        if (tunnel.degraded) {
          tunnel.degraded = false;
          tunnel.recordRetarget(current, current, "recovered");
        }
        return;
      }
      // Resolution — the pick plus, for services, the pod reads a named
      // targetPort needs — gets the same catch discipline as the re-open
      // below: a RuntimeException here must degrade + re-arm, never escape.
      // An uncaught failure would kill the executor task and strand the
      // tunnel OPEN on its stale pod with self-healing silently dead.
      KubernetesClient client = session.client();
      String to;
      int remote = tunnel.remotePort;
      try {
        if (KIND_SERVICES.equals(tunnel.targetKind)) {
          ResolvedTarget target = serviceRetarget(client, tunnel, ready, current);
          if (target == null) {
            // Every ready endpoint's pod is gone or can't map the port.
            degradeAndRetry(tunnel, current, null, "no-usable-pod");
            return;
          }
          to = target.pod();
          remote = target.remotePort();
        } else {
          // Prefer staying on the current pod when it's still a valid target
          // (dead-forward reopen); otherwise the deterministic name-first pick.
          to =
              current != null && ready.contains(current)
                  ? current
                  : ready.stream().min(Comparator.naturalOrder()).orElseThrow();
        }
      } catch (RuntimeException e) {
        degradeAndRetry(tunnel, current, null, "reopen-failed");
        log.debug("port-forward {} retarget resolution failed — retrying", tunnel.id, e);
        return;
      }
      LocalPortForward old = tunnel.forward;
      try {
        old.close();
      } catch (IOException | RuntimeException e) {
        log.debug("port-forward {} pre-retarget close failed", tunnel.id, e);
      }
      LocalPortForward fresh;
      try {
        fresh =
            opener.open(
                client.pods().inNamespace(tunnel.namespace).withName(to),
                remote,
                LOOPBACK,
                tunnel.localPort);
      } catch (IOException | RuntimeException e) {
        degradeAndRetry(tunnel, current, to, "reopen-failed");
        // The old forward was already closed to free the port — the tunnel
        // has no backing pod until a retry lands.
        tunnel.backingPod = null;
        log.debug("port-forward {} retarget to {} failed — retrying", tunnel.id, to, e);
        return;
      }
      tunnel.forward = fresh;
      tunnel.remotePort = remote;
      tunnel.backingPod = to;
      tunnel.degraded = false;
      tunnel.recordRetarget(current, to, "ready-set-changed");
      log.debug("port-forward {} retargeted {} -> {} on 127.0.0.1:{}",
          tunnel.id, current, to, tunnel.localPort);
    }
  }

  /**
   * Picks a service tunnel's next backing pod and its resolved remote port.
   * Candidates are tried in deterministic order — the still-ready current pod
   * first (a dead-forward reopen shouldn't hop pods), then the ready set
   * name-first — skipping pods that are gone (the endpoint outlived its pod)
   * or can't map the tunnel's {@code targetPort}: a <em>named</em> targetPort
   * resolves per pod, and a ready endpoint whose pod doesn't declare it is
   * not a usable target. {@code null} when no ready endpoint resolves.
   */
  private static ResolvedTarget serviceRetarget(
      KubernetesClient client, Tunnel tunnel, Set<String> ready, String current) {
    List<String> candidates = new ArrayList<>(ready.size());
    if (current != null && ready.contains(current)) {
      candidates.add(current);
    }
    ready.stream()
        .sorted()
        .filter(pod -> !pod.equals(current))
        .forEach(candidates::add);
    for (String candidate : candidates) {
      Pod pod = client.pods().inNamespace(tunnel.namespace).withName(candidate).get();
      if (pod == null) {
        continue; // the ready endpoint outlived its pod — try the next one
      }
      int remote;
      try {
        remote = ServiceTargetResolver.containerPort(tunnel.name, pod, tunnel.targetPort);
      } catch (UnresolvableTargetException e) {
        continue; // can't map the (named) targetPort — try the next ready pod
      }
      return new ResolvedTarget(candidate, remote);
    }
    return null;
  }

  /**
   * Leaves a failed retarget in a defined state: the transition into failure
   * is recorded once per episode (a persistently failing run shouldn't churn
   * the bounded history on every retry), the tunnel is marked degraded, and
   * a retry is armed — the next run re-reads the ready set, so a stale pick
   * self-corrects. Caller must hold the tunnel's {@code retargetLock}.
   */
  private void degradeAndRetry(Tunnel tunnel, String fromPod, String toPod, String reason) {
    if (!tunnel.degraded) {
      tunnel.recordRetarget(fromPod, toPod, reason);
    }
    tunnel.degraded = true;
    scheduleRetry(tunnel);
  }

  /** Re-arms a failed retarget — the run re-reads the ready set, so it can't livelock a stale pick. */
  private void scheduleRetry(Tunnel tunnel) {
    try {
      retargetExecutor.schedule(() -> retarget(tunnel), RETARGET_RETRY_MS, TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException e) {
      // Service is draining — closeAll owns the tunnel from here.
    }
  }

  /** Live tunnels for the caller's {@code (owner, context)}, creation order. */
  public List<TunnelDescriptor> list(String context) {
    Map<String, Tunnel> byKey = tunnels.get(new TunnelKey(owners.current(), context));
    if (byKey == null) {
      return List.of();
    }
    return byKey.values().stream()
        .map(Tunnel::descriptor)
        .sorted(
            Comparator.comparing(TunnelDescriptor::createdAt)
                .thenComparing(TunnelDescriptor::id))
        .toList();
  }

  /** Terminates one tracked tunnel. {@code false} when the id is unknown. */
  public boolean terminate(String context, String tunnelId) {
    Map<String, Tunnel> byKey = tunnels.get(new TunnelKey(owners.current(), context));
    if (byKey == null) {
      return false;
    }
    Tunnel tunnel = byKey.remove(tunnelId);
    if (tunnel == null) {
      return false;
    }
    tunnel.close(log);
    return true;
  }

  /** Closes every tunnel tracked for an {@code (owner, context)} pair. */
  private void closeAll(String owner, String context) {
    Map<String, Tunnel> byKey = tunnels.remove(new TunnelKey(owner, context));
    if (byKey != null) {
      byKey.values().forEach(t -> t.close(log));
    }
  }

  @Override
  public void destroy() {
    // Flag first: an in-flight forward's post-put guard then rejects its
    // tunnel instead of leaking a listener past the drain below.
    destroyed.set(true);
    connectionListenerDetach.run();
    for (TunnelKey key : List.copyOf(tunnels.keySet())) {
      closeAll(key.owner(), key.context());
    }
    // Any map a racing forward installed after its key's closeAll is already
    // empty — its put was rejected by the guard — so this only drops husks.
    tunnels.clear();
    retargetExecutor.shutdownNow();
  }
}
