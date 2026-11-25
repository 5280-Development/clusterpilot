package io.github.fifty280.cluster.pilot.metrics;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.metrics.dto.UsageReport;
import io.github.fifty280.cluster.pilot.metrics.dto.UsageReport.Usage;
import io.github.fifty280.cluster.pilot.metrics.prometheus.PrometheusEndpointResolver;
import io.github.fifty280.cluster.pilot.metrics.prometheus.PrometheusEndpointResolver.Resolution;
import io.github.fifty280.cluster.pilot.metrics.prometheus.PrometheusMetricsClient;
import io.fabric8.kubernetes.api.model.APIResource;
import io.fabric8.kubernetes.api.model.APIResourceList;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceRequirements;
import io.fabric8.kubernetes.api.model.metrics.v1beta1.ContainerMetrics;
import io.fabric8.kubernetes.api.model.metrics.v1beta1.NodeMetrics;
import io.fabric8.kubernetes.api.model.metrics.v1beta1.NodeMetricsList;
import io.fabric8.kubernetes.api.model.metrics.v1beta1.PodMetrics;
import io.fabric8.kubernetes.api.model.metrics.v1beta1.PodMetricsList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.http.HttpRequest;
import io.fabric8.kubernetes.client.http.HttpResponse;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import io.fabric8.kubernetes.client.utils.Serialization;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * REQ-012.1 — per-cluster metrics-server probing and CPU/memory usage for
 * pods and nodes (ConOps §5 {@code MetricsService}).
 *
 * <p>metrics-server is optional per ConOps §4, so availability is probed lazily
 * per connected session — {@code GET /apis/metrics.k8s.io/v1beta1} discovery —
 * and a <em>positive</em> result is cached for the session's lifetime (a
 * {@link WeakHashMap}: the entry dies with the session object the connection
 * manager drops on disconnect). A failed probe is deliberately not cached —
 * the session survives reconnects and metrics-server may appear later, so
 * every call re-probes until one succeeds (one failed discovery GET, cheap).
 * An absent or failing metrics API yields an explicit
 * {@link UsageReport#unavailable} — never an exception out of this service.
 *
 * <p>Usage reads are plain GETs on {@code /apis/metrics.k8s.io/v1beta1/…}
 * through the session client's HTTP stack (auth/TLS included), unmarshalled
 * into the fabric8 metrics model. Each item is then joined with the
 * informer-cached Pod/Node so requests/limits (pod container resources, node
 * allocatable) ride along for the UI's usage-vs-requirements bars; pods
 * without a metrics sample still appear, with null usage.
 *
 * <p>REQ-401.4 — per-connection source priority
 * (ConOps §3.1): when the metrics.k8s.io probe reports the resource absent,
 * the connection's Prometheus endpoint is resolved
 * ({@link PrometheusEndpointResolver}: override &gt; auto-detected) and
 * queried through {@link PrometheusMetricsClient}. metrics-server wins when
 * both are reachable; Prometheus is a whole-source fallback, never a merge —
 * its usage-only rows run through the same requests/limits join so consumers
 * cannot tell which source answered. A configured-but-unreachable override,
 * nothing detected, and any mid-query Prometheus failure all degrade to the
 * same {@link UsageReport#unavailable} contract — never an exception.
 */
@Service
public class MetricsService {

  private static final Logger log = LoggerFactory.getLogger(MetricsService.class);

  /** Deadline for one metrics-API round trip (probe or list). */
  private static final Duration METRICS_TIMEOUT = Duration.ofSeconds(5);

  /** Max wait for an informer's initial list before joining what we have. */
  private static final Duration SYNC_WAIT = Duration.ofSeconds(10);

  private static final String METRICS_API = "apis/metrics.k8s.io/v1beta1";

  private final ClusterConnectionManager connections;
  private final PrometheusEndpointResolver prometheusResolver;
  private final PrometheusMetricsClient prometheus;

  /**
   * Cached <em>positive</em> discovery result per live session — probed lazily
   * on first use (REQ-012.1: "cache availability per session"). Negative
   * results are never stored: a {@link ClusterSession} survives reconnects
   * ({@link ClusterSession#attachClient}), so a transient failure — probe
   * timeout, a dead client mid-reconnect, metrics-server installed later —
   * would otherwise stick {@code unavailable} for the session's whole life.
   * Weak keys so the entry is collected once the connection manager drops the
   * session.
   */
  private final Map<ClusterSession, ApiAvailability> availability =
      Collections.synchronizedMap(new WeakHashMap<>());

  public MetricsService(
      ClusterConnectionManager connections,
      PrometheusEndpointResolver prometheusResolver,
      PrometheusMetricsClient prometheus) {
    this.connections = connections;
    this.prometheusResolver = prometheusResolver;
    this.prometheus = prometheus;
  }

  /**
   * Pod usage for {@code context}, optionally restricted to {@code namespace}.
   *
   * @throws UnknownConnectionException no managed connection for the context
   */
  public UsageReport pods(String context, String namespace) {
    ClusterSession session = session(context);
    ApiAvailability api = availability(session);
    if (!api.pods()) {
      // REQ-401.4 — metrics-server absent for this resource: Prometheus is the
      // fallback source, then the explicit unavailable contract.
      return prometheusReport(context, "pods", session, namespace, api);
    }
    Map<String, Usage> usage = new LinkedHashMap<>();
    try {
      for (PodMetrics pm : fetchPodMetrics(session, namespace)) {
        usage.put(
            key(
                pm.getMetadata() != null ? pm.getMetadata().getNamespace() : null,
                pm.getMetadata() != null ? pm.getMetadata().getName() : null),
            podUsageRow(pm));
      }
    } catch (MetricsUnavailableException e) {
      return UsageReport.unavailable(context, "pods", e.getMessage());
    }
    return new UsageReport(context, "pods", true, null, podItems(session, namespace, usage));
  }

  /** Node usage for {@code context}. */
  public UsageReport nodes(String context) {
    ClusterSession session = session(context);
    ApiAvailability api = availability(session);
    if (!api.nodes()) {
      return prometheusReport(context, "nodes", session, null, api);
    }
    Map<String, Usage> usage = new LinkedHashMap<>();
    try {
      for (NodeMetrics nm : fetchNodeMetrics(session)) {
        String name = nm.getMetadata() != null ? nm.getMetadata().getName() : null;
        if (name != null) {
          usage.put(name, nodeUsageRow(nm));
        }
      }
    } catch (MetricsUnavailableException e) {
      return UsageReport.unavailable(context, "nodes", e.getMessage());
    }
    return new UsageReport(context, "nodes", true, null, nodeItems(session, usage));
  }

  private ClusterSession session(String context) {
    return connections
        .session(context)
        .orElseThrow(() -> new UnknownConnectionException(context));
  }

  // ---- Prometheus fallback (REQ-401.4) -----------------------------------------

  /**
   * The source selected when the metrics.k8s.io probe reports {@code kind}
   * absent: resolve this connection's Prometheus endpoint and serve from it.
   * {@link Resolution.Absent} keeps the explicit-unavailable contract with a
   * reason naming both sources; {@link Resolution.OverrideUnreachable} is
   * surfaced verbatim — a configured override must never silently fall back
   * to the auto-detected address (REQ-401.2).
   */
  private UsageReport prometheusReport(
      String context, String kind, ClusterSession session, String namespace, ApiAvailability api) {
    return switch (prometheusResolver.resolve(context)) {
      case Resolution.Resolved resolved ->
          servePrometheus(context, kind, session, namespace, resolved.endpoint());
      case Resolution.Absent absent ->
          UsageReport.unavailable(context, kind, api.reason() + "; " + absent.reason());
      case Resolution.OverrideUnreachable bad ->
          UsageReport.unavailable(
              context,
              kind,
              api.reason()
                  + "; configured Prometheus override "
                  + bad.url()
                  + " unreachable ("
                  + bad.reason()
                  + ")");
    };
  }

  /**
   * Query the resolved endpoint and run the usage rows through the same
   * informer join metrics-server rows get — Prometheus is a whole source,
   * never a merge, and any query failure degrades to
   * {@link UsageReport#unavailable}, never an error.
   */
  private UsageReport servePrometheus(
      String context,
      String kind,
      ClusterSession session,
      String namespace,
      PrometheusEndpointResolver.Endpoint endpoint) {
    try {
      PrometheusMetricsClient.Endpoint target = adapt(endpoint);
      List<Usage> items =
          "pods".equals(kind)
              ? podItems(
                  session, namespace, prometheus.podUsage(session.client(), target, namespace))
              : nodeItems(session, prometheus.nodeUsage(session.client(), target));
      return new UsageReport(context, kind, true, null, items);
    } catch (PrometheusMetricsClient.MetricsUnavailableException e) {
      return UsageReport.unavailable(context, kind, e.getMessage());
    } catch (RuntimeException e) {
      // Same never-500 discipline as the metrics.k8s.io GETs — e.g. a session
      // client torn down mid-reconnect between probe and query.
      log.debug("Prometheus usage read failed for {}: {}", context, e.toString());
      return UsageReport.unavailable(context, kind, "Prometheus query failed: " + e.getMessage());
    }
  }

  /**
   * Resolver endpoint → client endpoint. The two {@code Endpoint} shapes are
   * isomorphic by design — the query client was built against its own seam
   * rather than the resolver's — so wiring adapts with one switch.
   */
  private static PrometheusMetricsClient.Endpoint adapt(
      PrometheusEndpointResolver.Endpoint endpoint) {
    return switch (endpoint) {
      case PrometheusEndpointResolver.Endpoint.InCluster in ->
          PrometheusMetricsClient.Endpoint.serviceProxy(
              in.service().namespace(), in.service().serviceName(), in.service().port());
      case PrometheusEndpointResolver.Endpoint.External ext ->
          PrometheusMetricsClient.Endpoint.direct(ext.url());
    };
  }

  // ---- availability probe ----------------------------------------------------

  /** Cached probe result: which metrics.k8s.io resources the cluster serves. */
  private record ApiAvailability(boolean pods, boolean nodes, String reason) {
    static ApiAvailability none(String reason) {
      return new ApiAvailability(false, false, reason);
    }
  }

  private ApiAvailability availability(ClusterSession session) {
    ApiAvailability cached = availability.get(session);
    if (cached != null) {
      return cached;
    }
    // Probe outside the map's monitor — a slow probe (up to METRICS_TIMEOUT)
    // must not serialize other sessions' first lookups. The check-then-act
    // race is benign: concurrent first calls may both probe and put.
    ApiAvailability probed = probe(session);
    if (probed.pods() || probed.nodes()) {
      availability.put(session, probed);
    }
    return probed;
  }

  /**
   * One-shot discovery probe: {@code GET /apis/metrics.k8s.io/v1beta1} through
   * the session client's HTTP stack. Any failure — non-2xx, I/O, malformed
   * body — means "not available", which is information, not an error.
   */
  private ApiAvailability probe(ClusterSession session) {
    try {
      HttpResponse<String> response = get(session, METRICS_API);
      if (!response.isSuccessful()) {
        return ApiAvailability.none(
            "metrics.k8s.io not served (HTTP " + response.code() + ")");
      }
      APIResourceList api = Serialization.unmarshal(response.body(), APIResourceList.class);
      boolean pods = serves(api, "pods");
      boolean nodes = serves(api, "nodes");
      if (!pods && !nodes) {
        return ApiAvailability.none("metrics.k8s.io serves no pod/node metrics");
      }
      return new ApiAvailability(pods, nodes, "resource not served by metrics.k8s.io");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return ApiAvailability.none("metrics availability probe interrupted");
    } catch (Exception e) {
      log.debug("metrics.k8s.io probe failed for {}: {}", session.context(), e.toString());
      return ApiAvailability.none("metrics.k8s.io unreachable: " + e.getMessage());
    }
  }

  private static boolean serves(APIResourceList api, String resource) {
    if (api == null || api.getResources() == null) {
      return false;
    }
    for (APIResource r : api.getResources()) {
      if (resource.equals(r.getName())) {
        return true;
      }
    }
    return false;
  }

  // ---- metrics.k8s.io reads ----------------------------------------------------

  private List<PodMetrics> fetchPodMetrics(ClusterSession session, String namespace)
      throws MetricsUnavailableException {
    String path =
        namespace != null
            ? METRICS_API + "/namespaces/" + urlEncode(namespace) + "/pods"
            : METRICS_API + "/pods";
    PodMetricsList list = fetch(session, path, PodMetricsList.class);
    return list.getItems() != null ? list.getItems() : List.of();
  }

  private List<NodeMetrics> fetchNodeMetrics(ClusterSession session)
      throws MetricsUnavailableException {
    NodeMetricsList list = fetch(session, METRICS_API + "/nodes", NodeMetricsList.class);
    return list.getItems() != null ? list.getItems() : List.of();
  }

  private <T> T fetch(ClusterSession session, String path, Class<T> type)
      throws MetricsUnavailableException {
    try {
      HttpResponse<String> response = get(session, path);
      if (!response.isSuccessful()) {
        throw new MetricsUnavailableException(
            "metrics query failed (HTTP " + response.code() + ")");
      }
      return Serialization.unmarshal(response.body(), type);
    } catch (MetricsUnavailableException e) {
      throw e;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new MetricsUnavailableException("metrics query interrupted");
    } catch (Exception e) {
      throw new MetricsUnavailableException("metrics query failed: " + e.getMessage());
    }
  }

  /** Raw GET through the session client's HTTP stack (auth + TLS handled). */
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
      return call.get(METRICS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      call.cancel(true); // abandon the still-running request on timeout
      throw e;
    }
  }

  // ---- usage + resource-requirements join -------------------------------------
  //
  // The join is source-agnostic: whichever source answered produces a
  // keyed map of usage-only Usage rows ("namespace/name" pods, "name" nodes,
  // null requests/limits), and the informer cache supplies the requirements
  // side — pod container resources, node allocatable — exactly once.

  /** A metrics-server pod sample as a usage-only row for the shared join. */
  private static Usage podUsageRow(PodMetrics m) {
    return new Usage(
        m.getMetadata() != null ? m.getMetadata().getNamespace() : null,
        m.getMetadata() != null ? m.getMetadata().getName() : null,
        podCpuMillis(m),
        podMemoryBytes(m),
        null,
        null,
        null,
        null);
  }

  /** A metrics-server node sample as a usage-only row for the shared join. */
  private static Usage nodeUsageRow(NodeMetrics m) {
    return new Usage(
        null,
        m.getMetadata() != null ? m.getMetadata().getName() : null,
        cpuMillis(nodeUsage(m, "cpu")),
        memoryBytes(nodeUsage(m, "memory")),
        null,
        null,
        null,
        null);
  }

  private List<Usage> podItems(
      ClusterSession session, String namespace, Map<String, Usage> usage) {
    List<Pod> pods = cached(session, Pod.class);
    Map<String, Usage> items = new LinkedHashMap<>();
    for (Pod pod : pods) {
      String ns = pod.getMetadata() != null ? pod.getMetadata().getNamespace() : null;
      String name = pod.getMetadata() != null ? pod.getMetadata().getName() : null;
      if (name == null || (namespace != null && !namespace.equals(ns))) {
        continue;
      }
      Usage u = usage.remove(key(ns, name));
      ResourceTotals req = podRequirements(pod);
      items.put(
          key(ns, name),
          new Usage(
              ns,
              name,
              u != null ? u.cpuMillicores() : null,
              u != null ? u.memoryBytes() : null,
              req.cpuRequestMillis(),
              req.cpuLimitMillis(),
              req.memoryRequestBytes(),
              req.memoryLimitBytes()));
    }
    // Usage samples for pods the cache doesn't hold — usage without payload.
    items.putAll(usage);
    List<Usage> sorted = new ArrayList<>(items.values());
    sorted.sort(
        Comparator.comparing((Usage u) -> u.namespace() == null ? "" : u.namespace())
            .thenComparing(u -> u.name() == null ? "" : u.name()));
    return sorted;
  }

  private List<Usage> nodeItems(ClusterSession session, Map<String, Usage> usage) {
    List<Node> nodes = cached(session, Node.class);
    Map<String, Usage> items = new LinkedHashMap<>();
    for (Node node : nodes) {
      String name = node.getMetadata() != null ? node.getMetadata().getName() : null;
      if (name == null) {
        continue;
      }
      Usage u = usage.remove(name);
      // Nodes have no requests/limits — the bar's ceiling is allocatable
      // (capacity when allocatable is absent).
      Map<String, Quantity> allocatable =
          node.getStatus() != null ? node.getStatus().getAllocatable() : null;
      Map<String, Quantity> capacity =
          node.getStatus() != null ? node.getStatus().getCapacity() : null;
      items.put(
          name,
          new Usage(
              null,
              name,
              u != null ? u.cpuMillicores() : null,
              u != null ? u.memoryBytes() : null,
              null,
              cpuMillis(first(allocatable, capacity, "cpu")),
              null,
              memoryBytes(first(allocatable, capacity, "memory"))));
    }
    // Usage samples for nodes the cache doesn't hold — usage without payload.
    items.putAll(usage);
    List<Usage> sorted = new ArrayList<>(items.values());
    sorted.sort(Comparator.comparing(u -> u.name() == null ? "" : u.name()));
    return sorted;
  }

  /** Informer-cache read; a failure degrades to "no payload" rather than erroring. */
  private <T extends HasMetadata> List<T> cached(ClusterSession session, Class<T> type) {
    try {
      SharedIndexInformer<T> informer = session.informer(type);
      awaitSync(informer);
      return session.list(type);
    } catch (RuntimeException e) {
      log.debug(
          "could not read {} cache for requests/limits join on {}",
          type.getSimpleName(),
          session.context(),
          e);
      return List.of();
    }
  }

  private void awaitSync(SharedIndexInformer<?> informer) {
    long deadline = System.nanoTime() + SYNC_WAIT.toNanos();
    while (!informer.hasSynced() && System.nanoTime() < deadline) {
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  // ---- quantities -------------------------------------------------------------

  private static final class ResourceTotals {
    private long cpuReq, cpuLim, memReq, memLim;
    private boolean cpuReqSet, cpuLimSet, memReqSet, memLimSet;

    Long cpuRequestMillis() {
      return cpuReqSet ? cpuReq : null;
    }

    Long cpuLimitMillis() {
      return cpuLimSet ? cpuLim : null;
    }

    Long memoryRequestBytes() {
      return memReqSet ? memReq : null;
    }

    Long memoryLimitBytes() {
      return memLimSet ? memLim : null;
    }

    void addCpuRequest(Long v) {
      if (v != null) {
        cpuReq += v;
        cpuReqSet = true;
      }
    }

    void addCpuLimit(Long v) {
      if (v != null) {
        cpuLim += v;
        cpuLimSet = true;
      }
    }

    void addMemoryRequest(Long v) {
      if (v != null) {
        memReq += v;
        memReqSet = true;
      }
    }

    void addMemoryLimit(Long v) {
      if (v != null) {
        memLim += v;
        memLimSet = true;
      }
    }
  }

  /** Sum of container resources.requests/limits across the pod's containers. */
  private static ResourceTotals podRequirements(Pod pod) {
    ResourceTotals totals = new ResourceTotals();
    List<Container> containers =
        pod.getSpec() != null && pod.getSpec().getContainers() != null
            ? pod.getSpec().getContainers()
            : List.of();
    for (Container c : containers) {
      ResourceRequirements r = c.getResources();
      if (r == null) {
        continue;
      }
      if (r.getRequests() != null) {
        totals.addCpuRequest(cpuMillis(r.getRequests().get("cpu")));
        totals.addMemoryRequest(memoryBytes(r.getRequests().get("memory")));
      }
      if (r.getLimits() != null) {
        totals.addCpuLimit(cpuMillis(r.getLimits().get("cpu")));
        totals.addMemoryLimit(memoryBytes(r.getLimits().get("memory")));
      }
    }
    return totals;
  }

  /** Pod CPU usage: summed container usage in millicores (null when absent). */
  private static Long podCpuMillis(PodMetrics m) {
    return sum(m, "cpu", true);
  }

  /** Pod memory usage: summed container usage in bytes (null when absent). */
  private static Long podMemoryBytes(PodMetrics m) {
    return sum(m, "memory", false);
  }

  private static Long sum(PodMetrics m, String resource, boolean cpu) {
    if (m.getContainers() == null) {
      return null;
    }
    long total = 0;
    boolean seen = false;
    for (ContainerMetrics c : m.getContainers()) {
      Quantity q = c.getUsage() != null ? c.getUsage().get(resource) : null;
      Long v = cpu ? cpuMillis(q) : memoryBytes(q);
      if (v != null) {
        total += v;
        seen = true;
      }
    }
    return seen ? total : null;
  }

  /** Quantity → millicores: "250m"→250, "2"→2000, "123456789n"→123. */
  private static Long cpuMillis(Quantity q) {
    if (q == null) {
      return null;
    }
    return Math.round(Quantity.getAmountInBytes(q).doubleValue() * 1000d);
  }

  /** Quantity → bytes: "128Ki"→131072, "4Gi"→4294967296. */
  private static Long memoryBytes(Quantity q) {
    if (q == null) {
      return null;
    }
    return Quantity.getAmountInBytes(q).longValue();
  }

  private static Quantity nodeUsage(NodeMetrics m, String resource) {
    return m.getUsage() != null ? m.getUsage().get(resource) : null;
  }

  private static Quantity first(
      Map<String, Quantity> a, Map<String, Quantity> b, String resource) {
    Quantity q = a != null ? a.get(resource) : null;
    return q != null ? q : b != null ? b.get(resource) : null;
  }

  private static String key(String namespace, String name) {
    return (namespace == null ? "" : namespace) + "/" + name;
  }

  private static String urlEncode(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
  }

  /** A metrics-API read that failed — reported as unavailability, not an error. */
  private static final class MetricsUnavailableException extends Exception {
    MetricsUnavailableException(String message) {
      super(message);
    }
  }
}
