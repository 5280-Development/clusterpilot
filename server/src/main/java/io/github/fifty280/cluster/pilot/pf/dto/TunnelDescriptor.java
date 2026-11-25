package io.github.fifty280.cluster.pilot.pf.dto;

import java.time.Instant;
import java.util.List;

/**
 * REQ-101.3-facing DTO describing one live port-forward tunnel, surfaced by
 * the port-forward REST endpoints.
 *
 * @param id tunnel identifier assigned at create time
 * @param context kubeconfig context the tunnel is opened through
 * @param targetKind {@code "pods"}, {@code "services"} or {@code "workloads"}
 *     — what was targeted
 * @param namespace target resource namespace
 * @param name target resource name (pod, service or workload)
 * @param localPort bound local port on {@code 127.0.0.1} (the actual bound
 *     port — a request for port 0 reports the ephemeral pick). A service /
 *     workload tunnel keeps this port across retargets: the listener identity
 *     the client connected to never changes.
 * @param remotePort remote port the tunnel currently forwards to (the pod's
 *     containerPort — for service targets, the resolved targetPort; may
 *     change when a retarget lands on a pod exposing the named port
 *     differently)
 * @param state tunnel lifecycle state — {@code DEGRADED} while self-healing
 *     can't currently reach a usable backing pod: no ready endpoints (the
 *     bound listener is kept), no ready pod able to resolve the target, or a
 *     failed re-open being retried (in that gap the listener is unbound
 *     until the retry lands). A still-tracked tunnel whose forward died also
 *     reports {@code DEGRADED} — it recovers on the next endpoint delta.
 * @param createdAt when the tunnel was opened
 * @param backingPod the pod the underlying forward currently pipes to
 *     (REQ-207.2) — {@code null} only between a failed retarget open and its
 *     retry
 * @param retargets bounded self-healing history (REQ-207.2), oldest-first —
 *     empty for pod-targeted tunnels, which never retarget
 */
public record TunnelDescriptor(
    String id,
    String context,
    String targetKind,
    String namespace,
    String name,
    int localPort,
    int remotePort,
    State state,
    Instant createdAt,
    String backingPod,
    List<RetargetEvent> retargets) {

  /** Tunnel lifecycle states. */
  public enum State {
    OPEN,
    DEGRADED,
    CLOSED
  }

  /**
   * One self-healing event (REQ-207.2): {@code fromPod}/{@code toPod} are the
   * backing pods before/after the event — {@code null} {@code toPod} marks a
   * degrade with no ready replacement. {@code reason} is a machine-readable
   * tag: {@code "ready-set-changed"}, {@code "no-ready-pods"},
   * {@code "no-usable-pod"} (ready endpoints exist but none resolves to a
   * pod that can map the target), {@code "recovered"} or
   * {@code "reopen-failed"}.
   */
  public record RetargetEvent(Instant timestamp, String fromPod, String toPod, String reason) {}
}
