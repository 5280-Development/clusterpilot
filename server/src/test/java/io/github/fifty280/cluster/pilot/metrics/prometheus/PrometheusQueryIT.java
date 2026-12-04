package io.github.fifty280.cluster.pilot.metrics.prometheus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.shutdownQuietly;

import io.github.fifty280.cluster.pilot.metrics.dto.UsageReport.Usage;
import io.github.fifty280.cluster.pilot.metrics.prometheus.PrometheusMetricsClient.Endpoint;
import io.github.fifty280.cluster.pilot.metrics.prometheus.PrometheusMetricsClient.MetricsUnavailableException;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.Context;
import io.fabric8.mockwebserver.MockWebServer;
import io.fabric8.mockwebserver.http.Dispatcher;
import io.fabric8.mockwebserver.http.HttpUrl;
import io.fabric8.mockwebserver.http.MockResponse;
import io.fabric8.mockwebserver.http.RecordedRequest;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * REQ-401.3 — PromQL instant-query client: pod + node CPU/memory vector
 * results mapped onto the existing {@link Usage} DTO rows.
 *
 * <p>Two mock servers cover both endpoint legs:
 * <ul>
 *   <li>{@code api} — a mock API server whose dispatcher answers the
 *       service-proxy path
 *       ({@code /api/v1/namespaces/monitoring/services/prometheus-server:9090/proxy/api/v1/query});
 *       the client reaches it through the session {@link KubernetesClient}'s
 *       HTTP stack, exactly like {@code MetricsService}'s metrics.k8s.io GETs.
 *   <li>{@code direct} — a standalone mock Prometheus reached through an
 *       operator-configured override URI — queried directly, no k8s stack.
 * </ul>
 * The dispatcher routes on the PromQL metric name inside the {@code query}
 * parameter so each canned vector lands only for its own instant query.
 */
class PrometheusQueryIT {

  /**
   * Answers {@code /api/v1/query} GETs: the first stub whose token appears in
   * the decoded {@code query} parameter wins; anything else gets a 404, which
   * the client must treat as unavailability, never a crash. Every request is
   * recorded so tests can assert the transport path and the PromQL sent.
   */
  private static final class PrometheusStub extends Dispatcher {

    private record Canned(int code, String body) {}

    private final Map<String, Canned> stubs = new ConcurrentHashMap<>();
    private final List<RecordedRequest> requests =
        Collections.synchronizedList(new ArrayList<>());

    void onQuery(String metricToken, int code, String body) {
      stubs.put(metricToken, new Canned(code, body));
    }

    void onQuery(String metricToken, String body) {
      onQuery(metricToken, 200, body);
    }

    void reset() {
      stubs.clear();
      requests.clear();
    }

    List<RecordedRequest> requests() {
      return requests;
    }

    @Override
    public MockResponse dispatch(RecordedRequest request) {
      requests.add(request);
      String query = queryParam(request.getPath(), "query");
      for (Map.Entry<String, Canned> e : stubs.entrySet()) {
        if (query != null && query.contains(e.getKey())) {
          Canned canned = e.getValue();
          return new MockResponse()
              .setResponseCode(canned.code())
              .setHeader("Content-Type", "application/json")
              .setBody(canned.body());
        }
      }
      return new MockResponse().setResponseCode(404).setBody("unstubbed query: " + query);
    }
  }

  private static String queryParam(String path, String name) {
    HttpUrl url = HttpUrl.parse("http://localhost" + path);
    return url != null ? url.queryParameter(name) : null;
  }

  // ---- canned Prometheus instant-query payloads ----------------------------

  /** Pod CPU rate vector: web=0.35 cores, api=1.2 cores. */
  private static final String POD_CPU_VECTOR =
      """
      {"status":"success","data":{"resultType":"vector","result":[
        {"metric":{"namespace":"team-a","pod":"web"},"value":[1763937600,"0.35"]},
        {"metric":{"namespace":"team-b","pod":"api"},"value":[1763937600,"1.2"]}
      ]}}""";

  /** Pod memory vector: only web — api's series is short-lived/absent. */
  private static final String POD_MEMORY_VECTOR =
      """
      {"status":"success","data":{"resultType":"vector","result":[
        {"metric":{"namespace":"team-a","pod":"web"},"value":[1763937600,"201326592"]}
      ]}}""";

  /** Node CPU rate vector keyed on node-exporter instance labels. */
  private static final String NODE_CPU_VECTOR =
      """
      {"status":"success","data":{"resultType":"vector","result":[
        {"metric":{"instance":"node-a:9100"},"value":[1763937600,"3.5"]},
        {"metric":{"instance":"node-b:9100"},"value":[1763937600,"0.5"]}
      ]}}""";

