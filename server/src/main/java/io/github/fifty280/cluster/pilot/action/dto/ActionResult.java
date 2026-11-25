package io.github.fifty280.cluster.pilot.action.dto;

/**
 * REQ-010.1 — outcome of a mutating quick action: the {@code success |
 * error(status, message)} union returned by every action endpoint.
 *
 * <p>{@code success} results carry HTTP-200 {@code status} and a human
 * summary. {@code error} results carry the API server's status code (e.g.
 * 403 for an RBAC denial) and its message <em>verbatim</em> — errors are
 * surfaced, never swallowed.
 */
public record ActionResult(
    String action,
    String kind,
    String namespace,
    String name,
    boolean success,
    int status,
    String message) {

  public static ActionResult success(
      String action, String kind, String namespace, String name, String message) {
    return new ActionResult(action, kind, namespace, name, true, 200, message);
  }

  public static ActionResult error(
      String action, String kind, String namespace, String name, int status, String message) {
    return new ActionResult(action, kind, namespace, name, false, status, message);
  }
}
