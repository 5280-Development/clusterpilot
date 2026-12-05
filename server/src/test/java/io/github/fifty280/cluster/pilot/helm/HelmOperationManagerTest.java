package io.github.fifty280.cluster.pilot.helm;

import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.timeout;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.fifty280.cluster.pilot.cluster.ContextInfo;
import io.github.fifty280.cluster.pilot.cluster.CredentialSource;
import io.github.fifty280.cluster.pilot.helm.HelmOperationManager.HelmOpsSaturatedException;
import io.github.fifty280.cluster.pilot.helm.HelmOperationManager.InvalidOperationException;
import io.github.fifty280.cluster.pilot.helm.dto.HelmAvailability;
import io.github.fifty280.cluster.pilot.helm.dto.HelmOpRequest;
import io.github.fifty280.cluster.pilot.helm.dto.HelmOpStatus;
import io.github.fifty280.cluster.pilot.helm.dto.HelmOpStatus.State;
import io.github.fifty280.cluster.pilot.helm.dto.HelmRunResult;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * REQ-106.3/REQ-106.4 (review follow-up) — {@link HelmOperationManager}
 * resource bounds and lifecycle edges that the HTTP-level {@link HelmOpsIT}
 * cannot reach: a bounded in-flight cap rejecting saturated submissions
 * (queued ops retain kubeconfig + values material, so unbounded queueing is a
 * memory-exhaustion vector), interrupt-driven cancellation deleting the
 * values temp file, spawn-failure invalidation of the memoized availability,
 * and DNS-1123 request validation.
 *
 * <p>Managers are built through the full seam constructor — stub resolver,
 * stub runner, stub credentials — with no Spring context.
 */
class HelmOperationManagerTest {

  private static final HelmAvailability AVAILABLE =
      new HelmAvailability(true, "/stub/helm", HelmAvailability.Source.PATH, "v9.9.9");

  /** Executors handed to managers — shut down after each test. */
  private final List<ExecutorService> executors = new ArrayList<>();

  @AfterEach
  void shutdownExecutors() {
    executors.forEach(ExecutorService::shutdownNow);
  }

  // ---- saturation ------------------------------------------------------------

  @Test
  void submissions_beyond_in_flight_cap_are_rejected_without_registering() throws Exception {
    BlockingRunner runner = new BlockingRunner();
    HelmOperationManager manager = manager(runner, resolverReturning(AVAILABLE), 2);

    HelmOpStatus first = install(manager, "a");
    HelmOpStatus second = install(manager, "b");

    assertThatThrownBy(() -> install(manager, "c"))
        .isInstanceOf(HelmOpsSaturatedException.class);

    // The rejected submission left no handle — and retained no credential
    // material — behind.
    assertThat(manager.opCount()).isEqualTo(2);

    runner.release.countDown();
    assertThat(awaitTerminal(manager, first.id()).state()).isEqualTo(State.SUCCEEDED);
    assertThat(awaitTerminal(manager, second.id()).state()).isEqualTo(State.SUCCEEDED);
  }

  @Test
  void in_flight_slots_release_as_ops_finish() throws Exception {
    BlockingRunner runner = new BlockingRunner();
    HelmOperationManager manager = manager(runner, resolverReturning(AVAILABLE), 1);

    HelmOpStatus first = install(manager, "a");
    assertThatThrownBy(() -> install(manager, "b"))
        .isInstanceOf(HelmOpsSaturatedException.class);

    runner.release.countDown();
    assertThat(awaitTerminal(manager, first.id()).state()).isEqualTo(State.SUCCEEDED);

    // The slot freed by the finished op admits a new submission.
    HelmOpStatus retried = install(manager, "b");
    assertThat(awaitTerminal(manager, retried.id()).state()).isEqualTo(State.SUCCEEDED);
  }

  // ---- cancellation ------------------------------------------------------------

  @Test
  void interrupted_op_finishes_cancelled_and_deletes_values_file() throws Exception {
    BlockingRunner runner = new BlockingRunner();
    HelmOperationManager manager = manager(runner, resolverReturning(AVAILABLE), 4);

    HelmOpStatus op =
        manager.install("ctx", new HelmOpRequest.Install("wp", "apps", "c", "key: value\n"));
    assertThat(runner.started.await(timeout(Duration.ofSeconds(10)).toMillis(), TimeUnit.MILLISECONDS)).isTrue();
    Path valuesFile = runner.valuesFile.get();
    assertThat(valuesFile).isNotNull();
    assertThat(valuesFile).exists();

    // destroy() interrupts the executor — the same path shutdown takes.
    manager.destroy();

    await(
        "op to record cancelled",
        Duration.ofSeconds(10),
        () -> manager.status("ctx", op.id()).state() == State.CANCELLED);
    await("values file deletion", Duration.ofSeconds(10), () -> !Files.exists(valuesFile));
  }

  // ---- resolver invalidation ----------------------------------------------------

  @Test
  void spawn_failure_invalidates_memoized_availability() throws Exception {
    AtomicInteger invalidations = new AtomicInteger();
    HelmBinaryResolver resolver =
        new HelmBinaryResolver("0.0.0", Path.of("/no-such-dir"), "http://127.0.0.1:1") {
          @Override
          public synchronized HelmAvailability resolve() {
            return AVAILABLE;
          }

          @Override
          public synchronized void invalidate() {
            invalidations.incrementAndGet();
          }
        };
    // exit -1, not timed out, not interrupted → the binary never spawned.
    HelmRunner failedSpawn =
        new HelmRunner() {
          @Override
          public HelmRunResult run(
              List<String> argv, byte[] kubeconfig, Duration timeout, Consumer<String> onLine) {
            return new HelmRunResult(-1, "spawn failed", false, false);
          }
        };
    HelmOperationManager manager = manager(failedSpawn, resolver, 4);

    HelmOpStatus op = install(manager, "wp");

    HelmOpStatus terminal = awaitTerminal(manager, op.id());
    assertThat(terminal.state()).isEqualTo(State.FAILED);
    assertThat(terminal.exitCode()).isEqualTo(-1);
    assertThat(invalidations.get()).isEqualTo(1);
  }

