package io.github.fifty280.cluster.pilot.cluster;

import io.fabric8.kubernetes.api.model.Config;
import io.fabric8.kubernetes.api.model.NamedCluster;
import io.fabric8.kubernetes.api.model.NamedContext;
import io.fabric8.kubernetes.client.internal.KubeConfigUtils;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads {@link ContextInfo} records and context names out of raw kubeconfig
 * bytes. Shared by every {@link CredentialSource} implementation that holds
 * kubeconfig material in memory (the hosted vault and the admin registry) so
 * they interpret context/server/current-context exactly the way the
 * filesystem source does.
 */
public final class KubeconfigContexts {

  private KubeconfigContexts() {}

  /**
   * The contexts declared by a kubeconfig, in file order — empty when the
   * bytes are not a parseable kubeconfig.
   */
  public static List<ContextInfo> list(byte[] kubeconfig) {
    Config config = parse(kubeconfig);
    if (config == null) {
      return List.of();
    }
    Map<String, String> serverByCluster = new LinkedHashMap<>();
    for (NamedCluster named : nullSafe(config.getClusters())) {
      if (named.getCluster() != null && named.getCluster().getServer() != null) {
        serverByCluster.putIfAbsent(named.getName(), named.getCluster().getServer());
      }
    }
    List<ContextInfo> result = new ArrayList<>();
    for (NamedContext named : nullSafe(config.getContexts())) {
      if (named.getName() == null) {
        // A contexts: entry without name: is not a usable context — skip it
        // rather than NPE on getName().equals or emit a null-named row.
        continue;
      }
      String cluster = named.getContext() != null ? named.getContext().getCluster() : null;
      String server = cluster != null ? serverByCluster.get(cluster) : null;
      boolean isCurrent = named.getName().equals(config.getCurrentContext());
      result.add(new ContextInfo(named.getName(), server, isCurrent));
    }
    return result;
  }

  /** The context names declared by a kubeconfig — empty when unparseable. */
  public static Set<String> names(byte[] kubeconfig) {
    Config config = parse(kubeconfig);
    if (config == null) {
      return Set.of();
    }
    Set<String> names = new LinkedHashSet<>();
    for (NamedContext named : nullSafe(config.getContexts())) {
      // Skip null names: a contexts: entry without name: yields
      // NamedContext{name=null} under fabric8 — not a usable context, and a
      // null here would both pass the isParseable gate and NPE List.copyOf
      // downstream.
      if (named.getName() != null) {
        names.add(named.getName());
      }
    }
    return names;
  }

  /** Whether the bytes parse as a kubeconfig declaring at least one context. */
  public static boolean isParseable(byte[] kubeconfig) {
    return !names(kubeconfig).isEmpty();
  }

  private static Config parse(byte[] kubeconfig) {
    try {
      return KubeConfigUtils.parseConfigFromString(
          new String(kubeconfig, StandardCharsets.UTF_8));
    } catch (Exception e) {
      return null;
    }
  }

  private static <T> List<T> nullSafe(List<T> list) {
    return list == null ? List.of() : list;
  }
}
