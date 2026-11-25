package io.github.fifty280.cluster.pilot.discovery.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * REQ-913 — the {@code kubectl cluster-info} report for one context: the API
 * server's version, its endpoint URL, and each node's kubelet version.
 */
@Schema(name = "ClusterInfo", description = "kubectl cluster-info equivalent")
public record ClusterInfo(
    @Schema(description = "API server version, from GET /version")
        ServerVersion serverVersion,
    @Schema(description = "The kubeconfig's cluster endpoint the session talks to")
        String controlPlaneUrl,
    @Schema(description = "One entry per node, with its kubelet version")
        List<NodeInfo> nodes) {

  /** A node's identifying pair. */
  public record NodeInfo(
      @Schema(description = "Node name") String name,
      @Schema(description = "status.nodeInfo.kubeletVersion") String kubeletVersion) {}

  /** The API server's version payload, projected to the fields the UI needs. */
  public record ServerVersion(
      @Schema(example = "1") String major,
      @Schema(example = "29") String minor,
      @Schema(example = "v1.29.3") String gitVersion,
      @Schema(example = "linux/amd64") String platform) {}
}
