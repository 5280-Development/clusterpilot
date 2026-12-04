package io.github.fifty280.cluster.pilot.pf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.shutdownQuietly;

import io.github.fifty280.cluster.pilot.cluster.TestClusterSupport;
import io.github.fifty280.cluster.pilot.pf.ServiceTargetResolver.ResolvedTarget;
import io.github.fifty280.cluster.pilot.pf.ServiceTargetResolver.UnresolvableTargetException;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodCondition;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.api.model.ServiceList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.fabric8.kubernetes.client.dsl.ServiceResource;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * REQ-101.2 — {@code svc.spec.ports[].targetPort} (number or name) resolves
 * through the selector to a backing pod and the concrete containerPort a
 * forward must reach. Unresolvable shapes all surface as
 * {@link UnresolvableTargetException}.
 */
class ServiceTargetResolverTest {

  private KubernetesMockServer cluster;
  private KubernetesClient client;
  private final ServiceTargetResolver resolver = new ServiceTargetResolver();

  @BeforeEach
  void setUp() {
    cluster = TestClusterSupport.startMockServer();
    client = cluster.createClient();
  }

  @AfterEach
  void tearDown() {
    client.close();
    shutdownQuietly(cluster);
  }

  // ---------------------------------------------------------------- fixtures

  private void createService(
      String ns,
      String name,
      Map<String, String> selector,
      int port,
      IntOrString targetPort) {
    client
        .services()
        .inNamespace(ns)
        .resource(
            new ServiceBuilder()
                .withNewMetadata()
                .withName(name)
                .withNamespace(ns)
                .endMetadata()
                .withNewSpec()
                .withSelector(selector)
                .addNewPort()
                .withPort(port)
                .withTargetPort(targetPort)
                .endPort()
                .endSpec()
                .build())
        .create();
  }

  private void createPod(
      String ns, String name, Map<String, String> labels, boolean ready, String... portNames) {
    var builder =
        new PodBuilder()
            .withNewMetadata()
            .withName(name)
            .withNamespace(ns)
            .withLabels(labels)
            .endMetadata()
            .withNewSpec()
            .addNewContainer()
            .withName("app")
            .withImage("img");
    int port = 9090;
    for (String portName : portNames) {
      builder.addNewPort().withName(portName).withContainerPort(port++).endPort();
    }
    var pod = builder.endContainer().endSpec().build();
    var status = new PodStatus();
    if (ready) {
      var condition = new PodCondition();
      condition.setType("Ready");
      condition.setStatus("True");
      status.setConditions(List.of(condition));
    }
    pod.setStatus(status);
    client.pods().inNamespace(ns).resource(pod).create();
  }

  // ---------------------------------------------------------------- tests

  /** The spec gate: named targetPort resolves to pod + containerPort. */
  @Test
  void named_targetPort_resolves_to_backing_pod_and_containerPort() {
    createService("ns", "web", Map.of("app", "web"), 80, new IntOrString("http"));
    createPod("ns", "web-0", Map.of("app", "web"), true, "http");

    ResolvedTarget resolved = resolver.resolve(client, "ns", "web", 80);

    assertThat(resolved.pod()).isEqualTo("web-0");
    assertThat(resolved.remotePort()).isEqualTo(9090);
  }

  @Test
  void numeric_targetPort_resolves_to_the_container_port_number() {
    createService("ns", "web", Map.of("app", "web"), 80, new IntOrString(8443));
    createPod("ns", "web-0", Map.of("app", "web"), true, "http");

    ResolvedTarget resolved = resolver.resolve(client, "ns", "web", 80);

    assertThat(resolved.pod()).isEqualTo("web-0");
    assertThat(resolved.remotePort()).isEqualTo(8443);
  }

  @Test
  void missing_targetPort_defaults_to_the_service_port() {
    createService("ns", "web", Map.of("app", "web"), 8080, null);
    createPod("ns", "web-0", Map.of("app", "web"), true, "http");

    ResolvedTarget resolved = resolver.resolve(client, "ns", "web", 8080);

    assertThat(resolved.remotePort()).isEqualTo(8080);
  }

  @Test
  void prefers_a_ready_pod_when_several_match_the_selector() {
    createService("ns", "web", Map.of("app", "web"), 80, new IntOrString("http"));
    createPod("ns", "web-aaa", Map.of("app", "web"), false, "http");
    createPod("ns", "web-bbb", Map.of("app", "web"), true, "http");

    ResolvedTarget resolved = resolver.resolve(client, "ns", "web", 80);

    assertThat(resolved.pod()).isEqualTo("web-bbb");
  }

