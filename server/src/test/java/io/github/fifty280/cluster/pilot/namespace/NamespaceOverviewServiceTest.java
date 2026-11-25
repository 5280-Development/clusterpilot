package io.github.fifty280.cluster.pilot.namespace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.health.HealthService;
import io.github.fifty280.cluster.pilot.health.dto.HealthSummary;
import io.github.fifty280.cluster.pilot.namespace.dto.NamespaceOverview;
import io.fabric8.kubernetes.api.model.LimitRange;
import io.fabric8.kubernetes.api.model.LimitRangeBuilder;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit-level specs for {@link NamespaceOverviewService} covering the
 * code-review findings the mock-server IT cannot reach:
 *
 * <ul>
 *   <li>informer start + sync wait must be two-phase (all starts before any
 *       bounded wait), so a cold cache costs the max sync time, not the sum;
 *   <li>null/blank/duplicate names in the requested namespace list are
 *       dropped before the defensive copy;
 *   <li>a null {@link Quantity} inside a LimitRange min/max map must not NPE
 *       the whole endpoint ({@code Map.copyOf} rejects nulls);
 *   <li>recent restarts count init/ephemeral statuses and a container
 *       currently in {@code state.terminated}, not only {@code lastState};
 *   <li>the health summary is scanned once per request (cluster-wide) and
 *       bucketed per namespace, not rescanned per requested namespace.
 * </ul>
 */
class NamespaceOverviewServiceTest {

  private ClusterSession session;
  private HealthService health;
  private NamespaceOverviewService service;

  /** Simulated informer-store contents per kind. */
  private final Map<Class<?>, List<?>> cache = new HashMap<>();

  /** Ordered call log: "start:&lt;Kind&gt;" on informer(), "await:&lt;Kind&gt;" on hasSynced(). */
  private final List<String> calls = new ArrayList<>();

  @BeforeEach
  void setUp() {
    session = mock(ClusterSession.class);
    health = mock(HealthService.class);
    ClusterConnectionManager connections = mock(ClusterConnectionManager.class);
    when(connections.session("ctx")).thenReturn(Optional.of(session));

    // informer() lazily starts the informer — record it, and record the
    // first hasSynced() probe the bounded wait issues.
    doAnswer(
            inv -> {
              Class<?> type = inv.getArgument(0);
              @SuppressWarnings("rawtypes")
              SharedIndexInformer informer = mock(SharedIndexInformer.class);
              calls.add("start:" + type.getSimpleName());
              doAnswer(
                      a -> {
                        calls.add("await:" + type.getSimpleName());
                        return true;
                      })
                  .when(informer)
                  .hasSynced();
              return informer;
            })
        .when(session)
        .informer(any(Class.class));

    // Cache reads come straight from the simulated store.
    doAnswer(inv -> cache.getOrDefault(inv.getArgument(0), List.of()))
        .when(session)
        .list(any(Class.class));

    when(health.summary(any(), any()))
        .thenReturn(
            new HealthSummary(
                "ctx",
                List.of(
                    new HealthSummary.Section(HealthSummary.FAILING_PODS, List.of()),
                    new HealthSummary.Section(HealthSummary.WARNING_EVENTS, List.of()),
                    new HealthSummary.Section(HealthSummary.BROKEN_DEPLOYMENTS, List.of()))));

    service = new NamespaceOverviewService(connections, health);
  }

  private static Namespace namespace(String name) {
    return new NamespaceBuilder()
        .withNewMetadata()
        .withName(name)
        .endMetadata()
        .withNewStatus()
        .withPhase("Active")
        .endStatus()
        .build();
  }

  @Test
  void starts_all_informers_before_awaiting_any_sync() {
    service.overview("ctx", List.of("ns-a"));

    assertThat(calls).hasSizeGreaterThanOrEqualTo(20); // 10 kinds, start + await each
    int lastStart = -1;
    int firstAwait = Integer.MAX_VALUE;
    for (int i = 0; i < calls.size(); i++) {
      if (calls.get(i).startsWith("start:")) {
        lastStart = i;
      } else if (calls.get(i).startsWith("await:")) {
        firstAwait = Math.min(firstAwait, i);
      }
    }
    assertThat(lastStart)
        .as("every informer must be started before the first sync wait")
        .isLessThan(firstAwait);
  }

