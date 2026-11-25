package io.github.fifty280.cluster.pilot.log;

import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.shutdownQuietly;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.model.ProtectionState;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodCondition;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.ReplicaSetBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMixedDispatcher;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.Context;
import io.fabric8.mockwebserver.MockWebServer;
import io.fabric8.mockwebserver.ServerRequest;
import io.fabric8.mockwebserver.ServerResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * REQ-204.1 — workload → ready-pod resolution from the {@link ClusterSession}
 * informer caches (never a {@code client.*.list()} fan-out). A selector-bearing
 * controller matches its ready pods by labels; a selector-less workload falls
 * back to owner-reference chains (pod → ReplicaSet → controller — what Jobs
 * and un-labeled workloads need). The {@code pods} source keeps pod
 * semantics: Ready <em>or</em> terminal.
 */
class WorkloadPodResolverTest {

  private KubernetesMockServer cluster;
  private KubernetesClient client;
  private ClusterSession session;
  private WorkloadPodResolver resolver;

  @BeforeEach
  void setUp() {
    Map<ServerRequest, Queue<ServerResponse>> responses = new LinkedHashMap<>();
    cluster =
        new KubernetesMockServer(
            new Context(),
            new MockWebServer(),
            responses,
            new KubernetesMixedDispatcher(responses),
            false);
    cluster.init();
    client = cluster.createClient();
    session = new ClusterSession("ctx", ProtectionState.OPEN, client);
    resolver = new WorkloadPodResolver();
  }

  @AfterEach
  void tearDown() {
    session.close();
    client.close();
    shutdownQuietly(cluster);
  }

  // ---------------------------------------------------------------- fixtures

  private static OwnerReference ownerRef(String kind, String name) {
    return new OwnerReferenceBuilder()
        .withApiVersion("apps/v1")
        .withKind(kind)
        .withName(name)
        .withUid("uid-" + name)
        .build();
  }

  private static Pod pod(
      String ns, String name, Map<String, String> labels, boolean ready, OwnerReference... owners) {
    Pod built =
        new PodBuilder()
            .withNewMetadata()
            .withName(name)
            .withNamespace(ns)
            .withLabels(labels)
            .withOwnerReferences(owners)
            .endMetadata()
            .withNewSpec()
            .addNewContainer()
            .withName("app")
            .withImage("img")
            .endContainer()
            .endSpec()
            .build();
    PodStatus status = new PodStatus();
    if (ready) {
      PodCondition condition = new PodCondition();
      condition.setType("Ready");
      condition.setStatus("True");
      status.setConditions(List.of(condition));
      status.setPhase("Running");
    } else {
      status.setPhase("Pending");
    }
    built.setStatus(status);
    return built;
  }

  private void createPod(
      String ns, String name, Map<String, String> labels, boolean ready, OwnerReference... owners) {
    client.pods().inNamespace(ns).resource(pod(ns, name, labels, ready, owners)).create();
  }

  private void createDeployment(String ns, String name, Map<String, String> selector) {
    var spec = new io.fabric8.kubernetes.api.model.apps.DeploymentSpecBuilder();
    if (selector != null) {
      spec.withNewSelector().withMatchLabels(selector).endSelector();
    }
    client
        .apps()
        .deployments()
        .inNamespace(ns)
        .resource(
            new DeploymentBuilder()
                .withNewMetadata()
                .withName(name)
                .withNamespace(ns)
                .endMetadata()
                .withSpec(spec.build())
                .build())
        .create();
  }

  private void createReplicaSet(
      String ns, String name, Map<String, String> selector, OwnerReference... owners) {
    var spec = new io.fabric8.kubernetes.api.model.apps.ReplicaSetSpecBuilder();
    if (selector != null) {
      spec.withNewSelector().withMatchLabels(selector).endSelector();
    }
    client
        .apps()
        .replicaSets()
        .inNamespace(ns)
        .resource(
            new ReplicaSetBuilder()
                .withNewMetadata()
                .withName(name)
                .withNamespace(ns)
                .withOwnerReferences(owners)
                .endMetadata()
                .withSpec(spec.build())
                .build())
        .create();
  }

  private void createJob(String ns, String name) {
    client
        .batch()
        .v1()
        .jobs()
        .inNamespace(ns)
        .resource(
            new JobBuilder()
                .withNewMetadata()
                .withName(name)
                .withNamespace(ns)
                .endMetadata()
                .withNewSpec()
                .withNewTemplate()
                .withNewSpec()
                .addNewContainer()
                .withName("app")
                .withImage("img")
                .endContainer()
                .withRestartPolicy("Never")
                .endSpec()
                .endTemplate()
                .endSpec()
                .build())
        .create();
  }

