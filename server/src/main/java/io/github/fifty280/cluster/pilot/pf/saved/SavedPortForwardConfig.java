package io.github.fifty280.cluster.pilot.pf.saved;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * REQ-206.1 — one saved port-forward configuration: a named, reusable
 * description of a tunnel target the user can re-open later (ConOps §3.4).
 *
 * <p>Records carry <b>no credential material</b> — only the target
 * coordinates ({@code context} names the kubeconfig context the tunnel would
 * be opened through). The record is keyed by {@code (owner, name)} in the
 * store; the {@code context} is data, not a key, so a saved config survives
 * the lifecycle of the connection it names.
 *
 * @param name user-chosen label; unique per owner, and constrained to a
 *     single URL path segment ({@link #NAME_PATTERN}) because the REST
 *     surface addresses configs as {@code /api/portforwards/saved/{name}} —
 *     a name that cannot survive that addressing could never be read,
 *     deleted, or launched again
 * @param context kubeconfig context the tunnel targets
 * @param kind what {@code target} names — a pod, a service, or a workload
 *     (deployment/statefulset/… resolved at open time)
 * @param namespace target resource namespace
 * @param target target resource name (pod, service, or workload name)
 * @param remotePort remote port the tunnel forwards to (1–65535)
 * @param localPort preferred loopback port, or {@code null} for an ephemeral
 *     pick at open time (0–65535 when present)
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SavedPortForwardConfig(
    String name,
    String context,
    Kind kind,
    String namespace,
    String target,
    int remotePort,
    Integer localPort) {

  /** What {@link #target} names (ConOps §3.4); serialized lowercase in JSON. */
  public enum Kind {
    POD,
    SERVICE,
    WORKLOAD;

    @JsonValue
    public String json() {
      return name().toLowerCase(Locale.ROOT);
    }

    @JsonCreator
    public static Kind fromJson(String value) {
      if (value == null) {
        return null;
      }
      return switch (value.toLowerCase(Locale.ROOT)) {
        case "pod" -> POD;
        case "service" -> SERVICE;
        case "workload" -> WORKLOAD;
        default -> throw new IllegalArgumentException("unknown port-forward kind: " + value);
      };
    }
  }

  /**
   * Legal {@code name} characters. The name doubles as the
   * {@code /api/portforwards/saved/{name}} path segment, so it must survive
   * being addressed back: a leading alphanumeric (which also excludes the
   * {@code "."}/{@code ".."} segments connectors normalize away) followed by
   * letters, digits, {@code .}, {@code _}, {@code -}, or interior spaces —
   * {@code /}, {@code \\}, {@code %}, {@code ?}, and {@code #} can never be
   * addressed ({@code %2F} dies to Tomcat's encoded-slash guard) and are
   * rejected up front instead of persisting an unreachable record.
   */
  static final Pattern NAME_PATTERN =
      Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9._ -]*[A-Za-z0-9._-])?");

  /** Validation surface: rejects blank/URL-hostile coordinates and out-of-range ports. */
  public SavedPortForwardConfig {
    if (name == null || name.isBlank()) {
      throw new IllegalArgumentException("name must not be blank");
    }
    if (!NAME_PATTERN.matcher(name).matches()) {
      throw new IllegalArgumentException(
          "name must match " + NAME_PATTERN.pattern() + " (it is addressed via /{name}): " + name);
    }
    if (context == null || context.isBlank()) {
      throw new IllegalArgumentException("context must not be blank");
    }
    if (kind == null) {
      throw new IllegalArgumentException("kind must not be null");
    }
    if (namespace == null || namespace.isBlank()) {
      throw new IllegalArgumentException("namespace must not be blank");
    }
    if (target == null || target.isBlank()) {
      throw new IllegalArgumentException("target must not be blank");
    }
    if (remotePort < 1 || remotePort > 65535) {
      throw new IllegalArgumentException("remotePort out of range: " + remotePort);
    }
    if (localPort != null && (localPort < 0 || localPort > 65535)) {
      throw new IllegalArgumentException("localPort out of range: " + localPort);
    }
  }
}