  @Test
  void skips_null_blank_and_duplicate_namespace_names() {
    cache.put(Namespace.class, List.of(namespace("ns-a")));

    List<NamespaceOverview> result =
        service.overview("ctx", Arrays.asList("ns-a", null, "ns-a", "  "));

    assertThat(result).hasSize(1);
    assertThat(result.get(0).name()).isEqualTo("ns-a");
  }

  @Test
  void tolerates_null_quantities_in_limit_range_maps() {
    Map<String, Quantity> max = new HashMap<>();
    max.put("cpu", new Quantity("1"));
    max.put("memory", null); // a null map value must not NPE the endpoint
    cache.put(Namespace.class, List.of(namespace("ns-a")));
    cache.put(
        LimitRange.class,
        List.of(
            new LimitRangeBuilder()
                .withNewMetadata()
                .withName("limits")
                .withNamespace("ns-a")
                .endMetadata()
                .withNewSpec()
                .addNewLimit()
                .withType("Container")
                .withMax(max)
                .endLimit()
                .endSpec()
                .build()));

    List<NamespaceOverview> result = service.overview("ctx", List.of("ns-a"));

    assertThat(result.get(0).limitRanges()).hasSize(1);
    assertThat(result.get(0).limitRanges().get(0).max())
        .containsEntry("cpu", "1")
        .doesNotContainKey("memory");
  }

  @Test
  void counts_restarts_of_init_and_currently_terminated_containers() {
    String now = Instant.now().toString();
    Pod pod =
        new PodBuilder()
            .withNewMetadata()
            .withName("p")
            .withNamespace("ns-a")
            .endMetadata()
            .withNewSpec()
            .addNewContainer()
            .withName("app")
            .withImage("img")
            .endContainer()
            .addNewInitContainer()
            .withName("init")
            .withImage("img")
            .endInitContainer()
            .endSpec()
            .withNewStatus()
            // init container: crashed 3 times, currently terminated
            .addNewInitContainerStatus()
            .withName("init")
            .withRestartCount(3)
            .withNewState()
            .withNewTerminated()
            .withFinishedAt(now)
            .endTerminated()
            .endState()
            .endInitContainerStatus()
            // app container: 2 restarts, currently terminated (no lastState)
            .addNewContainerStatus()
            .withName("app")
            .withRestartCount(2)
            .withNewState()
            .withNewTerminated()
            .withFinishedAt(now)
            .endTerminated()
            .endState()
            .endContainerStatus()
            .endStatus()
            .build();
    cache.put(Namespace.class, List.of(namespace("ns-a")));
    cache.put(Pod.class, List.of(pod));

    NamespaceOverview entry = service.overview("ctx", List.of("ns-a")).get(0);

    assertThat(entry.health().recentRestarts()).isEqualTo(5);
  }

  @Test
  void scans_health_once_per_request_and_buckets_per_namespace() {
    cache.put(Namespace.class, List.of(namespace("ns-a"), namespace("ns-b")));
    when(health.summary(eq("ctx"), isNull()))
        .thenReturn(
            new HealthSummary(
                "ctx",
                List.of(
                    new HealthSummary.Section(
                        HealthSummary.FAILING_PODS,
                        List.of(
                            new HealthSummary.Item(
                                "ctx", "ns-a", "p1", "pods", "critical", "Failed", null),
                            new HealthSummary.Item(
                                "ctx", "ns-b", "p2", "pods", "critical", "Failed", null))),
                    new HealthSummary.Section(
                        HealthSummary.WARNING_EVENTS,
                        List.of(
                            new HealthSummary.Item(
                                "ctx", "ns-b", "e1", "events", "warning", "Warn", null))),
                    new HealthSummary.Section(HealthSummary.BROKEN_DEPLOYMENTS, List.of()))));

    List<NamespaceOverview> result = service.overview("ctx", List.of("ns-a", "ns-b"));

    // one cluster-wide scan — not one full-cache rescan per namespace
    verify(health, times(1)).summary(eq("ctx"), isNull());
    verify(health, never()).summary(eq("ctx"), anyString());
    assertThat(result.get(0).health().failingPods()).isEqualTo(1);
    assertThat(result.get(0).health().warningEvents()).isEqualTo(0);
    assertThat(result.get(1).health().failingPods()).isEqualTo(1);
    assertThat(result.get(1).health().warningEvents()).isEqualTo(1);
  }
}
