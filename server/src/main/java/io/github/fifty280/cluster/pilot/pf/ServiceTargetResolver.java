package io.github.fifty280.cluster.pilot.pf;

import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerPort;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServicePort;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.ReplicaSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * REQ-101.2 — resolves a service target to a backing pod and the concrete
 * remote (container) port to forward to, giving {@code kubectl port-forward
 * svc/…} semantics: the service {@code port} selects a
 * {@code spec.ports[]} entry, its {@code targetPort} (number or name) maps
 * through the pod's {@code container.ports[].containerPort}, and the backing
 * pod is selected via {@code spec.selector} (a Ready pod preferred).
 *
 * <p><b>Retargeting (REQ-207).</b> {@link #resolveService} additionally
 * returns the matched {@code targetPort} so a later retarget can re-map it
 * against a different backing pod ({@link #containerPort}), and
 * {@link #resolveWorkload} resolves a {@code "workloads"} target to a ready
 * pod plus the label selector the tunnel's ready-pod watch follows (the same
 * selector semantics as the workload log fan-in).
 */
@Component
@Profile("local")
public class ServiceTargetResolver {

  /** Where a service-target forward must land: backing pod + container port. */
  public record ResolvedTarget(String pod, int remotePort) {}

  /** {@link #resolve} plus the matched {@code targetPort}, kept for retarget re-mapping. */
  public record ServiceResolution(String pod, int remotePort, IntOrString targetPort) {}

  /** Where a workload-target forward lands: a member pod plus the selector its ready set follows. */
  public record WorkloadResolution(String pod, Map<String, String> selector) {}

  /** The target cannot be resolved to a pod + remote port. */
  public static class UnresolvableTargetException extends RuntimeException {
    public UnresolvableTargetException(String message) {
      super(message);
    }
  }

  /**
   * Resolves {@code namespace/serviceName:servicePort} to a backing pod and
   * the remote port to forward to.
   *
   * @throws UnresolvableTargetException unknown service, unexposed port,
   *     no selector, no backing pod, or an unmatchable named targetPort
   */
  public ResolvedTarget resolve(
      KubernetesClient client, String namespace, String serviceName, int servicePort) {
    ServiceResolution r = resolveService(client, namespace, serviceName, servicePort);
    return new ResolvedTarget(r.pod(), r.remotePort());
  }

  /**
   * {@link #resolve} keeping the matched {@code targetPort} — retargets re-map
   * it through {@link #containerPort} on the replacement pod.
   */
  public ServiceResolution resolveService(
      KubernetesClient client, String namespace, String serviceName, int servicePort) {
    Service service = client.services().inNamespace(namespace).withName(serviceName).get();
    if (service == null || service.getSpec() == null) {
      throw new UnresolvableTargetException(
          "service not found: " + namespace + "/" + serviceName);
    }
    IntOrString targetPort = targetPort(service, serviceName, servicePort);

    Map<String, String> selector = service.getSpec().getSelector();
    if (selector == null || selector.isEmpty()) {
      throw new UnresolvableTargetException(
          "service " + namespace + "/" + serviceName + " has no selector");
    }
    Pod pod = pickPod(listPods(client, namespace, selector));
    if (pod == null) {
      throw new UnresolvableTargetException(
          "service " + namespace + "/" + serviceName + " has no backing pods");
    }

    int remotePort = containerPort(serviceName, pod, targetPort);
    return new ServiceResolution(podName(pod), remotePort, targetPort);
  }

  /**
   * Resolves a {@code "workloads"} target: the workload named {@code name}
   * (deployment, statefulset, daemonset, replicaset or job — first match in
   * that order) contributes its pod template selector; the backing pod is a
   * member pod, Ready preferred. The returned selector is what the tunnel's
   * ready-pod watch follows for retargets — EndpointSlice is service-keyed,
   * so workload tunnels watch the matching pods themselves.
   *
   * @throws UnresolvableTargetException unknown workload, no selector, or no
   *     member pods
   */
  public WorkloadResolution resolveWorkload(
      KubernetesClient client, String namespace, String name) {
    HasMetadata workload = workload(client, namespace, name);
    if (workload == null) {
      throw new UnresolvableTargetException(
          "workload not found: " + namespace + "/" + name);
    }
    Map<String, String> selector = selectorOf(workload);
    if (selector == null || selector.isEmpty()) {
      throw new UnresolvableTargetException(
          "workload " + namespace + "/" + name + " has no selector");
    }
    Pod pod = pickPod(listPods(client, namespace, selector));
    if (pod == null) {
      throw new UnresolvableTargetException(
          "workload " + namespace + "/" + name + " has no member pods");
    }
    return new WorkloadResolution(podName(pod), selector);
  }

  /** First non-null workload of the supported kinds named {@code name}. */
  private static HasMetadata workload(KubernetesClient client, String namespace, String name) {
    HasMetadata w = client.apps().deployments().inNamespace(namespace).withName(name).get();
    if (w == null) {
      w = client.apps().statefulSets().inNamespace(namespace).withName(name).get();
    }
    if (w == null) {
      w = client.apps().daemonSets().inNamespace(namespace).withName(name).get();
    }
    if (w == null) {
      w = client.apps().replicaSets().inNamespace(namespace).withName(name).get();
    }
    if (w == null) {
      w = client.batch().v1().jobs().inNamespace(namespace).withName(name).get();
    }
    return w;
  }

  /** {@code spec.selector.matchLabels} of a supported workload — same reading as the log fan-in. */
  private static Map<String, String> selectorOf(HasMetadata workload) {
    try {
      return switch (workload) {
        case Deployment d -> d.getSpec().getSelector().getMatchLabels();
        case ReplicaSet r -> r.getSpec().getSelector().getMatchLabels();
        case StatefulSet s -> s.getSpec().getSelector().getMatchLabels();
        case DaemonSet d -> d.getSpec().getSelector().getMatchLabels();
        case Job j -> j.getSpec() != null && j.getSpec().getSelector() != null
            ? j.getSpec().getSelector().getMatchLabels()
            : Map.of();
        default -> Map.of();
      };
    } catch (NullPointerException e) {
      return Map.of();
    }
  }

  /** The {@code spec.ports[]} targetPort matching {@code servicePort} (defaulting to the port itself). */
  private static IntOrString targetPort(Service service, String serviceName, int servicePort) {
    List<ServicePort> ports = service.getSpec().getPorts();
    ServicePort matched =
        ports == null
            ? null
            : ports.stream()
                .filter(p -> p.getPort() != null && p.getPort() == servicePort)
                .findFirst()
                .orElse(null);
    if (matched == null) {
      throw new UnresolvableTargetException(
          "service " + serviceName + " does not expose port " + servicePort);
    }
    // Kubernetes defaults targetPort to the service port when unset.
    return matched.getTargetPort() != null ? matched.getTargetPort() : new IntOrString(servicePort);
  }

  /** Selector-matching, nameable pods in name order — the deterministic pick pool. */
  static List<Pod> listPods(KubernetesClient client, String namespace, Map<String, String> selector) {
    List<Pod> items = client.pods().inNamespace(namespace).list().getItems();
    return (items == null ? List.<Pod>of() : items).stream()
        .filter(pod -> matchesSelector(pod, selector))
        .filter(pod -> podName(pod) != null) // an unnameable pod can't be forwarded to
        .sorted(
            Comparator.comparing(
                ServiceTargetResolver::podName,
                Comparator.nullsLast(Comparator.naturalOrder())))
        .toList();
  }

  /** A Ready pod preferred — otherwise the first candidate (kubectl's lenient pick). */
  static Pod pickPod(List<Pod> candidates) {
    return candidates.stream()
        .filter(ServiceTargetResolver::isReady)
        .findFirst()
        .orElse(candidates.isEmpty() ? null : candidates.get(0));
  }

  /** Null-safe pod name — malformed fixtures surface as unresolvable, not NPE. */
  static String podName(Pod pod) {
    return pod.getMetadata() != null ? pod.getMetadata().getName() : null;
  }

  static boolean matchesSelector(Pod pod, Map<String, String> selector) {
    Map<String, String> labels =
        pod.getMetadata() != null ? pod.getMetadata().getLabels() : null;
    if (labels == null) {
      return false;
    }
    return selector.entrySet().stream()
        .allMatch(e -> e.getValue().equals(labels.get(e.getKey())));
  }

  static boolean isReady(Pod pod) {
    if (pod.getStatus() == null || pod.getStatus().getConditions() == null) {
      return false;
    }
    return pod.getStatus().getConditions().stream()
        .anyMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()));
  }

  /**
   * Maps the resolved {@code targetPort} to a container port: a named
   * targetPort must match a declared container port by name; a numeric one is
   * already the container port number. Retargets call this on the
   * replacement pod — a named targetPort can map differently per pod.
   */
  static int containerPort(String targetName, Pod pod, IntOrString targetPort) {
    if (targetPort.getStrVal() != null) {
      String name = targetPort.getStrVal();
      if (pod.getSpec() != null && pod.getSpec().getContainers() != null) {
        for (Container container : pod.getSpec().getContainers()) {
          List<ContainerPort> ports = container.getPorts();
          if (ports == null) {
            continue;
          }
          for (ContainerPort port : ports) {
            if (name.equals(port.getName()) && port.getContainerPort() != null) {
              return port.getContainerPort();
            }
          }
        }
      }
      throw new UnresolvableTargetException(
          "named targetPort \"" + name + "\" not exposed by pod "
              + pod.getMetadata().getName() + " (target " + targetName + ")");
    }
    Integer value = targetPort.getIntVal();
    if (value == null || value < 1 || value > 65535) {
      throw new UnresolvableTargetException(
          "invalid targetPort for target " + targetName + ": " + targetPort);
    }
    return value;
  }
}
