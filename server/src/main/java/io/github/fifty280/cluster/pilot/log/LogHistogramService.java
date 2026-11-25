package io.github.fifty280.cluster.pilot.log;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import io.github.fifty280.cluster.pilot.log.dto.LogHistogram;
import io.github.fifty280.cluster.pilot.log.dto.LogHistogram.Bucket;
import io.github.fifty280.cluster.pilot.yaml.YamlService.InvalidRequestException;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.ContainerResource;
import io.fabric8.kubernetes.client.dsl.PodResource;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * REQ-205.1 — the bounded, one-shot log read behind
 * {@code GET /api/clusters/{ctx}/logs/histogram}: resolves the target to
 * its loggable pods, reads each pod's log <em>non-follow</em> with
 * {@code sinceTime}/{@code tailLines}/{@code timestamps}, and counts
 * lines into equal-width time buckets over {@code [since, until]}.
 *
 * <p><b>Targets.</b> {@code target=<source>/<name>} mirrors the {@code
 * logs} subscription's {@code {source, name}} params — {@code pods} or a
 * workload kind — and every spelling resolves through {@link
 * WorkloadPodResolver} (read-only reuse): pods resolve Ready-or-terminal,
 * workloads resolve the ready set from informer caches, an empty set is a
 * valid all-zero histogram (the {@code no-ready-pods} semantics of the WS
 * channel, not an error).
 *
 * <p><b>Bounds (ConOps D8).</b> Two hard limits keep any range honest:
 * a global line cap ({@value #DEFAULT_MAX_LINES}) and a request timeout
 * ({@value #DEFAULT_TIMEOUT_SECONDS}s). Each pod read runs on a workers
 * thread with a server-side {@code tailLines} of <i>remaining&nbsp;+&nbsp;1</i>
 * — the {@code +1} probe line is what distinguishes "exactly cap lines
 * existed" from "more existed than the cap covered" — and the request
 * thread bounds each pod by the <i>remaining</i> deadline via
 * {@code Future.get}: a pod whose read outlives it is aborted (stream
 * closed) and the result reported {@code truncated}. Oversized ranges
 * are therefore truncated, never allowed an unbounded read.
 *
 * <p><b>Bucketing.</b> Lines carry the API server's RFC-3339 timestamp
 * prefix (same convention as {@code LogService}'s streaming path);
 * untimestamped lines and lines outside {@code [since, until]} consume
 * read budget but are never counted. Bucket {@code i} covers
 * {@code [since + i*w, since + (i+1)*w)} with {@code w = ceil(span /
 * buckets)} — boundary instants open the bucket they start.
 */
@Service
public class LogHistogramService implements DisposableBean {

  private static final Logger log = LoggerFactory.getLogger(LogHistogramService.class);

  /** Max accepted {@code buckets} — bounds response size and bucket math. */
  static final int MAX_BUCKETS = 500;

  /** {@code buckets} default when the param is absent. */
  static final int DEFAULT_BUCKETS = 60;

  /** Default global cap on log lines read per histogram (ConOps D8). */
  static final int DEFAULT_MAX_LINES = 100_000;

  /** Default request timeout (ConOps D8). */
  static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

  /**
   * Same {@code withReadyWaitTimeout} as the streaming path: 1ms so the
   * client-side ready check never blocks — the log endpoint itself decides
   * whether the pod has logs.
   */
  private static final int READY_WAIT_MS = 1;

  private final ClusterConnectionManager connections;
  private final ConnectionOwnerResolver ownerResolver;
  private final WorkloadPodResolver resolver;
  private final int maxLines;
  private final Duration timeout;
  private final ExecutorService workers;

  /** Spring ctor — bounds come from {@code clusterpilot.logs.histogram.*} properties. */
  @Autowired
  public LogHistogramService(
      ClusterConnectionManager connections,
      ConnectionOwnerResolver ownerResolver,
      WorkloadPodResolver resolver,
      @Value("${clusterpilot.logs.histogram.max-lines:100000}") int maxLines,
      @Value("${clusterpilot.logs.histogram.timeout:30s}") Duration timeout) {
    this.connections = connections;
    this.ownerResolver = ownerResolver;
    this.resolver = resolver;
    this.maxLines = maxLines;
    this.timeout = timeout;
    ThreadFactory daemons =
        new ThreadFactory() {
          private final AtomicInteger n = new AtomicInteger();

          @Override
          public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "clusterpilot-histogram-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
          }
        };
    this.workers = Executors.newCachedThreadPool(daemons);
  }

  /** Test ctor — explicit bounds, no property indirection. */
  LogHistogramService(
      ClusterConnectionManager connections,
      ConnectionOwnerResolver ownerResolver,
      WorkloadPodResolver resolver,
      int maxLines,
      Duration timeout,
      ExecutorService workers) {
    this.connections = connections;
    this.ownerResolver = ownerResolver;
    this.resolver = resolver;
    this.maxLines = maxLines;
    this.timeout = timeout;
    this.workers = workers;
  }

  /** The configured line cap — asserted by truncation tests. */
  int maxLines() {
    return maxLines;
  }

  /**
   * The bucketed line counts for one histogram request.
   *
   * @param context connection context (owner-scoped)
   * @param target {@code <source>/<name>} — {@code pods} or a workload
   *     kind spelling (deployments, replicasets, statefulsets, daemonsets,
   *     jobs)
   * @param namespace target namespace — required
   * @param sinceParam range start, RFC-3339
   * @param untilParam range end, RFC-3339 (inclusive — a line stamped
   *     exactly {@code until} still counts)
   * @param bucketsParam bucket count; absent → {@value #DEFAULT_BUCKETS},
   *     accepted range {@code [1, MAX_BUCKETS]}
   * @param container optional container filter (pod default when absent)
   * @throws InvalidRequestException malformed target/namespace/range/buckets
   * @throws UnknownConnectionException no managed connection for the context
   */
  public LogHistogram histogram(
      String context,
      String target,
      String namespace,
      String sinceParam,
      String untilParam,
      String bucketsParam,
      String container) {
    Target parsed = parseTarget(target);
    if (namespace == null || namespace.isBlank()) {
      throw new InvalidRequestException("namespace is required");
    }
    Instant since = parseInstant(sinceParam, "since");
    Instant until = parseInstant(untilParam, "until");
    if (!since.isBefore(until)) {
      throw new InvalidRequestException("since must be before until");
    }
    int buckets = parseBuckets(bucketsParam);
    // Session resolution last: validation errors are cheaper than a
    // connection lookup, and an unknown/unowned context 404s regardless.
    String owner = ownerResolver.current();
    ClusterSession session =
        connections
            .session(owner, context)
            .orElseThrow(() -> new UnknownConnectionException(context));
    List<Pod> pods = resolver.resolve(session, namespace, parsed.source(), parsed.name());

    long spanMillis = Math.max(1, Duration.between(since, until).toMillis());
    long widthMillis = Math.max(1, (spanMillis + buckets - 1) / buckets);
    long sinceMillis = since.toEpochMilli();
    long[] counts = new long[buckets];
    long deadline = System.nanoTime() + timeout.toNanos();
    long linesRead = 0;
    boolean truncated = false;

    for (Pod pod : pods) {
      if (linesRead >= maxLines) {
        truncated = true; // cap already full — later pods were never read
        break;
      }
      long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
      if (remainingMillis <= 0) {
        truncated = true;
        break;
      }
      long budget = maxLines - linesRead;
      // tailLines = budget + 1: the probe line distinguishes "exactly
      // budget lines existed" from "more existed than the budget".
      int tailLines = (int) Math.min(budget + 1, Integer.MAX_VALUE);
      PodRead read =
          new PodRead(
              session.client(),
              pod.getMetadata().getNamespace(),
              pod.getMetadata().getName(),
              container,
              since,
              until,
              sinceMillis,
              widthMillis,
              buckets,
              budget,
              tailLines);
      PodResult result;
      Future<PodResult> future = workers.submit(read);
      try {
        result = future.get(remainingMillis, TimeUnit.MILLISECONDS);
      } catch (TimeoutException e) {
        read.abort();
        future.cancel(true);
        truncated = true;
        break;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        read.abort();
        future.cancel(true);
        throw new IllegalStateException("interrupted while reading pod logs", e);
      } catch (ExecutionException e) {
        read.abort();
        future.cancel(true);
        throw unwrap(e);
      }
      for (int i = 0; i < buckets; i++) {
        counts[i] += result.counts[i];
      }
      linesRead += result.linesRead;
      truncated = truncated || result.overflowed || result.failed;
    }

    List<Bucket> cells = new ArrayList<>(buckets);
    for (int i = 0; i < buckets; i++) {
      cells.add(new Bucket(since.plusMillis(i * widthMillis), counts[i]));
    }
    return new LogHistogram(
        target.trim(), namespace, since, until, widthMillis, truncated, cells);
  }

  // ---- per-pod read --------------------------------------------------------------

  /** The counted outcome of one pod's bounded read. */
  private record PodResult(long[] counts, long linesRead, boolean overflowed, boolean failed) {}

  /**
   * One pod's log read — runs on a workers thread so the request thread
   * can bound it by the remaining global deadline. {@link #abort} is the
   * timeout path: closing the stream unblocks a parked
   * {@code readLine}, and a still-opening read closes itself the moment
   * its stream lands.
   */
  private final class PodRead implements Callable<PodResult> {
    private final KubernetesClient client;
    private final String namespace;
    private final String pod;
    private final String container;
    private final Instant since;
    private final Instant until;
    private final long sinceMillis;
    private final long widthMillis;
    private final int buckets;
    private final long budget;
    private final int tailLines;
    private final AtomicBoolean aborted = new AtomicBoolean();
    private final AtomicReference<InputStream> stream = new AtomicReference<>();

    PodRead(
        KubernetesClient client,
        String namespace,
        String pod,
        String container,
        Instant since,
        Instant until,
        long sinceMillis,
        long widthMillis,
        int buckets,
        long budget,
        int tailLines) {
      this.client = client;
      this.namespace = namespace;
      this.pod = pod;
      this.container = container;
      this.since = since;
      this.until = until;
      this.sinceMillis = sinceMillis;
      this.widthMillis = widthMillis;
      this.buckets = buckets;
      this.budget = budget;
      this.tailLines = tailLines;
    }

    void abort() {
      aborted.set(true);
      InputStream in = stream.get();
      if (in != null) {
        try {
          in.close();
        } catch (IOException ignored) {
          // closing is best-effort — the reader is being discarded anyway
        }
      }
    }

    @Override
    public PodResult call() {
      long[] counts = new long[buckets];
      long linesRead = 0;
      boolean overflowed = false;
      boolean failed = false;
      try {
        InputStream in = openLogStream(client, namespace, pod, container, since, tailLines);
        if (in == null) {
          return new PodResult(counts, 0, false, false); // no log body
        }
        stream.set(in);
        if (aborted.get()) {
          in.close();
          return new PodResult(counts, linesRead, false, false);
        }
        try (BufferedReader reader =
            new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
          String raw;
          while ((raw = reader.readLine()) != null) {
            if (aborted.get()) {
              break;
            }
            if (linesRead >= budget) {
              overflowed = true; // the tailLines=budget+1 probe line arrived
              break;
            }
            linesRead++;
            Instant instant = lineInstant(raw);
            if (instant == null || instant.isBefore(since) || instant.isAfter(until)) {
              continue;
            }
            int index =
                (int) Math.min(buckets - 1, (instant.toEpochMilli() - sinceMillis) / widthMillis);
            if (index >= 0) {
              counts[index]++;
            }
          }
        }
      } catch (KubernetesClientException e) {
        if (e.getCode() == 400 || e.getCode() == 404) {
          // Pod/container vanished or has no loggable container between
          // resolution and read — it contributes nothing, like a
          // no-ready-pods resolution.
          log.debug("pod log read skipped for {}/{}: {}", namespace, pod, e.getMessage());
        } else {
          throw e;
        }
      } catch (IOException e) {
        if (!aborted.get()) {
          failed = true; // stream broke mid-read — partial data, say so
          log.debug("pod log read failed for {}/{}: {}", namespace, pod, e.toString());
        }
      }
      return new PodResult(counts, linesRead, overflowed, failed);
    }
  }

  /**
   * The upstream log read: non-follow, {@code timestamps=true} so every
   * line carries its RFC-3339 prefix, {@code sinceTime} bounding the
   * server-side scan and {@code tailLines} bounding the response. Isolated
   * as a seam so tests can substitute fixture streams without a cluster.
   */
  InputStream openLogStream(
      KubernetesClient client,
      String namespace,
      String pod,
      String container,
      Instant since,
      int tailLines) {
    PodResource resource = client.pods().inNamespace(namespace).withName(pod);
    // inContainer is applied only when the request named a container —
    // it alters the request path (same convention as the streaming path).
    ContainerResource scoped =
        container != null && !container.isBlank() ? resource.inContainer(container) : resource;
    return scoped
        .withReadyWaitTimeout(READY_WAIT_MS)
        .usingTimestamps()
        .sinceTime(since.toString())
        .tailingLines(tailLines)
        .getLogInputStream();
  }

  // ---- validation --------------------------------------------------------------

  private record Target(String source, String name) {}

  /**
   * {@code <source>/<name>} — exactly one slash, both sides non-blank,
   * source a spelling {@link WorkloadPodResolver} supports.
   */
  private static Target parseTarget(String raw) {
    if (raw == null || raw.isBlank()) {
      throw new InvalidRequestException("target is required (<kind>/<name>)");
    }
    String trimmed = raw.trim();
    int slash = trimmed.indexOf('/');
    if (slash <= 0 || slash == trimmed.length() - 1 || trimmed.indexOf('/', slash + 1) >= 0) {
      throw new InvalidRequestException(
          "target must be '<kind>/<name>' — got '" + trimmed + "'");
    }
    String source = trimmed.substring(0, slash).toLowerCase(Locale.ROOT);
    if (!WorkloadPodResolver.POD_SOURCE.equals(source)
        && !WorkloadPodResolver.isWorkloadSource(source)) {
      throw new InvalidRequestException(
          "unknown target kind '"
              + trimmed.substring(0, slash)
              + "' — supported: pods, deployments, replicasets, statefulsets, daemonsets, jobs");
    }
    return new Target(source, trimmed.substring(slash + 1));
  }

  private static Instant parseInstant(String raw, String name) {
    if (raw == null || raw.isBlank()) {
      throw new InvalidRequestException(name + " is required (RFC-3339 instant)");
    }
    try {
      return Instant.parse(raw.trim());
    } catch (RuntimeException e) {
      throw new InvalidRequestException(name + " is not a valid RFC-3339 instant: " + raw);
    }
  }

  private static int parseBuckets(String raw) {
    if (raw == null || raw.isBlank()) {
      return DEFAULT_BUCKETS;
    }
    int buckets;
    try {
      buckets = Integer.parseInt(raw.trim());
    } catch (NumberFormatException e) {
      throw new InvalidRequestException("buckets is not an integer: " + raw);
    }
    if (buckets < 1 || buckets > MAX_BUCKETS) {
      throw new InvalidRequestException(
          "buckets must be in [1, " + MAX_BUCKETS + "] — got " + buckets);
    }
    return buckets;
  }

  /**
   * The line's RFC-3339 timestamp prefix — first token before the space,
   * same convention as the streaming path's {@code parseLine}.
   */
  private static Instant lineInstant(String raw) {
    int space = raw.indexOf(' ');
    if (space <= 0) {
      return null;
    }
    try {
      return Instant.parse(raw.substring(0, space));
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static RuntimeException unwrap(ExecutionException e) {
    Throwable cause = e.getCause();
    if (cause instanceof RuntimeException runtime) {
      return runtime;
    }
    return new IllegalStateException("pod log read failed", cause);
  }

  @Override
  public void destroy() {
    workers.shutdownNow();
  }
}