  private static List<String> names(List<Pod> pods) {
    return pods.stream().map(p -> p.getMetadata().getName()).toList();
  }

  // ------------------------------------------------------------------ tests

  @Test
  void selector_bearing_workload_resolves_its_ready_pods() {
    String ns = "resolve-sel";
    Map<String, String> selector = Map.of("app", "web");
    createDeployment(ns, "web", selector);
    createPod(ns, "web-0", selector, true);
    createPod(ns, "web-1", selector, true);
    createPod(ns, "web-pending", selector, false); // not Ready — must not resolve
    createPod(ns, "unrelated", Map.of("app", "other"), true);

    List<Pod> pods = resolver.resolve(session, ns, "deployments", "web");
    assertThat(names(pods)).containsExactlyInAnyOrder("web-0", "web-1");
  }

  @Test
  void selector_less_deployment_resolves_via_replicaset_owner_chain() {
    String ns = "resolve-chain";
    // No spec.selector — the owner-reference path must carry resolution:
    // pod → ReplicaSet (web-abc) → Deployment (web).
    createDeployment(ns, "web", null);
    createReplicaSet(ns, "web-abc", null, ownerRef("Deployment", "web"));
    createPod(ns, "web-0", Map.of(), true, ownerRef("ReplicaSet", "web-abc"));
    createPod(ns, "web-1", Map.of(), true, ownerRef("ReplicaSet", "web-abc"));
    createPod(ns, "web-pending", Map.of(), false, ownerRef("ReplicaSet", "web-abc"));
    // An orphan chain not pointing at this deployment must not resolve.
    createReplicaSet(ns, "other-rs", null, ownerRef("Deployment", "other"));
    createPod(ns, "other-0", Map.of(), true, ownerRef("ReplicaSet", "other-rs"));

    List<Pod> pods = resolver.resolve(session, ns, "deployments", "web");
    assertThat(names(pods)).containsExactlyInAnyOrder("web-0", "web-1");
  }

  @Test
  void job_resolves_its_pods_via_owner_reference() {
    String ns = "resolve-job";
    createJob(ns, "migrate");
    createPod(ns, "migrate-abc", Map.of("job-name", "migrate"), true,
        ownerRef("Job", "migrate"));
    createPod(ns, "migrate-pending", Map.of("job-name", "migrate"), false,
        ownerRef("Job", "migrate"));

    List<Pod> pods = resolver.resolve(session, ns, "jobs", "migrate");
    assertThat(names(pods)).containsExactly("migrate-abc");
  }

  @Test
  void missing_workload_resolves_to_the_empty_set() {
    String ns = "resolve-empty";
    createPod(ns, "p", Map.of(), true);
    assertThat(resolver.resolve(session, ns, "deployments", "ghost")).isEmpty();
    assertThat(resolver.resolve(session, ns, "deployments", "ghost")).isNotNull();
  }

  @Test
  void workload_with_no_ready_pods_resolves_to_the_empty_set() {
    String ns = "resolve-none";
    Map<String, String> selector = Map.of("app", "web");
    createDeployment(ns, "web", selector);
    createPod(ns, "web-0", selector, false); // exists but not Ready

    assertThat(resolver.resolve(session, ns, "deployments", "web")).isEmpty();
  }

  /**
   * FIX-review minor-4 — the resolver's contract is {@code
   * IllegalArgumentException} for a source it cannot fan out on; a null
   * (or unsupported) spelling must not escape as an NPE from the
   * workload-type switch.
   */
  @Test
  void null_or_unknown_source_throws_illegal_argument() {
    assertThatThrownBy(() -> resolver.resolve(session, "resolve-bad", null, "x"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("unknown source");
    assertThatThrownBy(() -> resolver.resolve(session, "resolve-bad", "cronjobs", "x"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("unknown source");
  }

  @Test
  void pod_source_keeps_pod_semantics_ready_or_terminal() {
    String ns = "resolve-pods";
    createPod(ns, "ready-p", Map.of(), true);
    createPod(ns, "pending-p", Map.of(), false);
    Pod succeeded = pod(ns, "done-p", Map.of(), false);
    succeeded.getStatus().setPhase("Succeeded");
    client.pods().inNamespace(ns).resource(succeeded).create();

    assertThat(names(resolver.resolve(session, ns, "pods", "ready-p")))
        .containsExactly("ready-p");
    assertThat(names(resolver.resolve(session, ns, "pods", "done-p")))
        .containsExactly("done-p"); // terminal pods still have logs
    assertThat(resolver.resolve(session, ns, "pods", "pending-p")).isEmpty();
    assertThat(resolver.resolve(session, ns, "pods", "ghost")).isEmpty();
  }
}
