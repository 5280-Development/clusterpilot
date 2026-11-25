package io.github.fifty280.cluster.pilot.log;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import io.github.fifty280.cluster.pilot.log.dto.LogHistogram;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * REQ-205.1 — seam-level legs for {@link LogHistogramService}: the
 * bounds a live-cluster IT cannot reach cheaply (small line caps, a
 * blocked-stream timeout) and the upstream-error semantics, driven
 * through the {@code openLogStream} seam with mocked sessions.
 */
class LogHistogramServiceTest {

  private static final String SINCE = "2026-11-15T10:00:00Z";
  private static final String UNTIL = "2026-11-15T10:01:00Z";

  private ExecutorService workers;
  private ClusterConnectionManager connections;
  private ClusterSession session;
  private WorkloadPodResolver resolver;

  @BeforeEach
  void setUp() {
    workers = Executors.newCachedThreadPool();
    session = mock(ClusterSession.class);
    when(session.client()).thenReturn(mock(KubernetesClient.class));
    ClusterConnectionManager connections = mock(ClusterConnectionManager.class);
    when(connections.session(eq("local"), eq("ctx"))).thenReturn(Optional.of(session));
    this.connections = connections;
    resolver = mock(WorkloadPodResolver.class);
  }

  @AfterEach
  void tearDown() {
    workers.shutdownNow();
  }

  private static Pod pod(String ns, String name) {
    return new PodBuilder()
        .withNewMetadata()
        .withName(name)
        .withNamespace(ns)
        .endMetadata()
        .build();
  }

  /** Service with an injectable log-stream fixture per pod name. */
  private LogHistogramService service(
      int maxLines, Duration timeout, Function<String, InputStream> streams) {
    return new LogHistogramService(
        connections, () -> ConnectionOwnerResolver.LOCAL, resolver, maxLines, timeout, workers) {
      @Override
      InputStream openLogStream(
          KubernetesClient client,
          String namespace,
          String pod,
          String container,
          Instant since,
          int tailLines) {
        return streams.apply(pod);
      }
    };
  }

  private static InputStream lines(String... lines) {
    return new ByteArrayInputStream(
        String.join("\n", lines).concat("\n").getBytes(StandardCharsets.UTF_8));
  }

  private static String tsLine(String timestamp, String text) {
    return timestamp + " " + text;
  }

  // ------------------------------------------------------------------ tests

  /**
   * A log with more in-range lines than the cap counts exactly the cap
   * and flags {@code truncated} — the {@code tailLines=budget+1} probe
   * line is what proves the log continued.
   */
  @Test
  void cap_overflow_sets_truncated() {
    when(resolver.resolve(session, "ns", "pods", "p1")).thenReturn(List.of(pod("ns", "p1")));
    LogHistogramService service =
        service(
            3,
            Duration.ofSeconds(30),
            pod ->
                lines(
                    tsLine(SINCE, "a"),
                    tsLine(SINCE, "b"),
                    tsLine(SINCE, "c"),
                    tsLine(SINCE, "d"),
                    tsLine(SINCE, "e")));

    LogHistogram result =
        service.histogram("ctx", "pods/p1", "ns", SINCE, UNTIL, "6", null);

    assertThat(result.truncated()).isTrue();
    assertThat(result.buckets().stream().mapToLong(LogHistogram.Bucket::count).sum())
        .isEqualTo(3);
  }

  /**
   * Exactly cap-sized coverage is NOT truncated: the read reached EOF
   * before the probe line could appear.
   */
  @Test
  void exact_cap_is_not_truncated() {
    when(resolver.resolve(session, "ns", "pods", "p1")).thenReturn(List.of(pod("ns", "p1")));
    LogHistogramService service =
        service(
            3,
            Duration.ofSeconds(30),
            pod -> lines(tsLine(SINCE, "a"), tsLine(SINCE, "b"), tsLine(SINCE, "c")));

    LogHistogram result =
        service.histogram("ctx", "pods/p1", "ns", SINCE, UNTIL, "6", null);

    assertThat(result.truncated()).isFalse();
    assertThat(result.buckets().stream().mapToLong(LogHistogram.Bucket::count).sum())
        .isEqualTo(3);
  }

  /**
   * The global deadline bounds a wedged read: a stream that never yields
   * is aborted when the request timeout fires, and the histogram reports
   * {@code truncated} rather than hanging.
   */
  @Test
  void blocked_stream_timeout_sets_truncated() {
    when(resolver.resolve(session, "ns", "pods", "p1")).thenReturn(List.of(pod("ns", "p1")));
    LogHistogramService service =
        service(
            100,
            Duration.ofMillis(250),
            pod ->
                new InputStream() {
                  private final CountDownLatch closed = new CountDownLatch(1);

                  @Override
                  public int read() throws IOException {
                    try {
                      closed.await();
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                    }
                    throw new IOException("stream closed");
                  }

                  @Override
                  public int read(byte[] b, int off, int len) throws IOException {
                    return read();
                  }

                  @Override
                  public void close() {
                    closed.countDown();
                  }
                });

    long start = System.nanoTime();
    LogHistogram result =
        service.histogram("ctx", "pods/p1", "ns", SINCE, UNTIL, "6", null);

    assertThat(System.nanoTime() - start).isLessThan(Duration.ofSeconds(10).toNanos());
    assertThat(result.truncated()).isTrue();
  }

