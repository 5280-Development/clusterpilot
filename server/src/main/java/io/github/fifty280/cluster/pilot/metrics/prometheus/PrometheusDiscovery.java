package io.github.fifty280.cluster.pilot.metrics.prometheus;

import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServicePort;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.http.HttpRequest;
import io.fabric8.kubernetes.client.http.HttpResponse;
import io.fabric8.kubernetes.client.utils.Serialization;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * REQ-401.1 — bounded in-cluster Prometheus detection. Mirrors the
 * {@link io.github.fifty280.cluster.pilot.metrics.MetricsService} availability lifecycle verbatim:
 *
 * <ul>
 *   <li>lazy one-shot probe per connected {@link ClusterSession} on first
 *       resolve;
 *   <li>a <em>positive</em> result cached in a {@code synchronized
 *       WeakHashMap} keyed on the session — the entry dies when the
 *       connection manager drops the session;
 *   <li>a negative result never cached: the session survives reconnects and
 *       Prometheus may be installed later, so every call re-probes;
 *   <li>a bounded timeout per service GET so detection can never hang a
 *       listing (worst case is {@code names × namespaces × PROBE_TIMEOUT}
 *       against a catatonic API server — bounded, not hung).
 * </ul>
 *
 * <p>The candidate set is bounded by ConOps §4: names
 * {@code prometheus-server}, {@code prometheus},
 * {@code kube-prometheus-stack-prometheus} under namespaces
 * {@code monitoring}, {@code prometheus}, {@code default} — 9 candidate GETs
 * at most, first match wins (names are outermost: a well-known release name
 * in any candidate namespace beats a generic one).
 */
@Component
public class PrometheusDiscovery {

  private static final Logger log = LoggerFactory.getLogger(PrometheusDiscovery.class);

  /** Deadline for one candidate service GET. */
  private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(3);

  /** Common in-cluster Prometheus service names, in match priority order. */
  private static final List<String> CANDIDATE_NAMES =
      List.of("prometheus-server", "prometheus", "kube-prometheus-stack-prometheus");

  /** Common Prometheus namespaces, in match priority order within a name. */
  private static final List<String> CANDIDATE_NAMESPACES =
      List.of("monitoring", "prometheus", "default");

  /**
   * Endpoint descriptor for a detected in-cluster Prometheus:
   * {@code {namespace, serviceName, port}} (ConOps §4).
   */
  public record ServiceEndpoint(String namespace, String serviceName, int port) {

    /**
     * API-server service-proxy base path for this endpoint —
     * {@code api/v1/namespaces/{ns}/services/{name}:{port}/proxy} (no leading
     * slash; it appends to the client config's trailing-slash master URL).
     * PromQL GETs through this path carry only the session client's own auth
     * headers — no credential material crosses outside the API server
     * (REQ-404 boundary).
     */
    public String proxyPath() {
      return "api/v1/namespaces/"
          + urlEncode(namespace)
          + "/services/"
          + urlEncode(serviceName)
          + ":"
          + port
          + "/proxy";
    }
  }

  /**
   * Cached <em>positive</em> detection per live session — see
   * {@link io.github.fifty280.cluster.pilot.metrics.MetricsService#availability}: weak keys so
   * the entry is collected once the connection manager drops the session;
   * negative results are never stored so a later-installed Prometheus is
   * found on the next probe.
   */
  private final Map<ClusterSession, ServiceEndpoint> detected =
      Collections.synchronizedMap(new WeakHashMap<>());

  /**
   * Detects in-cluster Prometheus for {@code session}. First match from the
   * bounded candidate set wins; no match yields {@link Optional#empty()}.
   */
  public Optional<ServiceEndpoint> detect(ClusterSession session) {
    ServiceEndpoint cached = detected.get(session);
    if (cached != null) {
      return Optional.of(cached);
    }
    // Probe outside the map's monitor — a slow probe (up to PROBE_TIMEOUT per
    // candidate GET) must not serialize other sessions' first lookups. The
    // check-then-act race is benign: concurrent first calls may both probe.
    Optional<ServiceEndpoint> found = probe(session);
    found.ifPresent(endpoint -> detected.put(session, endpoint));
    return found;
  }

  private Optional<ServiceEndpoint> probe(ClusterSession session) {
    for (String name : CANDIDATE_NAMES) {
      for (String namespace : CANDIDATE_NAMESPACES) {
        Service service = getService(session, namespace, name);
        Integer port = service != null ? selectPort(service) : null;
        if (port != null) {
          return Optional.of(new ServiceEndpoint(namespace, name, port));
        }
      }
    }
    return Optional.empty();
  }

  /** Prefer the port named {@code http}; otherwise the service's first port. */
  private static Integer selectPort(Service service) {
    List<ServicePort> ports =
        service.getSpec() != null ? service.getSpec().getPorts() : null;
    if (ports == null || ports.isEmpty()) {
      return null;
    }
    for (ServicePort port : ports) {
      if ("http".equalsIgnoreCase(port.getName()) && port.getPort() != null) {
        return port.getPort();
      }
    }
    return ports.get(0).getPort();
  }

  /**
   * {@code GET /api/v1/namespaces/{ns}/services/{name}} through the session
   * client's HTTP stack. Any failure — non-2xx, I/O, malformed body — means
   * "no service here", which is information, not an error.
   */
  private static Service getService(ClusterSession session, String namespace, String name) {
    try {
      HttpResponse<String> response =
          get(session, "api/v1/namespaces/" + urlEncode(namespace) + "/services/" + urlEncode(name));
      if (!response.isSuccessful()) {
        return null;
      }
      return Serialization.unmarshal(response.body(), Service.class);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    } catch (Exception e) {
      log.debug(
          "prometheus candidate probe failed for {} ({} in {}): {}",
          session.context(),
          name,
          namespace,
          e.toString());
      return null;
    }
  }

  /** Raw bounded GET through the session client's HTTP stack (auth + TLS handled). */
  private static HttpResponse<String> get(ClusterSession session, String path) throws Exception {
    KubernetesClient client = session.client();
    HttpRequest request =
        client
            .getHttpClient()
            .newHttpRequestBuilder()
            .uri(client.getConfiguration().getMasterUrl() + path)
            .build();
    CompletableFuture<HttpResponse<String>> call =
        client.getHttpClient().sendAsync(request, String.class);
    try {
      return call.get(PROBE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      call.cancel(true); // abandon the still-running request on timeout
      throw e;
    }
  }

  private static String urlEncode(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
  }
}
