package io.github.fifty280.cluster.pilot.cluster;

import io.fabric8.kubernetes.client.server.mock.KubernetesCrudDispatcher;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.Context;
import io.fabric8.mockwebserver.MockWebServer;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import org.assertj.core.api.Assertions;

/** Shared helpers for cluster-connection ITs against kubernetes-server-mock. */
public final class TestClusterSupport {

  private TestClusterSupport() {}

  /**
   * A plain-HTTP mock API server backed by the CRUD dispatcher, which supports
   * real list/get/create/update/delete semantics plus watch notifications —
   * what the informer and reconnect gates need.
   */
  public static KubernetesMockServer startMockServer() {
    KubernetesMockServer server =
        new KubernetesMockServer(
            new Context(),
            new MockWebServer(),
            new LinkedHashMap<>(),
            new KubernetesCrudDispatcher(),
            false);
    server.start();
    return server;
  }

  /** Minimal kubeconfig pointing one context at the given API server URL. */
  public static String kubeconfigYaml(String contextName, String serverUrl) {
    return """
        apiVersion: v1
        kind: Config
        clusters:
        - name: %s-cluster
          cluster:
            server: %s
            insecure-skip-tls-verify: true
        users:
        - name: %s-user
          user:
            token: %s-token
        contexts:
        - name: %s
          context:
            cluster: %s-cluster
            user: %s-user
        current-context: %s
        """
        .formatted(
            contextName, serverUrl,
            contextName, contextName,
            contextName, contextName, contextName,
            contextName);
  }

  /**
   * In-memory {@link CredentialSource} — the same contract a vault or
   * admin-registry implementation fulfills, used to prove source-agnostic
   * connect (REQ-002.5).
   */
  public static CredentialSource sourceOf(Map<String, String> contextToServerUrl) {
    Map<String, byte[]> kubeconfigs = new LinkedHashMap<>();
    List<ContextInfo> contexts =
        contextToServerUrl.entrySet().stream()
            .map(
                e -> {
                  kubeconfigs.put(
                      e.getKey(),
                      kubeconfigYaml(e.getKey(), e.getValue()).getBytes());
                  return new ContextInfo(e.getKey(), e.getValue(), kubeconfigs.size() == 1);
                })
            .toList();
    return new CredentialSource() {
      @Override
      public List<ContextInfo> contexts() {
        return contexts;
      }

      @Override
      public Optional<byte[]> kubeconfig(String contextName) {
        return Optional.ofNullable(kubeconfigs.get(contextName));
      }
    };
  }

  /**
   * Mock-server teardown tolerant of a slow Vert.x shutdown. {@code
   * KubernetesMockServer.shutdown()/destroy()} awaits HTTP-server and Vertx
   * close for 10 s each — a still-draining informer watch under suite load
   * can push past that bound, failing the test from {@code @AfterEach} with
   * {@code IllegalStateException} caused by {@code TimeoutException}. Only
   * that timeout is tolerated; any other failure still propagates.
   */
  public static void shutdownQuietly(KubernetesMockServer server) {
    try {
      server.shutdown();
    } catch (IllegalStateException e) {
      if (!(e.getCause() instanceof TimeoutException)) {
        throw e;
      }
      System.err.println(
          "TestClusterSupport: tolerated slow Vert.x shutdown in mock-server teardown");
    }
  }

  /** {@link #shutdownQuietly(KubernetesMockServer)} for a bare {@link MockWebServer}. */
  public static void shutdownQuietly(MockWebServer server) {
    try {
      server.shutdown();
    } catch (IllegalStateException e) {
      if (!(e.getCause() instanceof TimeoutException)) {
        throw e;
      }
      System.err.println(
          "TestClusterSupport: tolerated slow Vert.x shutdown in mock-server teardown");
    }
  }

  /**
   * Scales a wait bound for CI runners — they starve the mock's Vert.x
   * loop, so bounds sized for a dev machine flake there while local runs
   * keep the tight deadline. Only positive waits should use this; a
   * negative window ("must NOT happen within") gains nothing from
   * headroom and would just run slower.
   */
  public static Duration timeout(Duration base) {
    return "true".equals(System.getenv("CI")) ? base.multipliedBy(3) : base;
  }

  /** Poll {@code condition} until true or {@code timeout} elapses. */
  public static void await(String description, Duration timeout, BooleanSupplier condition) {
    long deadline = System.nanoTime() + timeout(timeout).toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        Assertions.fail("timed out waiting for: " + description);
      }
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        Assertions.fail("interrupted waiting for: " + description);
      }
    }
  }
}