  /** Node used-memory vector (MemTotal - MemAvailable). */
  private static final String NODE_MEMORY_VECTOR =
      """
      {"status":"success","data":{"resultType":"vector","result":[
        {"metric":{"instance":"node-a:9100"},"value":[1763937600,"8589934592"]},
        {"metric":{"instance":"node-b:9100"},"value":[1763937600,"1073741824"]}
      ]}}""";

  private static KubernetesMockServer api;
  private static MockWebServer direct;
  private static PrometheusStub apiPrometheus;
  private static PrometheusStub directPrometheus;

  private KubernetesClient client;
  private final PrometheusMetricsClient prometheus = new PrometheusMetricsClient();

  @BeforeAll
  static void startServers() {
    apiPrometheus = new PrometheusStub();
    api =
        new KubernetesMockServer(
            new Context(),
            new MockWebServer(),
            new LinkedHashMap<>(),
            apiPrometheus,
            false);
    api.init();

    directPrometheus = new PrometheusStub();
    direct = new MockWebServer();
    direct.setDispatcher(directPrometheus);
    direct.start();
  }

  @AfterAll
  static void stopServers() {
    shutdownQuietly(api);
    shutdownQuietly(direct);
  }

  @BeforeEach
  void setUp() {
    client = api.createClient();
    apiPrometheus.reset();
    directPrometheus.reset();
  }

  private static Endpoint serviceProxy() {
    return Endpoint.serviceProxy("monitoring", "prometheus-server", 9090);
  }

  private Endpoint direct() {
    return Endpoint.direct(URI.create(direct.url("/").toString()));
  }

  private static void stubPodVectors(PrometheusStub stub) {
    stub.onQuery("container_cpu_usage_seconds_total", POD_CPU_VECTOR);
    stub.onQuery("container_memory_working_set_bytes", POD_MEMORY_VECTOR);
  }

  private static String decoded(RecordedRequest request) {
    return URLDecoder.decode(request.getPath(), StandardCharsets.UTF_8);
  }

  // ------------------------------------------------------------------ tests

  @Test
  void pod_usage_via_service_proxy_maps_vector_to_usage_rows()
      throws MetricsUnavailableException {
    stubPodVectors(apiPrometheus);

    Map<String, Usage> usage = prometheus.podUsage(client, serviceProxy(), null);

    assertThat(usage).containsOnlyKeys("team-a/web", "team-b/api");

    Usage web = usage.get("team-a/web");
    assertThat(web.namespace()).isEqualTo("team-a");
    assertThat(web.name()).isEqualTo("web");
    // 0.35 cores * 1000, rounded like cpuMillis
    assertThat(web.cpuMillicores()).isEqualTo(350L);
    // 201326592 bytes = 192Mi
    assertThat(web.memoryBytes()).isEqualTo(201326592L);
    // requests/limits stay null — the informer join is the wiring's job
    assertThat(web.cpuRequestMillicores()).isNull();
    assertThat(web.cpuLimitMillicores()).isNull();
    assertThat(web.memoryRequestBytes()).isNull();
    assertThat(web.memoryLimitBytes()).isNull();

    Usage api = usage.get("team-b/api");
    assertThat(api.cpuMillicores()).isEqualTo(1200L);
    assertThat(api.memoryBytes())
        .as("series absent from the memory vector -> null field, not a missing row")
        .isNull();

    // The instant queries went through the API-server service-proxy path.
    assertThat(apiPrometheus.requests())
        .as("both pod queries reach Prometheus through the service proxy")
        .hasSize(2)
        .allSatisfy(
            request ->
                assertThat(decoded(request))
                    .contains(
                        "/api/v1/namespaces/monitoring/services/prometheus-server:9090/proxy/api/v1/query"));
    assertThat(
            apiPrometheus.requests().stream()
                .map(r -> queryParam(r.getPath(), "query"))
                .filter(q -> q != null && q.contains("container_cpu_usage_seconds_total")))
        .as("pod CPU is an instant rate query")
        .allSatisfy(q -> assertThat(q).contains("rate("));
  }

  @Test
  void pod_usage_via_direct_uri_maps_vector_to_usage_rows()
      throws MetricsUnavailableException {
    stubPodVectors(directPrometheus);

    Map<String, Usage> usage = prometheus.podUsage(client, direct(), null);

    assertThat(usage).containsOnlyKeys("team-a/web", "team-b/api");
    assertThat(usage.get("team-a/web").cpuMillicores()).isEqualTo(350L);
    assertThat(usage.get("team-a/web").memoryBytes()).isEqualTo(201326592L);
    assertThat(usage.get("team-b/api").cpuMillicores()).isEqualTo(1200L);

    assertThat(directPrometheus.requests())
        .as("the override URI is queried directly on {base}/api/v1/query")
        .hasSize(2)
        .allSatisfy(request -> assertThat(request.getPath()).startsWith("/api/v1/query?"));
    assertThat(apiPrometheus.requests())
        .as("a direct endpoint never touches the API-server proxy")
        .isEmpty();
  }