  /**
   * A pod gone between resolution and read contributes nothing (the
   * no-ready-pods semantics), it does not fail the histogram nor flag
   * truncation.
   */
  @Test
  void pod_gone_mid_read_is_skipped() {
    when(resolver.resolve(session, "ns", "pods", "p1")).thenReturn(List.of(pod("ns", "p1")));
    LogHistogramService service =
        service(
            100,
            Duration.ofSeconds(30),
            pod -> {
              throw new KubernetesClientException(
                  "gone", 404, new StatusBuilder().withCode(404).build());
            });

    LogHistogram result =
        service.histogram("ctx", "pods/p1", "ns", SINCE, UNTIL, "6", null);

    assertThat(result.truncated()).isFalse();
    assertThat(result.buckets().stream().mapToLong(LogHistogram.Bucket::count).sum()).isZero();
  }

  /**
   * A real upstream rejection (e.g. RBAC) is not swallowed — it
   * propagates so the controller can surface the true status.
   */
  @Test
  void forbidden_read_propagates() {
    when(resolver.resolve(session, "ns", "pods", "p1")).thenReturn(List.of(pod("ns", "p1")));
    LogHistogramService service =
        service(
            100,
            Duration.ofSeconds(30),
            pod -> {
              throw new KubernetesClientException(
                  "denied", 403, new StatusBuilder().withCode(403).build());
            });

    assertThatThrownBy(() -> service.histogram("ctx", "pods/p1", "ns", SINCE, UNTIL, "6", null))
        .isInstanceOf(KubernetesClientException.class);
  }

  /**
   * A stream that breaks mid-read leaves partial coverage — {@code
   * truncated} flags it honestly.
   */
  @Test
  void stream_failure_marks_truncated() {
    when(resolver.resolve(session, "ns", "pods", "p1")).thenReturn(List.of(pod("ns", "p1")));
    LogHistogramService service =
        service(
            100,
            Duration.ofSeconds(30),
            pod ->
                new InputStream() {
                  private int reads;

                  @Override
                  public int read() throws IOException {
                    throw new IOException("reset by peer");
                  }

                  @Override
                  public int read(byte[] b, int off, int len) throws IOException {
                    if (reads++ == 0) {
                      // one good line, then the connection dies
                      byte[] line = (tsLine(SINCE, "ok") + "\n").getBytes(StandardCharsets.UTF_8);
                      System.arraycopy(line, 0, b, off, line.length);
                      return line.length;
                    }
                    throw new IOException("reset by peer");
                  }
                });

    LogHistogram result =
        service.histogram("ctx", "pods/p1", "ns", SINCE, UNTIL, "6", null);

    assertThat(result.truncated()).isTrue();
    assertThat(result.buckets().stream().mapToLong(LogHistogram.Bucket::count).sum())
        .isEqualTo(1);
  }

  /**
   * Workload spellings delegate to {@link WorkloadPodResolver} — the
   * service itself does not special-case them.
   */
  @Test
  void workload_target_delegates_to_resolver() {
    when(resolver.resolve(session, "ns", "deployments", "web"))
        .thenReturn(List.of(pod("ns", "web-0")));
    AtomicReference<String> seen = new AtomicReference<>();
    LogHistogramService service =
        service(
            100,
            Duration.ofSeconds(30),
            pod -> {
              seen.set(pod);
              return lines(tsLine(SINCE, "one"));
            });

    LogHistogram result =
        service.histogram("ctx", "deployments/web", "ns", SINCE, UNTIL, "6", null);

    verify(resolver).resolve(session, "ns", "deployments", "web");
    assertThat(seen.get()).isEqualTo("web-0");
    assertThat(result.buckets().get(0).count()).isEqualTo(1);
    assertThat(result.truncated()).isFalse();
  }

  /**
   * {@code since >= until} and friends are rejected before any cluster
   * work — validation stays cheap and honest.
   */
  @Test
  void since_must_precede_until() {
    LogHistogramService service = service(100, Duration.ofSeconds(30), pod -> null);
    assertThatThrownBy(
            () -> service.histogram("ctx", "pods/p1", "ns", UNTIL, SINCE, "6", null))
        .isInstanceOf(io.github.fifty280.cluster.pilot.yaml.YamlService.InvalidRequestException.class);
  }
}
