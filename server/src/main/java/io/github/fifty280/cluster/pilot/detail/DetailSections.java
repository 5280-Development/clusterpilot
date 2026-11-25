package io.github.fifty280.cluster.pilot.detail;

import io.github.fifty280.cluster.pilot.resource.LabelSelectorMatcher;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.LabelSelector;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeAddress;
import io.fabric8.kubernetes.api.model.NodeStatus;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServicePort;
import io.fabric8.kubernetes.api.model.ServiceSpec;
import io.fabric8.kubernetes.api.model.Taint;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.ReplicaSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-kind structured section payloads for the detail Overview tab (ConOps
 * §3.2/D3 — phase 6): pod containers, service type/clusterIP/ports, node
 * capacity/allocatable/addresses/taints, and the workload {@code
 * spec.selector} as selector syntax for the embedded pods table's
 * {@code ?selector=} param. Every other kind (incl. CRDs) gets an empty map
 * and renders only the generic Metadata/Conditions sections. Keys are read
 * by name by the UI section components.
 */
public final class DetailSections {

  private DetailSections() {}

  public static Map<String, Object> of(HasMetadata object) {
    if (object instanceof Pod pod) {
      return podSections(pod);
    }
    if (object instanceof Service svc) {
      return serviceSections(svc);
    }
    if (object instanceof Node node) {
      return nodeSections(node);
    }
    if (object instanceof Deployment d) {
      return selectorSection(d.getSpec() != null ? d.getSpec().getSelector() : null);
    }
    if (object instanceof ReplicaSet r) {
      return selectorSection(r.getSpec() != null ? r.getSpec().getSelector() : null);
    }
    if (object instanceof StatefulSet s) {
      return selectorSection(s.getSpec() != null ? s.getSpec().getSelector() : null);
    }
    if (object instanceof DaemonSet d) {
      return selectorSection(d.getSpec() != null ? d.getSpec().getSelector() : null);
    }
    return Map.of();
  }

  /**
   * Containers join spec ({@code name}/{@code image}/{@code
   * requests}/{@code limits}) with status ({@code ready}/{@code restarts})
   * by container name — a spec container without a status entry reports
   * {@code ready=false, restarts=0}.
   */
  private static Map<String, Object> podSections(Pod pod) {
    Map<String, ContainerStatus> statusBy = new LinkedHashMap<>();
    if (pod.getStatus() != null && pod.getStatus().getContainerStatuses() != null) {
      for (ContainerStatus cs : pod.getStatus().getContainerStatuses()) {
        statusBy.put(cs.getName(), cs);
      }
    }
    List<Map<String, Object>> containers = new ArrayList<>();
    if (pod.getSpec() != null && pod.getSpec().getContainers() != null) {
      for (Container c : pod.getSpec().getContainers()) {
        ContainerStatus cs = statusBy.get(c.getName());
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", c.getName());
        entry.put("image", c.getImage());
        entry.put("ready", cs != null && Boolean.TRUE.equals(cs.getReady()));
        entry.put("restarts", cs != null ? cs.getRestartCount() : 0);
        entry.put(
            "requests",
            quantities(c.getResources() != null ? c.getResources().getRequests() : null));
        entry.put(
            "limits", quantities(c.getResources() != null ? c.getResources().getLimits() : null));
        containers.add(entry);
      }
    }
    return Map.of("containers", containers);
  }

  private static Map<String, Object> serviceSections(Service svc) {
    Map<String, Object> out = new LinkedHashMap<>();
    ServiceSpec spec = svc.getSpec();
    out.put("type", spec != null ? spec.getType() : null);
    out.put("clusterIP", spec != null ? spec.getClusterIP() : null);
    List<Map<String, Object>> ports = new ArrayList<>();
    if (spec != null && spec.getPorts() != null) {
      for (ServicePort p : spec.getPorts()) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", p.getName());
        entry.put("port", p.getPort());
        // IntOrString.getValue() is the raw Integer or String — toString()
        // would render the AnyType wrapper ("AnyType(value=8080)")
        entry.put("targetPort", p.getTargetPort() != null ? p.getTargetPort().getValue() : null);
        entry.put("protocol", p.getProtocol());
        entry.put("nodePort", p.getNodePort());
        ports.add(entry);
      }
    }
    out.put("ports", ports);
    return out;
  }

  private static Map<String, Object> nodeSections(Node node) {
    Map<String, Object> out = new LinkedHashMap<>();
    NodeStatus st = node.getStatus();
    out.put("capacity", quantities(st != null ? st.getCapacity() : null));
    out.put("allocatable", quantities(st != null ? st.getAllocatable() : null));
    List<Map<String, String>> addresses = new ArrayList<>();
    if (st != null && st.getAddresses() != null) {
      for (NodeAddress a : st.getAddresses()) {
        addresses.add(
            Map.of("type", String.valueOf(a.getType()), "address", String.valueOf(a.getAddress())));
      }
    }
    out.put("addresses", addresses);
    List<Map<String, String>> taints = new ArrayList<>();
    if (node.getSpec() != null && node.getSpec().getTaints() != null) {
      for (Taint t : node.getSpec().getTaints()) {
        Map<String, String> e = new LinkedHashMap<>();
        e.put("key", t.getKey());
        e.put("value", t.getValue());
        e.put("effect", t.getEffect());
        taints.add(e);
      }
    }
    out.put("taints", taints);
    return out;
  }

  /** Workload kinds: the spec.selector as a selector string for the embedded pods fetch. */
  private static Map<String, Object> selectorSection(LabelSelector selector) {
    return selector == null ? Map.of() : Map.of("selector", LabelSelectorMatcher.print(selector));
  }

  private static Map<String, String> quantities(Map<String, Quantity> q) {
    if (q == null) {
      return Map.of();
    }
    Map<String, String> out = new LinkedHashMap<>();
    q.forEach((k, v) -> out.put(k, v.toString()));
    return out;
  }
}