  @Test
  void unknown_service_throws_unresolvable() {
    assertThatThrownBy(() -> resolver.resolve(client, "ns", "ghost", 80))
        .isInstanceOf(UnresolvableTargetException.class);
  }

  @Test
  void unmatched_service_port_throws_unresolvable() {
    createService("ns", "web", Map.of("app", "web"), 80, new IntOrString("http"));
    createPod("ns", "web-0", Map.of("app", "web"), true, "http");

    assertThatThrownBy(() -> resolver.resolve(client, "ns", "web", 443))
        .isInstanceOf(UnresolvableTargetException.class);
  }

  @Test
  void no_backing_pod_throws_unresolvable() {
    createService("ns", "web", Map.of("app", "web"), 80, new IntOrString("http"));
    createPod("ns", "other", Map.of("app", "other"), true, "http");

    assertThatThrownBy(() -> resolver.resolve(client, "ns", "web", 80))
        .isInstanceOf(UnresolvableTargetException.class);
  }

  @Test
  void selectorless_service_throws_unresolvable() {
    createService("ns", "external", Map.of(), 80, new IntOrString(80));

    assertThatThrownBy(() -> resolver.resolve(client, "ns", "external", 80))
        .isInstanceOf(UnresolvableTargetException.class);
  }

  /**
   * A malformed pod carrying selector labels but a null {@code metadata.name}
   * (unreachable through the real API — the mock server synthesizes names,
   * so this feeds the pod list through a mocked client). An unnamed pod
   * cannot be forwarded to: it must be skipped like any non-candidate
   * instead of blowing up the candidate sort with an NPE.
   */
  @Test
  @SuppressWarnings("unchecked")
  void selector_matching_pod_without_a_name_is_skipped_not_nped() {
    Service service =
        new ServiceBuilder()
            .withNewMetadata()
            .withName("web")
            .withNamespace("ns")
            .endMetadata()
            .withNewSpec()
            .withSelector(Map.of("app", "web"))
            .addNewPort()
            .withPort(80)
            .withTargetPort(new IntOrString("http"))
            .endPort()
            .endSpec()
            .build();
    Pod named = pod("web-0", true);
    Pod unnamed = pod(null, true); // labels match; metadata.name is null

    KubernetesClient mocked = mock(KubernetesClient.class);
    MixedOperation<Service, ServiceList, ServiceResource<Service>> services =
        mock(MixedOperation.class);
    NonNamespaceOperation<Service, ServiceList, ServiceResource<Service>> servicesNs =
        mock(NonNamespaceOperation.class);
    ServiceResource<Service> serviceResource = mock(ServiceResource.class);
    when(mocked.services()).thenReturn(services);
    when(services.inNamespace("ns")).thenReturn(servicesNs);
    when(servicesNs.withName("web")).thenReturn(serviceResource);
    when(serviceResource.get()).thenReturn(service);
    MixedOperation<Pod, PodList, PodResource> pods = mock(MixedOperation.class);
    NonNamespaceOperation<Pod, PodList, PodResource> podsNs =
        mock(NonNamespaceOperation.class);
    PodList podList = new PodList();
    podList.setItems(List.of(unnamed, named)); // unnamed first: sort must compare them
    when(mocked.pods()).thenReturn(pods);
    when(pods.inNamespace("ns")).thenReturn(podsNs);
    when(podsNs.list()).thenReturn(podList);

    ResolvedTarget resolved = resolver.resolve(mocked, "ns", "web", 80);

    assertThat(resolved.pod()).isEqualTo("web-0");
    assertThat(resolved.remotePort()).isEqualTo(9090);
  }

  private static Pod pod(String name, boolean ready) {
    var pod =
        new PodBuilder()
            .withNewMetadata()
            .withName(name)
            .withNamespace("ns")
            .withLabels(Map.of("app", "web"))
            .endMetadata()
            .withNewSpec()
            .addNewContainer()
            .withName("app")
            .withImage("img")
            .addNewPort()
            .withName("http")
            .withContainerPort(9090)
            .endPort()
            .endContainer()
            .endSpec()
            .build();
    var status = new PodStatus();
    if (ready) {
      var condition = new PodCondition();
      condition.setType("Ready");
      condition.setStatus("True");
      status.setConditions(List.of(condition));
    }
    pod.setStatus(status);
    return pod;
  }

  @Test
  void named_targetPort_absent_on_pod_throws_unresolvable() {
    createService("ns", "web", Map.of("app", "web"), 80, new IntOrString("grpc"));
    createPod("ns", "web-0", Map.of("app", "web"), true, "http");

    assertThatThrownBy(() -> resolver.resolve(client, "ns", "web", 80))
        .isInstanceOf(UnresolvableTargetException.class);
  }
}
