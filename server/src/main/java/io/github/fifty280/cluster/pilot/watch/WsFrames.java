package io.github.fifty280.cluster.pilot.watch;

import io.github.fifty280.cluster.pilot.cluster.model.ConnectionEvent;
import io.github.fifty280.cluster.pilot.cluster.model.ResourceDelta;
import io.github.fifty280.cluster.pilot.resource.dto.TableModel;
import io.fabric8.kubernetes.api.model.HasMetadata;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * REQ-003.1 — the `/ws` wire protocol: plain JSON frames (no STOMP) of the
 * shape {@code {type, channel, context, namespace, kind, payload}}.
 *
 * <p>Frame types: {@code resource-delta} (informer add/update/delete),
 * {@code connection-status} (cluster lifecycle transitions), {@code log}
 * (log-stream lines), {@code exec} (exec-terminal byte/notice frames —
 * REQ-102.2), {@code attach} (attach-stream byte/notice frames —
 * REQ-903.1), {@code subscribed} (subscription ack), {@code error}
 * (rejected control message).
 *
 * <p>Channels: {@code resources}, {@code connection-status}, {@code logs},
 * {@code exec}, {@code attach}. The client→server control messages are
 * {@code subscribe}/{@code unsubscribe} carrying a {@link Subscription}
 * filter — unset fields are wildcards, so {@code
 * {channel:"resources",context:"ctx",kind:"pods"}} receives deltas for
 * pods in every namespace of {@code ctx}. Channel-specific client→server
 * traffic (exec stdin {@code exec-input}, TTY {@code exec-resize}, attach
 * stdin {@code attach-input}) rides non-control message types dispatched
 * to {@code ClientMessageHandler} beans.
 */
public final class WsFrames {

  private WsFrames() {}

  // ---- frame types (server → client) --------------------------------------
  public static final String TYPE_RESOURCE_DELTA = "resource-delta";
  public static final String TYPE_CONNECTION_STATUS = "connection-status";
  public static final String TYPE_LOG = "log";
  /** Exec terminal byte/notice frames (REQ-102.2). */
  public static final String TYPE_EXEC = "exec";
  /** Attach stream byte/notice frames (REQ-903.1). */
  public static final String TYPE_ATTACH = "attach";
  public static final String TYPE_SUBSCRIBED = "subscribed";
  public static final String TYPE_ERROR = "error";

  // ---- channels ------------------------------------------------------------
  public static final String CHANNEL_RESOURCES = "resources";
  public static final String CHANNEL_CONNECTION_STATUS = "connection-status";
  /** Reserved for IMPL-log-streaming (REQ-009). */
  public static final String CHANNEL_LOGS = "logs";
  /** Interactive pod-exec terminal (REQ-102.2). */
  public static final String CHANNEL_EXEC = "exec";
  /** Pod-attach stream (REQ-903.1). */
  public static final String CHANNEL_ATTACH = "attach";

  // ---- control message types (client → server) -----------------------------
  public static final String MSG_SUBSCRIBE = "subscribe";
  public static final String MSG_UNSUBSCRIBE = "unsubscribe";
  /** Exec stdin bytes — {@code params.data} carries base64 (REQ-102.2). */
  public static final String MSG_EXEC_INPUT = "exec-input";
  /** Exec TTY resize — {@code params.cols}/{@code params.rows} (REQ-102.2). */
  public static final String MSG_EXEC_RESIZE = "exec-resize";
  /** Attach stdin bytes — {@code params.data} carries base64 (REQ-903.1). */
  public static final String MSG_ATTACH_INPUT = "attach-input";

  /** One outbound frame. Null fields serialize as JSON null. */
  public record Frame(
      String type,
      String channel,
      String context,
      String namespace,
      String kind,
      Object payload) {}

  /**
   * Client→server control message. {@code type} is {@code subscribe} or
   * {@code unsubscribe}; the remaining fields name the channel filter.
   * {@code params} carries channel-specific criteria (e.g. log-stream
   * filters for IMPL-log-streaming — a filter change is a new subscribe).
   */
  public record ClientMessage(
      String type,
      String channel,
      String context,
      String namespace,
      String kind,
      Map<String, Object> params) {

    Subscription toSubscription() {
      return new Subscription(channel, context, namespace, kind, params);
    }
  }

