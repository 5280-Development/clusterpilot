package io.github.fifty280.cluster.pilot.watch;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.model.ClusterConnection.Status;
import io.github.fifty280.cluster.pilot.cluster.model.ConnectionEvent;
import io.github.fifty280.cluster.pilot.resource.KindRegistry;
import io.github.fifty280.cluster.pilot.watch.WsFrames.Subscription;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

/**
 * REQ-003.2 — producer side of the {@code /ws} channels: translates
 * {@code ClusterSession} informer deltas into {@code resource-delta} frames
 * and {@code ConnectionEvent}s into {@code connection-status} frames, and
 * pushes them through {@link WatchHub#sendToSubscribers}.
 *
 * <p>Delta listeners are demand-driven: the first WS subscriber <i>of a
 * given owner</i> for a {@code (context, kind)} pair attaches one listener
 * to that owner's session; the last unsubscribe detaches it via the
 * {@code Runnable} handle returned by {@link ClusterSession#addDeltaListener}.
 * Reference counting collapses subscriptions that differ only in their
 * namespace filter.
 *
 * <p><b>Owner scoping (REQ-003.3/REQ-014.6).</b> Registrations are keyed by
 * {@code (owner, context, kind)} and session lookups go through
 * {@link ClusterConnectionManager#session(String, String)}, so two users
 * with same-named contexts get independent delta pipelines fed by their own
 * connections. Every frame — deltas and connection-status events — is
 * emitted through the hub's owner-scoped fan-out, reaching only the
 * producing owner's sessions.
 *
 * <p>Reattach on cluster lifecycle: listeners registered on a session survive
 * informer resyncs ({@code attachClient}), but an explicit
 * disconnect→connect creates a new {@link ClusterSession}. On
 * {@code CONNECTED} the bridge re-attaches any wanted listener whose session
 * reference went stale; on {@code DISCONNECTED} it drops references to
 * sessions the manager no longer holds.
 *
 * <p>Fan-out is non-blocking on caller threads (informers + lifecycle
 * monitors) — {@code sendToSubscribers} enqueues onto the hub's fan-out
 * thread.
 */
@Component
public class InformerDeltaBridge implements DisposableBean {

  private static final Logger log = LoggerFactory.getLogger(InformerDeltaBridge.class);

  private record KindKey(String owner, String context, String kind) {}

  /** One demand-tracked delta listener for an (owner, context, kind) triple. */
  private static final class KindRegistration {
    int subscribers;
    ClusterSession session; // session the detach handle belongs to
    Runnable detach;
  }

  private final ClusterConnectionManager connections;
  private final WatchHub hub;
  private final KindRegistry kinds;
  private final Runnable connectionListenerDetach;
  private final Map<KindKey, KindRegistration> registrations = new ConcurrentHashMap<>();
  private final Object lock = new Object();