  @Test
  void pod_usage_namespace_filter_propagates_to_promql()
      throws MetricsUnavailableException {
    stubPodVectors(apiPrometheus);

    prometheus.podUsage(client, serviceProxy(), "team-a");

    assertThat(
            apiPrometheus.requests().stream()
                .map(r -> queryParam(r.getPath(), "query")))
        .as("the namespace filter is a PromQL label matcher on every query")
        .isNotEmpty()
        .allSatisfy(q -> assertThat(q).contains("namespace=\"team-a\""));
  }

  @Test
  void node_usage_maps_instance_labels_to_node_names() throws MetricsUnavailableException {
    apiPrometheus.onQuery("node_cpu_seconds_total", NODE_CPU_VECTOR);
    apiPrometheus.onQuery("node_memory_MemTotal_bytes", NODE_MEMORY_VECTOR);

    Map<String, Usage> usage = prometheus.nodeUsage(client, serviceProxy());

    // instance "node-a:9100" maps to node "node-a" (scrape port stripped)
    assertThat(usage).containsOnlyKeys("node-a", "node-b");

    Usage a = usage.get("node-a");
    assertThat(a.namespace()).as("nodes are cluster-scoped").isNull();
    assertThat(a.name()).isEqualTo("node-a");
    // 3.5 non-idle cores
    assertThat(a.cpuMillicores()).isEqualTo(3500L);
    // 8Gi used
    assertThat(a.memoryBytes()).isEqualTo(8589934592L);
    assertThat(a.cpuLimitMillicores())
        .as("allocatable comes from the informer join, not Prometheus")
        .isNull();

    Usage b = usage.get("node-b");
    assertThat(b.cpuMillicores()).isEqualTo(500L);
    assertThat(b.memoryBytes()).isEqualTo(1073741824L);
  }

  @Test
  void malformed_json_degrades_to_unavailable() {
    apiPrometheus.onQuery("container_cpu_usage_seconds_total", "{not json at all");

    assertThatThrownBy(() -> prometheus.podUsage(client, serviceProxy(), null))
        .isInstanceOf(MetricsUnavailableException.class);
  }

  @Test
  void non_vector_result_type_degrades_to_unavailable() {
    apiPrometheus.onQuery(
        "container_cpu_usage_seconds_total",
        """
        {"status":"success","data":{"resultType":"matrix","result":[]}}""");

    assertThatThrownBy(() -> prometheus.podUsage(client, serviceProxy(), null))
        .isInstanceOf(MetricsUnavailableException.class);
  }

  @Test
  void non_2xx_degrades_to_unavailable() {
    apiPrometheus.onQuery("container_cpu_usage_seconds_total", 500, "boom");

    assertThatThrownBy(() -> prometheus.podUsage(client, serviceProxy(), null))
        .isInstanceOf(MetricsUnavailableException.class);
  }

  @Test
  void error_status_degrades_to_unavailable() {
    apiPrometheus.onQuery(
        "container_cpu_usage_seconds_total",
        """
        {"status":"error","errorType":"bad_data","error":"invalid parameter 'query'"}""");

    assertThatThrownBy(() -> prometheus.podUsage(client, serviceProxy(), null))
        .isInstanceOf(MetricsUnavailableException.class);
  }

  @Test
  void empty_vectors_degrade_to_unavailable() {
    apiPrometheus.onQuery(
        "container_cpu_usage_seconds_total",
        """
        {"status":"success","data":{"resultType":"vector","result":[]}}""");
    apiPrometheus.onQuery(
        "container_memory_working_set_bytes",
        """
        {"status":"success","data":{"resultType":"vector","result":[]}}""");

    assertThatThrownBy(() -> prometheus.podUsage(client, serviceProxy(), null))
        .as("Prometheus answered but has no usage series at all")
        .isInstanceOf(MetricsUnavailableException.class);
  }

  @Test
  void empty_body_degrades_to_unavailable() {
    apiPrometheus.onQuery("container_cpu_usage_seconds_total", 200, "");

    assertThatThrownBy(() -> prometheus.podUsage(client, serviceProxy(), null))
        .isInstanceOf(MetricsUnavailableException.class);
  }

  @Test
  void unreachable_prometheus_degrades_to_unavailable() {
    // A live port the stub is not listening on — connection refused, not a 500.
    Endpoint dead =
        Endpoint.direct(URI.create("http://127.0.0.1:1"));

    assertThatThrownBy(() -> prometheus.nodeUsage(client, dead))
        .isInstanceOf(MetricsUnavailableException.class);
  }
}