  /**
   * A session's channel filter and the index key for fan-out bookkeeping.
   * Equality is exact — two subscriptions differing only in {@code params}
   * (e.g. different log filters) are distinct subscriptions.
   */
  public record Subscription(
      String channel,
      String context,
      String namespace,
      String kind,
      Map<String, Object> params) {

    /**
     * Wildcard matching against an outbound frame: every non-null field of
     * this subscription must equal the frame's field. {@code params} is a
     * producer-side concern and plays no role in frame matching — a channel
     * that routes on a params field ({@code exec} routes on {@code
     * params.pod}) must normalize it into a matched field at subscribe
     * time ({@code WatchHub} copies {@code params.pod} into {@code kind}).
     */
    public boolean matches(Frame frame) {
      return Objects.equals(channel, frame.channel())
          && fieldMatches(context, frame.context())
          && fieldMatches(namespace, frame.namespace())
          && fieldMatches(kind, frame.kind());
    }

    private static boolean fieldMatches(String filter, String value) {
      return filter == null || filter.equals(value);
    }
  }

  /**
   * Payload of a {@code resource-delta} frame. {@code row} is the same
   * normalized {@link TableModel.Row} the REST table returns, so watch deltas
   * patch UI table rows in place without kind-specific client code — null for
   * kinds outside the {@code KindRegistry}.
   */
  public record DeltaPayload(
      String action, // "add" | "update" | "delete"
      String name,
      String uid,
      HasMetadata resource,
      TableModel.Row row) {}

  /** Payload of a {@code connection-status} frame. */
  public record StatusPayload(String status, String detail, Instant occurredAt) {}

  /** Informer delta → {@code resource-delta} frame. */
  public static Frame resourceDelta(String context, ResourceDelta delta, TableModel.Row row) {
    String action =
        switch (delta.type()) {
          case ADD -> "add";
          case UPDATE -> "update";
          case DELETE -> "delete";
        };
    return new Frame(
        TYPE_RESOURCE_DELTA,
        CHANNEL_RESOURCES,
        context,
        delta.namespace(),
        delta.kind(),
        new DeltaPayload(action, delta.name(), delta.uid(), delta.payload(), row));
  }

  /** Connection transition → {@code connection-status} frame. */
  public static Frame connectionStatus(ConnectionEvent event) {
    return new Frame(
        TYPE_CONNECTION_STATUS,
        CHANNEL_CONNECTION_STATUS,
        event.context(),
        null,
        null,
        new StatusPayload(
            event.status().name(), event.detail(), event.occurredAt()));
  }

  /** Log line → {@code log} frame (IMPL-log-streaming fills in the payload). */
  public static Frame log(String context, String namespace, String pod, Object payload) {
    return new Frame(TYPE_LOG, CHANNEL_LOGS, context, namespace, pod, payload);
  }

  /**
   * Exec stream chunk → {@code exec} frame (REQ-102.2). {@code pod} rides the
   * frame's {@code kind} slot (same convention as {@link #log}); the payload
   * is the {@code ExecFrame} DTO defined by IMPL-exec-service — typed
   * {@code Object} here until that task lands. Subscriptions name the pod in
   * {@code params.pod}; {@code WatchHub} normalizes it into {@code kind} at
   * subscribe, so this frame reaches only the session(s) subscribed to that
   * pod — never a same-owner sibling exec in the same namespace.
   */
  public static Frame exec(String context, String namespace, String pod, Object payload) {
    return new Frame(TYPE_EXEC, CHANNEL_EXEC, context, namespace, pod, payload);
  }

  /**
   * Attach stream chunk → {@code attach} frame (REQ-903.1). Same routing
   * convention as {@link #exec}: the pod rides the frame's {@code kind}
   * slot and subscriptions name it in {@code params.pod}, which {@code
   * WatchHub} normalizes into {@code kind} at subscribe.
   */
  public static Frame attach(String context, String namespace, String pod, Object payload) {
    return new Frame(TYPE_ATTACH, CHANNEL_ATTACH, context, namespace, pod, payload);
  }

  /** Subscription ack — echoes the registered filter. */
  public static Frame subscribed(Subscription subscription) {
    return new Frame(
        TYPE_SUBSCRIBED,
        subscription.channel(),
        subscription.context(),
        subscription.namespace(),
        subscription.kind(),
        null);
  }

  /** Rejected control message. */
  public static Frame error(String message) {
    return new Frame(TYPE_ERROR, null, null, null, null, Map.of("message", message));
  }
}