  public InformerDeltaBridge(
      ClusterConnectionManager connections, WatchHub hub, KindRegistry kinds) {
    this.connections = connections;
    this.hub = hub;
    this.kinds = kinds;
    this.connectionListenerDetach =
        connections.addConnectionListener(this::onConnectionEvent);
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

  // ---- subscription demand ---------------------------------------------------

  private void retain(String owner, Subscription subscription) {
    KindKey key = resourceKey(owner, subscription);
    if (key == null) {
      return; // not a kind-scoped resources subscription
    }
    synchronized (lock) {
      KindRegistration reg =
          registrations.computeIfAbsent(key, k -> new KindRegistration());
      reg.subscribers++;
      if (reg.detach == null) {
        attach(key, reg);
      }
    }
  }

  private void release(String owner, Subscription subscription) {
    KindKey key = resourceKey(owner, subscription);
    if (key == null) {
      return;
    }
    synchronized (lock) {
      KindRegistration reg = registrations.get(key);
      if (reg == null) {
        return;
      }
      if (--reg.subscribers <= 0) {
        detachQuietly(reg);
        registrations.remove(key);
      }
    }
  }

  private static KindKey resourceKey(String owner, Subscription subscription) {
    if (!WsFrames.CHANNEL_RESOURCES.equals(subscription.channel())
        || subscription.context() == null
        || subscription.kind() == null) {
      return null;
    }
    return new KindKey(owner, subscription.context(), subscription.kind().toLowerCase());
  }

  private void attach(KindKey key, KindRegistration reg) {
    Optional<ClusterSession> session = connections.session(key.owner(), key.context());
    if (session.isEmpty()) {
      return; // listener attaches when a CONNECTED event supplies a session
    }
    ClusterSession target = session.get();
    Runnable detach =
        target.addDeltaListener(
            key.kind(),
            delta ->
                hub.sendToSubscribers(
                    WsFrames.CHANNEL_RESOURCES,
                    WsFrames.resourceDelta(
                        key.context(),
                        delta,
                        kinds
                            .row(key.context(), key.kind(), delta.payload())
                            .orElse(null)),
                    key.owner()));
    reg.session = target;
    reg.detach = detach;
    // Demand-start the informer for registered kinds — deltas flow only while
    // an informer runs (the KindRegistry supplies the kind → Class resolution
    // per ClusterSession's contract; the def routes dynamic kinds through
    // their RDC informer). Unregistered kinds keep listener-only
    // registrations.
    kinds
        .resolve(key.kind())
        .ifPresent(
            def -> {
              try {
                def.informer(target);
              } catch (RuntimeException e) {
                log.debug(
                    "informer start failed for {} on {}", key.kind(), key.context(), e);
              }
            });
    log.debug("delta listener attached for {} on {}", key.kind(), key.context());
  }

  private static void detachQuietly(KindRegistration reg) {
    if (reg.detach != null) {
      try {
        reg.detach.run();
      } catch (RuntimeException e) {
        log.debug("delta listener detach failed", e);
      }
      reg.detach = null;
      reg.session = null;
    }
  }

  // ---- connection lifecycle ---------------------------------------------------

  private void onConnectionEvent(ConnectionEvent event) {
    synchronized (lock) {
      if (event.status() == Status.CONNECTED) {
        // A new session object may have replaced the one a registration was
        // attached to (explicit disconnect→connect). Re-attach where stale.
        Optional<ClusterSession> current =
            connections.session(event.owner(), event.context());
        for (Map.Entry<KindKey, KindRegistration> e : registrations.entrySet()) {
          if (!e.getKey().owner().equals(event.owner())
              || !e.getKey().context().equals(event.context())) {
            continue;
          }
          KindRegistration reg = e.getValue();
          if (current.isPresent() && reg.session != current.get()) {
            detachQuietly(reg);
            attach(e.getKey(), reg);
          }
        }
      } else if (event.status() == Status.DISCONNECTED
          && connections.session(event.owner(), event.context()).isEmpty()) {
        // Explicit disconnect — the session is gone for good; drop stale
        // handles (a lost-contact DISCONNECTED keeps its session, whose
        // listeners survive the informer resync on reconnect).
        for (Map.Entry<KindKey, KindRegistration> e : registrations.entrySet()) {
          if (e.getKey().owner().equals(event.owner())
              && e.getKey().context().equals(event.context())) {
            e.getValue().detach = null;
            e.getValue().session = null;
          }
        }
      }
    }
    hub.sendToSubscribers(
        WsFrames.CHANNEL_CONNECTION_STATUS, WsFrames.connectionStatus(event), event.owner());
  }

  // ---- diagnostics/teardown ---------------------------------------------------

  /** Live kind registrations — asserted by tests after unsubscribe cleanup. */
  int kindListenerCount() {
    return registrations.size();
  }

  @Override
  public void destroy() {
    connectionListenerDetach.run();
    synchronized (lock) {
      registrations.values().forEach(InformerDeltaBridge::detachQuietly);
      registrations.clear();
    }
  }
}
