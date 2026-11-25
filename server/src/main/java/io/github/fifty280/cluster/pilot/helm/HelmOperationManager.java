package io.github.fifty280.cluster.pilot.helm;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import io.github.fifty280.cluster.pilot.cluster.CredentialSource;
import io.github.fifty280.cluster.pilot.helm.dto.HelmAvailability;
import io.github.fifty280.cluster.pilot.helm.dto.HelmOpRequest;
import io.github.fifty280.cluster.pilot.helm.dto.HelmOpStatus;
import io.github.fifty280.cluster.pilot.helm.dto.HelmOpStatus.State;
import io.github.fifty280.cluster.pilot.helm.dto.HelmRunResult;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * REQ-106.3/REQ-106.4 — lifecycle owner for helm write operations. Each
 * {@code install}/{@code upgrade}/{@code rollback}/{@code uninstall} call
 * registers an operation handle and dispatches the helm subprocess on a
 * bounded managed executor; stdout lines flow into a bounded progress ring
 * and the terminal result (exit code, verbatim stderr, timeout flag) is
 * recorded on the handle for polling.
 *
 * <p>Scoping and security contract:
 *
 * <ul>
 *   <li><b>Per-(owner, context) handles.</b> The owning principal is
 *       captured on the request thread via {@link ConnectionOwnerResolver}
 *       (the executor thread has no SecurityContext) — a status poll must
 *       match both the op's owner <i>and</i> the {@code {ctx}} in the request
 *       path, so user B can never read user A's operation.
 *   <li><b>Caller-scoped kubeconfig.</b> Material comes from
 *       {@link CredentialSource#kubeconfig(String)} — the requesting
 *       principal's own kubeconfig leg — and reaches the subprocess only as a
 *       {@link HelmRunner} temp file via {@code KUBECONFIG}.
 *   <li><b>Feature-disabled, not broken.</b> When the resolver reports no
 *       binary, every submit throws {@link HelmUnavailableException} — a
 *       structured 409 the UI renders as "helm writes disabled", never an
 *       opaque 500.
 *   <li><b>Values never on argv.</b> A {@code values} payload is written to
 *       an owner-only temp file passed by {@code --values} path; the file is
 *       deleted when the operation ends, on every exit path.
 *   <li><b>Bounded in-flight work.</b> At most
 *       {@code clusterpilot.helm.max-in-flight-ops} (default 64) non-terminal
 *       ops exist at once — each retains its caller's kubeconfig and values
 *       payload until it runs, so submissions beyond the budget are rejected
 *       ({@link HelmOpsSaturatedException}) rather than queued.
 * </ul>
 */
@Service
public class HelmOperationManager implements DisposableBean {

  private static final Logger log = LoggerFactory.getLogger(HelmOperationManager.class);

  /** Stdout lines retained per operation — oldest evicted past the cap. */
  private static final int PROGRESS_CAP = 500;

  /** Operation handles retained in the registry — oldest terminal evicted. */
  private static final int REGISTRY_CAP = 500;

  /** Concurrent helm subprocesses; further submissions queue. */
  private static final int EXECUTOR_THREADS = 4;

  /**
   * Default cap on non-terminal operations (queued + running). Every
   * in-flight op retains the caller's kubeconfig bytes and values payload on
   * heap until it runs, so the budget is also the memory bound for queued
   * credential material — submissions beyond it are rejected, never queued.
   * Configurable via {@code clusterpilot.helm.max-in-flight-ops}.
   */
  private static final int DEFAULT_MAX_IN_FLIGHT = 64;

  /**
   * Character ceiling on a {@code values} payload — bounds the bytes a
   * queued op can retain (~1M chars, a few MiB worst-case UTF-8). Larger
   * payloads are rejected as invalid rather than parked on the queue.
   */
  private static final int VALUES_MAX_CHARS = 1 << 20;

  /** DNS-1123 subdomain — helm's release-name charset (≤53 chars). */
  private static final Pattern RELEASE_NAME =
      Pattern.compile("[a-z0-9]([-a-z0-9]*[a-z0-9])?(\\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*");

  /** DNS-1123 label — the Kubernetes namespace contract (≤63 chars). */
  private static final Pattern NAMESPACE_LABEL =
      Pattern.compile("[a-z0-9]([-a-z0-9]*[a-z0-9])?");

  private final HelmBinaryResolver resolver;
  private final HelmRunner runner;
  private final CredentialSource credentials;
  private final ConnectionOwnerResolver owners;
  private final ExecutorService executor;
  private final int maxInFlight;
  private final Map<String, HelmOp> ops = new ConcurrentHashMap<>();
  private final AtomicInteger inFlight = new AtomicInteger();

  @Autowired
  public HelmOperationManager(
      HelmBinaryResolver resolver,
      HelmRunner runner,
      CredentialSource credentials,
      ConnectionOwnerResolver owners,
      @Value("${clusterpilot.helm.max-in-flight-ops:" + DEFAULT_MAX_IN_FLIGHT + "}")
          int maxInFlight) {
    this(resolver, runner, credentials, owners, defaultExecutor(maxInFlight), maxInFlight);
  }

  /** Full seam constructor — tests inject the executor and the in-flight cap. */
  HelmOperationManager(
      HelmBinaryResolver resolver,
      HelmRunner runner,
      CredentialSource credentials,
      ConnectionOwnerResolver owners,
      ExecutorService executor,
      int maxInFlight) {
    this.resolver = resolver;
    this.runner = runner;
    this.credentials = credentials;
    this.owners = owners;
    this.executor = executor;
    this.maxInFlight = maxInFlight;
  }

  private static ExecutorService defaultExecutor(int maxInFlight) {
    AtomicInteger seq = new AtomicInteger();
    ThreadFactory daemon =
        runnable -> {
          Thread t = new Thread(runnable, "clusterpilot-helm-op-" + seq.incrementAndGet());
          t.setDaemon(true);
          return t;
        };
    // Bounded queue as backstop to the in-flight counter — no unbounded
    // LinkedBlockingQueue of ops retaining credential material.
    return new ThreadPoolExecutor(
        EXECUTOR_THREADS,
        EXECUTOR_THREADS,
        0L,
        TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(maxInFlight),
        daemon);
  }

  // ---- submissions ---------------------------------------------------------

  /**
   * {@code helm install <name> <chart> --namespace <ns> [--values <file>]}.
   *
   * @return the running handle — poll {@link #status} for progress/result
   * @throws InvalidOperationException a required field is missing
   * @throws HelmUnavailableException no helm binary is available
   * @throws UnknownConnectionException the caller has no kubeconfig material
   *     for the context
   */
  public HelmOpStatus install(String context, HelmOpRequest.Install request) {
    requireRequest(request, "install");
    String name = requireName(request.name());
    String namespace = requireNamespace(request.namespace());
    String chart = requireChart(request.chart());
    List<String> args = new ArrayList<>(List.of("install", name, chart, "--namespace", namespace));
    return submit(context, "install", args, request.values());
  }

  /** {@code helm upgrade <name> <chart> --namespace <ns> [--values <file>]}. */
  public HelmOpStatus upgrade(String context, HelmOpRequest.Upgrade request) {
    requireRequest(request, "upgrade");
    String name = requireName(request.name());
    String namespace = requireNamespace(request.namespace());
    String chart = requireChart(request.chart());
    List<String> args = new ArrayList<>(List.of("upgrade", name, chart, "--namespace", namespace));
    return submit(context, "upgrade", args, request.values());
  }

  /** {@code helm rollback <name> <revision> --namespace <ns>}. */
  public HelmOpStatus rollback(String context, HelmOpRequest.Rollback request) {
    requireRequest(request, "rollback");
    String name = requireName(request.name());
    String namespace = requireNamespace(request.namespace());
    if (request.revision() == null || request.revision() < 1) {
      throw new InvalidOperationException("helm rollback requires a positive 'revision'");
    }
    List<String> args =
        new ArrayList<>(
            List.of("rollback", name, String.valueOf(request.revision()), "--namespace", namespace));
    return submit(context, "rollback", args, null);
  }

  /** {@code helm uninstall <name> --namespace <ns>}. */
  public HelmOpStatus uninstall(String context, HelmOpRequest.Uninstall request) {
    requireRequest(request, "uninstall");
    String name = requireName(request.name());
    String namespace = requireNamespace(request.namespace());
    List<String> args = new ArrayList<>(List.of("uninstall", name, "--namespace", namespace));
    return submit(context, "uninstall", args, null);
  }

  /**
   * Registers the op and dispatches the subprocess. Resolution and
   * credential lookup happen on the request thread (so failures answer the
   * POST synchronously); only the blocking subprocess run is offloaded.
   *
   * <p>Non-terminal work is bounded by {@link #maxInFlight}: the counter is
   * charged before the op registers — while the caller's kubeconfig and
   * values are retained — so a saturated manager rejects with
   * {@link HelmOpsSaturatedException} rather than queueing credential
   * material indefinitely.
   */
  private HelmOpStatus submit(String context, String op, List<String> args, String values) {
    if (values != null && values.length() > VALUES_MAX_CHARS) {
      throw new InvalidOperationException(
          "helm op 'values' exceeds the " + VALUES_MAX_CHARS + " character limit");
    }
    HelmAvailability availability = resolver.resolve();
    if (availability == null || !availability.available()) {
      throw new HelmUnavailableException();
    }
    byte[] kubeconfig =
        credentials
            .kubeconfig(context)
            .orElseThrow(() -> new UnknownConnectionException(context));
    String owner = owners.current();

    if (inFlight.incrementAndGet() > maxInFlight) {
      inFlight.decrementAndGet();
      throw new HelmOpsSaturatedException();
    }
    HelmOp operation = new HelmOp(UUID.randomUUID().toString(), owner, context, op);
    try {
      evictFinished();
      ops.put(operation.id, operation);

      List<String> argv = new ArrayList<>(args.size() + 3);
      argv.add(availability.path());
      argv.addAll(args);
      String valuesYaml = values != null && !values.isBlank() ? values : null;
      executor.execute(() -> runOperation(operation, argv, kubeconfig, valuesYaml));
      return operation.dto();
    } catch (RejectedExecutionException saturated) {
      // The bounded executor queue is full — same answer as the counter path.
      ops.remove(operation.id);
      inFlight.decrementAndGet();
      throw new HelmOpsSaturatedException();
    } catch (RuntimeException | Error e) {
      // A failed registration must not strand a permanently-running handle
      // or hold the in-flight charge.
      ops.remove(operation.id);
      inFlight.decrementAndGet();
      throw e;
    }
  }

  /**
   * Executor task: materializes the values file (if any), runs helm, and
   * records the terminal state. Any failure before or around the subprocess
   * still lands as a structured {@code failed} op — never an untracked crash.
   */
  private void runOperation(HelmOp op, List<String> argv, byte[] kubeconfig, String values) {
    Path valuesFile = null;
    try {
      if (values != null) {
        valuesFile = writeValuesFile(values);
        argv.add("--values");
        argv.add(valuesFile.toString());
      }
      HelmRunResult result = runner.run(argv, kubeconfig, null, op::addProgress);
      // HelmRunner restores the interrupt flag when the caller was cancelled
      // (e.g. shutdown) — that flag distinguishes cancellation from a spawn
      // failure, which shares the -1 exit code.
      State state =
          Thread.currentThread().isInterrupted()
              ? State.CANCELLED
              : result.success() ? State.SUCCEEDED : State.FAILED;
      op.finish(state, result.exitCode(), result.stderr(), result.timedOut());
      if (state == State.FAILED && result.exitCode() == -1 && !result.timedOut()) {
        // exit(-1) with no timeout means the subprocess never spawned — the
        // resolved binary may have vanished or lost its exec bit. Drop the
        // memoized availability so the next submission re-resolves (managed
        // re-download or PATH fallback) instead of reusing a dead path.
        resolver.invalidate();
      }
    } catch (Throwable t) {
      log.warn("helm {} operation {} on {} crashed around subprocess dispatch", op.op, op.id, op.context, t);
      op.finish(State.FAILED, -1, String.valueOf(t), false);
    } finally {
      deleteQuietly(valuesFile);
      inFlight.decrementAndGet();
    }
  }

  // ---- status ---------------------------------------------------------------

  /**
   * Pollable snapshot of one operation. The handle only exists for its owner
   * on its own context — any other pair answers {@link OpNotFoundException}
   * so op ids are not cross-user (or cross-context) readable.
   */
  public HelmOpStatus status(String context, String opId) {
    HelmOp op = ops.get(opId);
    if (op == null
        || !op.owner.equals(owners.current())
        || !op.context.equals(context)) {
      throw new OpNotFoundException(opId);
    }
    return op.dto();
  }

  // ---- registry maintenance --------------------------------------------------

  /** Bounds the registry: past the cap, oldest terminal ops are evicted. */
  private void evictFinished() {
    if (ops.size() < REGISTRY_CAP) {
      return;
    }
    ops.values().stream()
        .filter(o -> o.state != State.RUNNING)
        .sorted(Comparator.comparing(o -> o.startedAt))
        .limit(ops.size() - REGISTRY_CAP + 1L)
        .forEach(o -> ops.remove(o.id));
  }

  /** Registered op handles — exposed for tests and diagnostics. */
  int opCount() {
    return ops.size();
  }

  @Override
  public void destroy() {
    // Interrupts in-flight subprocess runs — HelmRunner kills the process
    // tree and the op records CANCELLED.
    executor.shutdownNow();
  }

  // ---- values temp file --------------------------------------------------------

  /**
   * Writes a {@code values} payload to an owner-only temp file (same contract
   * as {@link HelmRunner}'s kubeconfig file): helm receives a {@code --values}
   * path, so secret-bearing YAML never appears on the process command line.
   * The file is deleted by {@link #runOperation}'s finally on every exit path.
   */
  private static Path writeValuesFile(String values) throws IOException {
    Path file;
    try {
      file =
          Files.createTempFile(
              "clusterpilot-helm-values-",
              ".yaml",
              PosixFilePermissions.asFileAttribute(
                  PosixFilePermissions.fromString("rw-------")));
    } catch (UnsupportedOperationException | SecurityException e) {
      file = Files.createTempFile("clusterpilot-helm-values-", ".yaml");
    }
    try {
      Files.writeString(file, values, StandardCharsets.UTF_8);
    } catch (IOException | RuntimeException e) {
      deleteQuietly(file);
      throw e;
    }
    return file;
  }

  private static void deleteQuietly(Path file) {
    if (file == null) {
      return;
    }
    try {
      Files.deleteIfExists(file);
    } catch (IOException e) {
      log.warn("failed to delete temporary values file {}", file, e);
    }
  }

  // ---- request validation ------------------------------------------------------

  private static void requireRequest(Object request, String op) {
    if (request == null) {
      throw new InvalidOperationException("helm " + op + " requires a request body");
    }
  }

  private static String require(String value, String field) {
    if (value == null || value.isBlank()) {
      throw new InvalidOperationException("helm op requires '" + field + "'");
    }
    return value;
  }

  /**
   * Release name: DNS-1123 subdomain, ≤53 chars — helm's own rule. Garbage
   * (and leading {@code -}, which argv could misread as a flag) is a clean
   * 400 rather than a failed op whose stderr says "unknown flag".
   */
  private static String requireName(String value) {
    String name = require(value, "name");
    if (name.length() > 53 || !RELEASE_NAME.matcher(name).matches()) {
      throw new InvalidOperationException(
          "helm op 'name' must be a DNS-1123 subdomain of at most 53 characters");
    }
    return name;
  }

  /** Namespace: DNS-1123 label, ≤63 chars — the Kubernetes contract. */
  private static String requireNamespace(String value) {
    String namespace = require(value, "namespace");
    if (namespace.length() > 63 || !NAMESPACE_LABEL.matcher(namespace).matches()) {
      throw new InvalidOperationException(
          "helm op 'namespace' must be a DNS-1123 label of at most 63 characters");
    }
    return namespace;
  }

  /**
   * Chart reference: free-form ({@code repo/chart}, {@code ./dir},
   * {@code oci://...}) but never flag-like — a leading {@code -} would be
   * parsed as helm flags, not a chart.
   */
  private static String requireChart(String value) {
    String chart = require(value, "chart");
    if (chart.startsWith("-")) {
      throw new InvalidOperationException("helm op 'chart' must not start with '-'");
    }
    return chart;
  }

  // ---- op record ---------------------------------------------------------------

  private static final class HelmOp {
    final String id;
    final String owner;
    final String context;
    final String op;
    final Instant startedAt = Instant.now();
    private final ArrayDeque<String> progress = new ArrayDeque<>();
    private volatile State state = State.RUNNING;
    private volatile Integer exitCode;
    private volatile String stderr = "";
    private volatile boolean timedOut;

    HelmOp(String id, String owner, String context, String op) {
      this.id = id;
      this.owner = owner;
      this.context = context;
      this.op = op;
    }

    synchronized void addProgress(String line) {
      if (progress.size() >= PROGRESS_CAP) {
        progress.pollFirst();
      }
      progress.addLast(line);
    }

    // Synchronized so a concurrent dto() snapshot is atomic — a poll must
    // never observe a populated exitCode under state=running.
    synchronized void finish(State state, int exitCode, String stderr, boolean timedOut) {
      this.stderr = stderr == null ? "" : stderr;
      this.exitCode = exitCode;
      this.timedOut = timedOut;
      this.state = state;
    }

    synchronized HelmOpStatus dto() {
      return new HelmOpStatus(
          id,
          context,
          op,
          state,
          List.copyOf(progress),
          stderr,
          exitCode,
          timedOut,
          startedAt.toString());
    }
  }

  // ---- errors -------------------------------------------------------------------

  /** No helm binary is available — writes are feature-disabled. */
  public static class HelmUnavailableException extends RuntimeException {
    public HelmUnavailableException() {
      super("helm binary is not available — helm writes are disabled");
    }
  }

  /** The in-flight cap is reached — the submission was rejected, not queued. */
  public static class HelmOpsSaturatedException extends RuntimeException {
    public HelmOpsSaturatedException() {
      super("too many helm operations in flight — retry shortly");
    }
  }

  /** No operation with this id exists for the caller on this context. */
  public static class OpNotFoundException extends RuntimeException {
    public OpNotFoundException(String opId) {
      super("no helm operation " + opId);
    }
  }

  /** The request body is missing or lacks a required field. */
  public static class InvalidOperationException extends IllegalArgumentException {
    public InvalidOperationException(String message) {
      super(message);
    }
  }
}