  // ---- validation ----------------------------------------------------------------

  @Test
  void name_and_namespace_must_be_dns_1123_and_chart_must_not_be_flag_like() {
    HelmOperationManager manager =
        manager(new SucceedingRunner(), resolverReturning(AVAILABLE), 4);

    // Leading dash could be misread as a flag; underscores/uppercase are not DNS-1123.
    assertThatThrownBy(() -> install(manager, "-release"))
        .isInstanceOf(InvalidOperationException.class);
    assertThatThrownBy(() -> install(manager, "bad_name"))
        .isInstanceOf(InvalidOperationException.class);
    assertThatThrownBy(() -> install(manager, "UPPER"))
        .isInstanceOf(InvalidOperationException.class);
    assertThatThrownBy(
            () -> manager.install("ctx", new HelmOpRequest.Install("ok", "-apps", "c", null)))
        .isInstanceOf(InvalidOperationException.class);
    assertThatThrownBy(
            () -> manager.install("ctx", new HelmOpRequest.Install("ok", "bad_ns", "c", null)))
        .isInstanceOf(InvalidOperationException.class);
    assertThatThrownBy(
            () -> manager.install("ctx", new HelmOpRequest.Install("ok", "apps", "-chart", null)))
        .isInstanceOf(InvalidOperationException.class);

    // A dotted release name is a legal DNS-1123 subdomain — not over-rejected.
    HelmOpStatus op =
        manager.install("ctx", new HelmOpRequest.Install("my.release", "apps", "repo/chart", null));
    assertThat(op.id()).isNotBlank();
  }

  @Test
  void values_payload_over_cap_is_rejected() {
    HelmOperationManager manager =
        manager(new SucceedingRunner(), resolverReturning(AVAILABLE), 4);
    String hugeValues = "x".repeat((1 << 20) + 1); // over the 1M-char cap

    assertThatThrownBy(
            () -> manager.install("ctx", new HelmOpRequest.Install("wp", "apps", "c", hugeValues)))
        .isInstanceOf(InvalidOperationException.class);
  }

  // ---- fixtures -------------------------------------------------------------------

  private static HelmOpStatus install(HelmOperationManager manager, String name) {
    return manager.install("ctx", new HelmOpRequest.Install(name, "apps", "repo/chart", null));
  }

  private static HelmOpStatus awaitTerminal(HelmOperationManager manager, String opId) {
    AtomicReference<HelmOpStatus> ref = new AtomicReference<>();
    await(
        "op " + opId + " to reach a terminal state",
        Duration.ofSeconds(10),
        () -> {
          HelmOpStatus status = manager.status("ctx", opId);
          ref.set(status);
          return status.state() != State.RUNNING;
        });
    return ref.get();
  }

  private HelmOperationManager manager(
      HelmRunner runner, HelmBinaryResolver resolver, int maxInFlight) {
    ExecutorService executor = Executors.newFixedThreadPool(4);
    executors.add(executor);
    return new HelmOperationManager(
        resolver, runner, credentials(), () -> "alice", executor, maxInFlight);
  }

  private static HelmBinaryResolver resolverReturning(HelmAvailability availability) {
    return new HelmBinaryResolver("0.0.0", Path.of("/no-such-dir"), "http://127.0.0.1:1") {
      @Override
      public synchronized HelmAvailability resolve() {
        return availability;
      }
    };
  }

  private static CredentialSource credentials() {
    return new CredentialSource() {
      @Override
      public List<ContextInfo> contexts() {
        return List.of();
      }

      @Override
      public Optional<byte[]> kubeconfig(String contextName) {
        return "ctx".equals(contextName)
            ? Optional.of("kc-bytes".getBytes(StandardCharsets.UTF_8))
            : Optional.empty();
      }
    };
  }

  /** Answers success immediately — ops finish as fast as the executor drains. */
  private static final class SucceedingRunner extends HelmRunner {
    @Override
    public HelmRunResult run(
        List<String> argv, byte[] kubeconfig, Duration timeout, Consumer<String> onLine) {
      return new HelmRunResult(0, "", true, false);
    }
  }

  /**
   * Blocks inside {@code run()} until released — mimics a long helm op so
   * in-flight accounting can be observed. On interrupt it restores the
   * interrupt flag and returns exit -1, the same contract the real
   * {@link HelmRunner} upholds; it also records any {@code --values} path it
   * was handed so tests can verify the temp file's lifecycle.
   */
  private static final class BlockingRunner extends HelmRunner {
    final CountDownLatch started = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final AtomicReference<Path> valuesFile = new AtomicReference<>();

    @Override
    public HelmRunResult run(
        List<String> argv, byte[] kubeconfig, Duration timeout, Consumer<String> onLine) {
      int values = argv.indexOf("--values");
      if (values >= 0) {
        valuesFile.set(Path.of(argv.get(values + 1)));
      }
      started.countDown();
      try {
        release.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return new HelmRunResult(-1, "interrupted", false, false);
      }
      return new HelmRunResult(0, "", true, false);
    }
  }
}
