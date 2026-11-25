package io.github.fifty280.cluster.pilot.metrics.prometheus;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.metrics.prometheus.PrometheusDiscovery.ServiceEndpoint;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

/**
 * REQ-401.1 + REQ-401.2 — per-connection Prometheus endpoint resolution:
 * per-context {@code clusterpilot.prometheus.urls.<context>} override &gt;
 * auto-detected in-cluster service ({@link PrometheusDiscovery}) &gt;
 * absent.
 *
 * <p>Lifecycle mirrors {@link io.github.fifty280.cluster.pilot.metrics.MetricsService}'s probe:
 * a {@link Resolved} result is cached per {@link ClusterSession} in a
 * synchronized {@link WeakHashMap} (dies with the session); negative results
 * — absent detection <em>and</em> unreachable overrides — are never cached,
 * so a Prometheus that appears or recovers is picked up on the next call.
 *
 * <p><b>REQ-404 credential boundary:</b> a detected endpoint is queried via
 * the API-server service-proxy path
 * ({@code /api/v1/namespaces/{ns}/services/{name}:{port}/proxy/…}) on the
 * session client's HTTP stack — only the session's own API-server auth
 * headers ride along. An override URL is an operator-configured external
 * address: it is probed (and later queried) with a bare JDK {@link HttpClient}
 * that carries <em>no</em> Kubernetes credentials — session bearer tokens
 * must never be sent to non-API-server hosts.
 *
 * <p>A configured-but-unreachable override is surfaced as
 * {@link OverrideUnreachable} — never a silent fallback to the auto-detected
 * address (REQ-401.2 Fail leg).
 */
@Service
@EnableConfigurationProperties(PrometheusProperties.class)
public class PrometheusEndpointResolver {

  /** Deadline for one override reachability probe. */
  private static final Duration OVERRIDE_TIMEOUT = Duration.ofSeconds(3);

  private final ClusterConnectionManager connections;
  private final PrometheusProperties properties;
  private final PrometheusDiscovery discovery;

  /**
   * Bare HTTP client for override endpoints only — no Kubernetes auth, TLS
   * material, or interceptors. The session client's stack is exclusively for
   * the API-server service-proxy path (REQ-404).
   */
  private final HttpClient externalHttp =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

  /** Cached positive resolutions per session — same lifecycle as detection. */
  private final Map<ClusterSession, Resolution.Resolved> resolved =
      Collections.synchronizedMap(new WeakHashMap<>());

  public PrometheusEndpointResolver(
      ClusterConnectionManager connections,
      PrometheusProperties properties,
      PrometheusDiscovery discovery) {
    this.connections = connections;
    this.properties = properties;
    this.discovery = discovery;
  }

  /**
   * The resolved Prometheus endpoint for {@code context}: the configured
   * override when set (probed for reachability), else the auto-detected
   * in-cluster service, else absent.
   *
   * @throws UnknownConnectionException no managed connection for the context
   */
  public Resolution resolve(String context) {
    ClusterSession session =
        connections
            .session(context)
            .orElseThrow(() -> new UnknownConnectionException(context));
    Resolution.Resolved cached = resolved.get(session);
    if (cached != null) {
      return cached;
    }
    // Outside the map's monitor — a slow override/detect probe must not
    // serialize other sessions' lookups.
    Resolution result =
        properties
            .urlFor(context)
            .map(this::resolveOverride)
            .orElseGet(() -> resolveDetected(session));
    if (result instanceof Resolution.Resolved ok) {
      resolved.put(session, ok);
    }
    return result;
  }

  /**
   * Override configured: probe {@code {url}/-/healthy} on the bare external
   * client. As with {@link ClusterSession#probe}, <em>any</em> HTTP response
   * proves the address is alive; only I/O failure, timeout, or an invalid URL
   * is "unreachable".
   */
  private Resolution resolveOverride(String configured) {
    URI url;
    try {
      url = URI.create(configured.trim());
      if (!url.isAbsolute() || url.getHost() == null) {
        return new Resolution.OverrideUnreachable(
            configured, "not an absolute URL with a host: " + configured);
      }
    } catch (IllegalArgumentException e) {
      return new Resolution.OverrideUnreachable(configured, "invalid URL: " + e.getMessage());
    }
    try {
      HttpRequest probe =
          HttpRequest.newBuilder(url.resolve("/-/healthy"))
              .timeout(OVERRIDE_TIMEOUT)
              .GET()
              .build();
      externalHttp.send(probe, HttpResponse.BodyHandlers.discarding());
      return new Resolution.Resolved(new Endpoint.External(url));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new Resolution.OverrideUnreachable(
          configured, "override reachability probe interrupted");
    } catch (Exception e) {
      return new Resolution.OverrideUnreachable(configured, "unreachable: " + e);
    }
  }

  private Resolution resolveDetected(ClusterSession session) {
    return discovery
        .detect(session)
        .<Resolution>map(endpoint -> new Resolution.Resolved(new Endpoint.InCluster(endpoint)))
        .orElseGet(
            () ->
                new Resolution.Absent(
                    "no Prometheus service in the bounded candidate set"
                        + " (names prometheus-server/prometheus/"
                        + "kube-prometheus-stack-prometheus under monitoring/prometheus/default)"));
  }

  /**
   * A usable Prometheus endpoint — how PromQL GETs reach it.
   * {@link #baseUrl(KubernetesClient)} yields the URL prefix to which query
   * paths (e.g. {@code /api/v1/query?…}) append.
   */
  public sealed interface Endpoint {

    /** URL prefix for Prometheus HTTP API GETs for this endpoint. */
    String baseUrl(KubernetesClient client);

    /**
     * In-cluster service reached through the API-server service-proxy —
     * requests ride the session client's HTTP stack to the API server, so no
     * credential material crosses the wire beyond its normal auth headers.
     */
    record InCluster(ServiceEndpoint service) implements Endpoint {
      @Override
      public String baseUrl(KubernetesClient client) {
        return client.getConfiguration().getMasterUrl() + service.proxyPath();
      }
    }

    /**
     * Operator-configured external base URL
     * ({@code clusterpilot.prometheus.urls.<context>}). Probed and queried with a
     * bare HTTP client — never the session client's authenticated stack.
     */
    record External(URI url) implements Endpoint {
      @Override
      public String baseUrl(KubernetesClient client) {
        String u = url.toString();
        return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
      }
    }
  }

  /** The outcome of resolving a connection's Prometheus endpoint. */
  public sealed interface Resolution {

    /** An endpoint resolved — override or detected. */
    record Resolved(Endpoint endpoint) implements Resolution {}

    /** No override configured and nothing detected — report unavailability. */
    record Absent(String reason) implements Resolution {}

    /**
     * An override is configured but unreachable (or malformed). Explicit —
     * resolving must never silently fall back to the auto-detected address.
     */
    record OverrideUnreachable(String url, String reason) implements Resolution {}
  }
}
